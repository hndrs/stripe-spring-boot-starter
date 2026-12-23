package io.hndrs.stripe

import com.stripe.model.Event
import com.stripe.model.StripeObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.core.KotlinDetector
import org.springframework.core.MethodIntrospector
import org.springframework.util.ClassUtils
import org.springframework.util.ReflectionUtils
import reactor.core.publisher.Mono
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.full.callSuspend
import kotlin.reflect.jvm.kotlinFunction

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class StripeEvent(val value: StripeEventType)

/** For event names that are not in the installed Stripe SDK. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class StripeEventName(val value: String)

internal fun annotatedHandlers(factory: ConfigurableListableBeanFactory): List<StripeHandler<*>> =
    factory.getBeanNamesForType(Any::class.java, false, false).flatMap { name ->
        val type = factory.getType(name, false) ?: return@flatMap emptyList()
        val methods = MethodIntrospector.selectMethods(
            ClassUtils.getUserClass(type),
            ReflectionUtils.MethodFilter {
                it.isAnnotationPresent(StripeEvent::class.java) || it.isAnnotationPresent(StripeEventName::class.java)
            },
        )
        methods.map { method -> handlerFor(method) { factory.getBean(name) } }
    }

private fun handlerFor(method: Method, bean: () -> Any): StripeHandler<*> {
    val suspending = KotlinDetector.isSuspendingFunction(method)
    val parameters = method.parameterTypes.toList().dropLast(if (suspending) 1 else 0)
    require(Modifier.isPublic(method.modifiers) && !Modifier.isStatic(method.modifiers) &&
        parameters.size in 1..2 && StripeObject::class.java.isAssignableFrom(parameters.first()) &&
        (parameters.size == 1 || parameters.last() == Event::class.java)
    ) { "@StripeEvent requires a public instance method with a Stripe model and optional Event: $method" }
    val supportedReturn = when {
        suspending -> method.kotlinFunction?.returnType?.classifier == Unit::class
        else -> method.returnType == Void.TYPE || method.returnType == Mono::class.java
    }
    require(supportedReturn) { "@StripeEvent must return Unit, void or Mono: $method" }

    val type = parameters.first().asSubclass(StripeObject::class.java)
    val event = method.getAnnotation(StripeEvent::class.java)
    val raw = method.getAnnotation(StripeEventName::class.java)
    require(event == null || raw == null) { "Use either @StripeEvent or @StripeEventName on $method" }
    val eventName = event?.value?.value ?: requireNotNull(raw).value
    return StripeHandler(eventName, type) { model, event ->
        val target = bean()
        val args = if (parameters.size == 1) arrayOf(model) else arrayOf(model, event)
        val invocable = AopUtils.selectInvocableMethod(method, target.javaClass)
        if (suspending) {
            requireNotNull(invocable.kotlinFunction).callSuspend(target, *args)
        } else {
            val result = withContext(Dispatchers.IO) { ReflectionUtils.invokeMethod(invocable, target, *args) }
            if (result is Mono<*>) result.awaitSingleOrNull()
        }
    }
}
