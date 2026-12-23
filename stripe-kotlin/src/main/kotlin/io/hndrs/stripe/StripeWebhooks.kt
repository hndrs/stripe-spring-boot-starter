package io.hndrs.stripe

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.stripe.StripeClient
import com.stripe.exception.SignatureVerificationException
import com.stripe.model.Event
import com.stripe.model.StripeObject
import com.stripe.net.Webhook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Event names supplied by the application's Stripe Java SDK. */
typealias StripeEventType = com.stripe.param.WebhookEndpointCreateParams.EnabledEvent

/** Offloads a blocking Stripe Java call. Cancellation does not undo a submitted request. */
suspend fun <T> StripeClient.await(request: StripeClient.() -> T): T =
    withContext(Dispatchers.IO) { request(this@await) }

internal val supportsContext = Event::class.java.methods.any { it.name == "getContext" }

private val conditionLog = LoggerFactory.getLogger("io.hndrs.stripe.conditions")

@PublishedApi
internal fun <T : StripeObject> eventSelector(name: String, condition: StripeCondition<T>?): StripeCondition<T> {
    val selector = eventType(name)
    return if (condition == null) selector else selector and condition
}

class StripeHandler<T : StripeObject>(
    private val type: Class<T>,
    condition: StripeCondition<T>,
    private val name: String = type.simpleName,
    private val receive: suspend StripeEventContext<T>.() -> Unit,
) {
    constructor(
        type: Class<T>,
        condition: StripeCondition<T>,
        name: String = type.simpleName,
        receive: suspend (T, Event) -> Unit,
    ) : this(type, condition, name, { -> receive(data, event) })

    constructor(
        eventType: String,
        type: Class<T>,
        condition: StripeCondition<T>?,
        receive: suspend (T, Event) -> Unit,
    ) : this(type, eventSelector(eventType, condition), type.simpleName, receive)

    constructor(eventType: String, type: Class<T>, receive: suspend (T, Event) -> Unit) :
        this(eventType, type, null, receive)

    private val root = condition.expression
    val eventTypes = requireNotNull((root.scope as? EventScope.Restricted)?.events) {
        "Unbounded condition for $name. Include an event type on every OR branch."
    }

    /** Null for a handler subscribed to multiple event types. */
    val eventType: String? get() = eventTypes.singleOrNull()

    init {
        require(eventTypes.isNotEmpty()) { "No event can satisfy the condition for $name" }
    }

    internal fun logRegistration() {
        if (conditionLog.isDebugEnabled) conditionLog.debug("Registered Stripe handler {}\n{}", name, root.render())
    }

    internal suspend fun dispatch(delivery: StripeEventContext<StripeObject>): Boolean {
        check(type.isInstance(delivery.data)) {
            "Expected ${type.name} for ${delivery.event.type}, received ${delivery.data.javaClass.name}"
        }
        @Suppress("UNCHECKED_CAST")
        val context = delivery as StripeEventContext<T>
        val matched = if (conditionLog.isDebugEnabled) trace(context) else root.matches(context)
        if (matched) context.receive()
        return matched
    }

    private suspend fun trace(context: StripeEventContext<T>): Boolean {
        val report = ConditionReport(root)
        val start = System.nanoTime()
        try {
            return root.run(context, report)
        } finally {
            val result = when (report.status) {
                ConditionStatus.MATCHED -> "MATCHED"
                ConditionStatus.ERROR -> "ERROR"
                else -> "SKIPPED"
            }
            conditionLog.debug(
                "Stripe event {} | Handler: {}\n{}\nResult: {} ({}ms)",
                context.event.id, name, report.render(), result, (System.nanoTime() - start) / 1_000_000,
            )
        }
    }
}

inline fun <reified T : StripeObject> stripeHandler(
    condition: StripeCondition<T>,
    name: String = T::class.java.simpleName,
    noinline receive: suspend StripeEventContext<T>.() -> Unit,
) = StripeHandler(T::class.java, condition, name, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: StripeEventType,
    condition: StripeCondition<T>? = null,
    noinline receive: suspend StripeEventContext<T>.() -> Unit,
) = stripeHandler<T>(eventType.value, condition, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: String,
    condition: StripeCondition<T>? = null,
    noinline receive: suspend StripeEventContext<T>.() -> Unit,
) = StripeHandler(T::class.java, eventSelector(eventType, condition), receive = receive)

inline fun <reified T : StripeObject> stripeHandler(
    condition: StripeCondition<T>,
    name: String = T::class.java.simpleName,
    noinline receive: suspend (T, Event) -> Unit,
) = StripeHandler(T::class.java, condition, name, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: StripeEventType,
    noinline receive: suspend (T, Event) -> Unit,
) = stripeHandler<T>(eventType.value, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: String,
    noinline receive: suspend (T, Event) -> Unit,
) = StripeHandler(eventType, T::class.java, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: StripeEventType,
    condition: StripeCondition<T>,
    noinline receive: suspend (T, Event) -> Unit,
) = stripeHandler<T>(eventType.value, condition, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: String,
    condition: StripeCondition<T>,
    noinline receive: suspend (T, Event) -> Unit,
) = StripeHandler(eventType, T::class.java, condition, receive)

enum class Delivery { REJECTED, IGNORED, HANDLED }

/** Stripe v1 snapshot events. A normal return acknowledges delivery. Handler failures propagate. */
class StripeWebhooks(
    private val signingSecret: String,
    handlers: List<StripeHandler<*>>,
    private val accounts: StripeAccounts? = null,
    resolvers: List<StripeArgumentResolver<*>> = emptyList(),
) {
    private val arguments = buildMap {
        for (resolver in resolvers) {
            require(put(resolver.type, resolver) == null) {
                "Multiple Stripe argument resolvers for ${resolver.type.qualifiedName}"
            }
        }
    }

    private val routes = handlers.flatMap { handler ->
        handler.eventTypes.map { it to handler }
    }.groupBy({ it.first }, { it.second })

    val eventTypes: Set<String> get() = routes.keys.toSet()

    init {
        require(signingSecret.isNotBlank())
        handlers.forEach { it.logRegistration() }
    }

    suspend fun receive(payload: String, signature: String): Delivery {
        // The SDK expects key=value pairs and parses the timestamp as a Long.
        if (signature.split(',').any { '=' !in it }) return Delivery.REJECTED
        val event = try {
            Webhook.constructEvent(payload, signature, signingSecret)
        } catch (_: SignatureVerificationException) {
            return Delivery.REJECTED
        } catch (_: NumberFormatException) {
            return Delivery.REJECTED
        } catch (_: JsonParseException) {
            return Delivery.REJECTED
        }
        if (event?.type.isNullOrBlank()) return Delivery.REJECTED
        val matching = routes[event.type] ?: return Delivery.IGNORED
        val value = event.dataObjectDeserializer.getObject().orElseThrow {
            IllegalStateException("Cannot decode ${event.type} with Stripe API version ${event.apiVersion}")
        }
        // Older SDKs omit the context field. Never treat a contextual event as a platform event.
        val hasContext = if (supportsContext) event.context != null else {
            JsonParser.parseString(payload).asJsonObject.get("context")?.isJsonNull == false
        }
        val delivery = StripeEventContext(event, value, accounts, hasContext, arguments)
        var result = Delivery.IGNORED
        for (handler in matching) {
            if (handler.dispatch(delivery)) result = Delivery.HANDLED
        }
        return result
    }
}
