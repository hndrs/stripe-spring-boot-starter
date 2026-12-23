package io.hndrs.stripe

import com.stripe.model.Event
import com.stripe.model.StripeObject

class StripeEventContext<out T : StripeObject>(val event: Event, val data: T) {
    val previous: Map<String, Any?> = event.data.previousAttributes.orEmpty()
}

/** A suspending predicate evaluated after signature verification and model validation. */
fun interface StripeCondition<T : StripeObject> {
    suspend fun matches(context: StripeEventContext<T>): Boolean

    infix fun and(other: StripeCondition<T>): StripeCondition<T> =
        StripeCondition { matches(it) && other.matches(it) }

    infix fun or(other: StripeCondition<T>): StripeCondition<T> =
        StripeCondition { matches(it) || other.matches(it) }

    operator fun not(): StripeCondition<T> = StripeCondition { !matches(it) }
}
