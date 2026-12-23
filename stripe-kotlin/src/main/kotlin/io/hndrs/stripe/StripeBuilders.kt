package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.model.StripeObject
import kotlin.reflect.KClass

@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
internal annotation class StripeDsl

fun stripeAccounts(apiKey: String, configure: StripeAccountsBuilder.() -> Unit): StripeAccounts =
    StripeAccountsBuilder().apply(configure).build(apiKey)

@StripeDsl
class StripeAccountsBuilder internal constructor() {
    private var configureClient: (StripeClient.StripeClientBuilder.() -> Unit)? = null
    private val resolvers = mutableMapOf<KClass<*>, ConnectedAccountResolver<Any>>()

    fun client(configure: @StripeDsl StripeClient.StripeClientBuilder.() -> Unit) {
        require(configureClient == null) { "Configure the Stripe client only once" }
        configureClient = configure
    }

    /** Match the exact runtime class of the business identifier. */
    inline fun <reified T : Any> resolver(resolver: ConnectedAccountResolver<T>) =
        addResolver(T::class, resolver)

    @PublishedApi
    internal fun <T : Any> addResolver(type: KClass<T>, resolver: ConnectedAccountResolver<T>) {
        require(type.java.typeParameters.isEmpty()) { "Use a concrete identifier type instead of ${type.qualifiedName}" }
        require(type !in resolvers) { "Multiple connected account resolvers for ${type.qualifiedName}" }
        resolvers[type] = ConnectedAccountResolver { resolver.resolve(type.javaObjectType.cast(it)) }
    }

    internal fun build(apiKey: String): StripeAccounts {
        val mappings = resolvers.toMap()
        val resolver = ConnectedAccountResolver<Any> { source ->
            checkNotNull(mappings[source::class]) {
                "No connected account resolver for ${source::class.qualifiedName}"
            }.resolve(source)
        }
        return StripeAccounts(apiKey, resolver, configureClient ?: {})
    }
}

fun stripeWebhooks(signingSecret: String, configure: StripeWebhooksBuilder.() -> Unit): StripeWebhooks =
    StripeWebhooksBuilder().apply(configure).build(signingSecret)

@StripeDsl
class StripeWebhooksBuilder internal constructor() {
    private var configuredAccounts: StripeAccounts? = null
    private val handlers = mutableListOf<StripeHandler<*>>()
    private val resolvers = mutableListOf<StripeArgumentResolver<*>>()

    fun accounts(accounts: StripeAccounts) {
        require(configuredAccounts == null) { "Configure Stripe accounts only once" }
        configuredAccounts = accounts
    }

    fun register(handler: StripeHandler<*>) {
        handlers.add(handler)
    }

    fun register(resolver: StripeArgumentResolver<*>) {
        resolvers.add(resolver)
    }

    inline fun <reified T : Any> resolver(
        noinline lookup: suspend @StripeDsl StripeEventContext<*>.() -> T?,
    ) = register(stripeArgumentResolver<T>(lookup))

    inline fun <reified T : StripeObject> on(
        condition: StripeCondition<T>,
        name: String = T::class.java.simpleName,
        noinline receive: suspend @StripeDsl StripeEventContext<T>.() -> Unit,
    ) = register(stripeHandler(condition, name, receive))

    inline fun <reified T : StripeObject> on(
        eventType: StripeEventType,
        condition: StripeCondition<T>? = null,
        noinline receive: suspend @StripeDsl StripeEventContext<T>.() -> Unit,
    ) = register(stripeHandler(eventType, condition, receive))

    inline fun <reified T : StripeObject> on(
        eventType: String,
        condition: StripeCondition<T>? = null,
        noinline receive: suspend @StripeDsl StripeEventContext<T>.() -> Unit,
    ) = register(stripeHandler(eventType, condition, receive))

    internal fun build(signingSecret: String) = StripeWebhooks(signingSecret, handlers, configuredAccounts, resolvers)
}
