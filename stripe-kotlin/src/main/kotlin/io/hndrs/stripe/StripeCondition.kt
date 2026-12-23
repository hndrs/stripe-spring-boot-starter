package io.hndrs.stripe

import com.google.gson.JsonParser
import com.stripe.StripeClient
import com.stripe.model.Event
import com.stripe.model.StripeObject

class StripeEventContext<out T : StripeObject> internal constructor(
    val event: Event,
    val data: T,
    accounts: StripeAccounts?,
    internal val hasContext: Boolean,
) {
    constructor(event: Event, data: T) : this(event, data, null, supportsContext && event.context != null)

    // Capture routing inputs before handing the mutable SDK event to application code.
    val accountId: AccountId? = event.account?.let(::AccountId)
    private val live = event.livemode

    /** Shared across conditions and handlers for this delivery. Use await for blocking SDK calls. */
    val stripe: StripeClient by lazy {
        check(!hasContext) { "Stripe authentication contexts are unsupported for webhook client access" }
        checkNotNull(accounts) { "Configure StripeAccounts to access the webhook client" }
            .eventClient(accountId, live)
    }

    internal val snapshot by lazy { JsonParser.parseString(event.dataObjectDeserializer.rawJson).asJsonObject }
    val previous: Map<String, Any?> = event.data.previousAttributes.orEmpty()
}

/** Over-approximation of the event names that can satisfy a condition. */
sealed interface EventScope {
    data object Unbounded : EventScope
    data class Restricted(val events: Set<String>) : EventScope
}

fun interface StripeCondition<in T : StripeObject> {
    suspend fun matches(context: StripeEventContext<T>): Boolean

    // A delegated condition forwards this property, preserving the underlying tree.
    val expression: ConditionExpression<T>
        get() {
            val label = javaClass.simpleName.takeUnless { javaClass.isSynthetic || it.isBlank() } ?: "Predicate"
            return condition(label) { matches(this) }
        }

    val scope: EventScope get() = expression.scope
}

fun <T : StripeObject> condition(
    name: String,
    predicate: suspend StripeEventContext<T>.() -> Boolean,
): ConditionExpression<T> = ConditionExpression(name, EventScope.Unbounded) { context, _ -> context.predicate() }

fun eventType(type: StripeEventType) = eventType(type.value)

fun eventType(name: String): ConditionExpression<StripeObject> {
    require(name.isNotBlank() && name != "*") { "Specify a concrete Stripe event name" }
    return ConditionExpression("EventType($name)", EventScope.Restricted(setOf(name))) { context, _ ->
        context.event.type == name
    }
}

infix fun StripeEventType.or(other: StripeEventType) = eventType(this) or eventType(other)
infix fun <T : StripeObject> StripeCondition<T>.or(other: StripeEventType) = this or eventType(other)
infix fun <T : StripeObject> StripeEventType.and(other: StripeCondition<T>) = eventType(this) and other

infix fun <T : StripeObject> StripeCondition<T>.and(other: StripeCondition<T>): ConditionExpression<T> {
    val left = expression
    val right = other.expression
    val a = left.scope
    val b = right.scope
    val scope = when {
        a is EventScope.Restricted && b is EventScope.Restricted -> EventScope.Restricted(a.events intersect b.events)
        a is EventScope.Restricted -> a
        else -> b
    }
    return ConditionExpression("AND", scope, listOf(left, right)) { context, trace ->
        left.run(context, trace?.children?.get(0)) && right.run(context, trace?.children?.get(1))
    }
}

infix fun <T : StripeObject> StripeCondition<T>.or(other: StripeCondition<T>): ConditionExpression<T> {
    val left = expression
    val right = other.expression
    val a = left.scope
    val b = right.scope
    val scope = if (a is EventScope.Restricted && b is EventScope.Restricted) {
        EventScope.Restricted(a.events + b.events)
    } else EventScope.Unbounded
    return ConditionExpression("OR", scope, listOf(left, right)) { context, trace ->
        left.run(context, trace?.children?.get(0)) || right.run(context, trace?.children?.get(1))
    }
}

operator fun <T : StripeObject> StripeCondition<T>.not(): ConditionExpression<T> {
    val operand = expression
    return ConditionExpression("NOT", EventScope.Unbounded, listOf(operand)) { context, trace ->
        !operand.run(context, trace?.children?.first())
    }
}
