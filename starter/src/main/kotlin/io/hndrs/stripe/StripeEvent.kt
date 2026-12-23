package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.model.Event
import com.stripe.model.StripeObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.core.KotlinDetector
import org.springframework.core.MethodIntrospector
import org.springframework.core.ResolvableType
import org.springframework.util.ClassUtils
import org.springframework.util.ReflectionUtils
import reactor.core.publisher.Mono
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class StripeEvent(
    val value: StripeEventType = StripeEventType.ALL,
    val condition: KClass<out StripeCondition<*>> = StripeCondition::class,
)

/** For event names that are not in the installed Stripe SDK. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class StripeEventName(
    val value: String,
    val condition: KClass<out StripeCondition<*>> = StripeCondition::class,
)

internal fun annotatedHandlers(
    factory: ConfigurableListableBeanFactory,
    argumentTypes: Set<KClass<*>>,
): List<StripeHandler<*>> =
    factory.getBeanNamesForType(Any::class.java, false, false).flatMap { name ->
        val type = factory.getType(name, false) ?: return@flatMap emptyList()
        val methods = MethodIntrospector.selectMethods(
            ClassUtils.getUserClass(type),
            ReflectionUtils.MethodFilter {
                it.isAnnotationPresent(StripeEvent::class.java) || it.isAnnotationPresent(StripeEventName::class.java)
            },
        )
        methods.map { method -> handlerFor(method, factory, argumentTypes) { factory.getBean(name) } }
    }

private fun argumentFor(
    type: Class<*>,
    nullable: Boolean,
    argumentTypes: Set<KClass<*>>,
    method: Method,
): suspend StripeEventContext<*>.() -> Any? {
    if (type == Event::class.java) return { event }
    if (type == StripeClient::class.java) return { stripe }
    val argumentType = type.kotlin
    require(argumentType in argumentTypes) { "No Stripe argument resolver for ${type.name} on $method" }
    return { if (nullable) resolveOrNull(argumentType) else resolve(argumentType) }
}

private fun handlerFor(
    method: Method,
    factory: ConfigurableListableBeanFactory,
    argumentTypes: Set<KClass<*>>,
    bean: () -> Any,
): StripeHandler<*> {
    val suspending = KotlinDetector.isSuspendingFunction(method)
    val parameters = method.parameterTypes.toList().dropLast(if (suspending) 1 else 0)
    val extras = parameters.drop(1)
    require(Modifier.isPublic(method.modifiers) && !Modifier.isStatic(method.modifiers) &&
        parameters.isNotEmpty() && StripeObject::class.java.isAssignableFrom(parameters.first()) &&
        extras.distinct().size == extras.size
    ) { "@StripeEvent requires a public instance method with a Stripe model and distinct arguments: $method" }
    val kotlinParameters = method.kotlinFunction?.valueParameters
    val arguments = extras.mapIndexed { index, type ->
        val nullable = kotlinParameters?.getOrNull(index + 1)?.type?.isMarkedNullable == true
        argumentFor(type, nullable, argumentTypes, method)
    }
    val supportedReturn = when {
        suspending -> method.kotlinFunction?.returnType?.classifier == Unit::class
        else -> method.returnType == Void.TYPE || method.returnType == Mono::class.java
    }
    require(supportedReturn) { "@StripeEvent must return Unit, void or Mono: $method" }

    val type = parameters.first().asSubclass(StripeObject::class.java)
    val event = method.getAnnotation(StripeEvent::class.java)
    val raw = method.getAnnotation(StripeEventName::class.java)
    require(event == null || raw == null) { "Use either @StripeEvent or @StripeEventName on $method" }
    // ALL is the annotation default. The core still requires a bounded expression.
    val eventName = if (event != null) {
        event.value.takeUnless { it == StripeEventType.ALL }?.value
    } else requireNotNull(raw).value
    val conditionType = event?.condition ?: requireNotNull(raw).condition
    return factory.bindHandler(eventName, type, conditionType, method) {
        val target = bean()
        val args = Array<Any?>(parameters.size) { index ->
            if (index == 0) data else arguments[index - 1](this)
        }
        val invocable = AopUtils.selectInvocableMethod(method, target.javaClass)
        if (suspending) {
            requireNotNull(invocable.kotlinFunction).callSuspend(target, *args)
        } else {
            val result = withContext(Dispatchers.IO) { ReflectionUtils.invokeMethod(invocable, target, *args) }
            if (result is Mono<*>) result.awaitSingleOrNull()
        }
    }
}

private fun <T : StripeObject> ConfigurableListableBeanFactory.bindHandler(
    eventName: String?,
    type: Class<T>,
    conditionType: KClass<out StripeCondition<*>>,
    method: Method,
    receive: suspend StripeEventContext<T>.() -> Unit,
): StripeHandler<T> {
    val name = "${method.declaringClass.simpleName}.${method.name}"
    val selector = eventName?.let { eventType(it) }
    if (conditionType == StripeCondition::class) {
        return StripeHandler(type, requireNotNull(selector) { "Specify an event or bounded condition on $name" }, name, receive)
    }

    val model = ResolvableType.forClass(conditionType.java)
        .`as`(StripeCondition::class.java).getGeneric(0).resolve()
    require(model != null && model.isAssignableFrom(type)) {
        "${conditionType.qualifiedName} cannot evaluate ${type.name} for $method"
    }
    // The annotation erases T. The check above ensures this bean can accept the handler's model.
    @Suppress("UNCHECKED_CAST")
    val condition = getBean(conditionType.java) as StripeCondition<T>
    return StripeHandler(type, selector?.and(condition) ?: condition, name, receive)
}
