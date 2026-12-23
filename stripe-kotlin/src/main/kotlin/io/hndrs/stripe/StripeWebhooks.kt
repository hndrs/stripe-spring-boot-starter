package io.hndrs.stripe

import com.google.gson.JsonParseException
import com.stripe.StripeClient
import com.stripe.exception.SignatureVerificationException
import com.stripe.model.Event
import com.stripe.model.StripeObject
import com.stripe.net.Webhook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Event names supplied by the application's Stripe Java SDK. */
typealias StripeEventType = com.stripe.param.WebhookEndpointCreateParams.EnabledEvent

/** Offloads a blocking Stripe Java call. Cancellation does not undo a submitted request. */
suspend fun <T> StripeClient.await(request: StripeClient.() -> T): T =
    withContext(Dispatchers.IO) { request(this@await) }

class StripeHandler<T : StripeObject>(
    val eventType: String,
    private val type: Class<T>,
    private val condition: StripeCondition<in T>?,
    private val receive: suspend (T, Event) -> Unit,
) {
    constructor(eventType: String, type: Class<T>, receive: suspend (T, Event) -> Unit) :
        this(eventType, type, null, receive)

    init {
        require(eventType.isNotBlank() && eventType != "*") { "Specify a concrete Stripe event name" }
    }

    internal suspend fun dispatch(value: StripeObject, event: Event): Boolean {
        check(type.isInstance(value)) { "Expected ${type.name} for $eventType, received ${value.javaClass.name}" }
        val model = type.cast(value)
        if (condition != null && !condition.matches(StripeEventContext(event, model))) return false
        receive(model, event)
        return true
    }
}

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
    condition: StripeCondition<in T>,
    noinline receive: suspend (T, Event) -> Unit,
) = stripeHandler<T>(eventType.value, condition, receive)

inline fun <reified T : StripeObject> stripeHandler(
    eventType: String,
    condition: StripeCondition<in T>,
    noinline receive: suspend (T, Event) -> Unit,
) = StripeHandler(eventType, T::class.java, condition, receive)

enum class Delivery { REJECTED, IGNORED, HANDLED }

/** Stripe v1 snapshot events. A normal return acknowledges delivery. Handler failures propagate. */
class StripeWebhooks(
    private val signingSecret: String,
    handlers: List<StripeHandler<*>>,
) {
    private val routes = handlers.groupBy { it.eventType }

    val eventTypes: Set<String> get() = routes.keys.toSet()

    init { require(signingSecret.isNotBlank()) }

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
        var result = Delivery.IGNORED
        for (handler in matching) {
            if (handler.dispatch(value, event)) result = Delivery.HANDLED
        }
        return result
    }
}
