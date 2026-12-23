package io.hndrs.stripe

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.reflect.KClass

/** Return null for an absent record. Throw on lookup failure. Both outcomes are cached per delivery. */
class StripeArgumentResolver<T : Any>(
    val type: KClass<T>,
    internal val lookup: suspend StripeEventContext<*>.() -> T?,
) {
    init {
        require(type.java.typeParameters.isEmpty()) { "Use a concrete argument type instead of ${type.qualifiedName}" }
    }
}

inline fun <reified T : Any> stripeArgumentResolver(
    noinline lookup: suspend StripeEventContext<*>.() -> T?,
) = StripeArgumentResolver(T::class, lookup)

internal class DeliveryArguments(
    private val resolvers: Map<KClass<*>, StripeArgumentResolver<*>>,
) {
    private val results = mutableMapOf<KClass<*>, Lookup>()

    // Track dependencies across suspension and child coroutines so cycles fail instead of awaiting themselves.
    private class Lookup(val owner: DeliveryArguments) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Lookup>
        val result = CompletableDeferred<Any?>()
        val dependencies = mutableSetOf<Lookup>()

        fun reaches(other: Lookup): Boolean =
            this === other || dependencies.any { !it.result.isCompleted && it.reaches(other) }
    }

    suspend fun resolve(type: KClass<*>, context: StripeEventContext<*>): Any? {
        val resolver = checkNotNull(resolvers[type]) { "No Stripe argument resolver for ${type.qualifiedName}" }
        val parent = coroutineContext[Lookup]?.takeIf { it.owner === this }
        var started = false
        val lookup = synchronized(results) {
            val current = results.getOrPut(type) {
                started = true
                Lookup(this)
            }
            if (parent != null && !current.result.isCompleted) {
                check(!current.reaches(parent)) { "Circular Stripe argument resolution for ${type.qualifiedName}" }
                parent.dependencies.add(current)
            }
            current
        }
        if (!started) return lookup.result.await()

        try {
            val value = withContext(lookup) { resolver.lookup(context) }
            lookup.result.complete(value)
            return value
        } catch (failure: Throwable) {
            lookup.result.completeExceptionally(failure)
            throw failure
        }
    }
}
