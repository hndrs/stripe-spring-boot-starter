package io.hndrs.stripe

import com.stripe.StripeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@JvmInline
value class AccountId(val value: String) {
    init {
        require(value.startsWith("acct_") && value.length > 5 && value.none { it.isWhitespace() }) {
            "Expected a Stripe account ID starting with acct_"
        }
    }
}

/** Resolve an authorized business identifier or throw if no connected account is available. */
fun interface ConnectedAccountResolver<in T> {
    suspend fun resolve(source: T): AccountId
}

/** Creates an independent Stripe SDK client for each connected account block. */
class StripeAccounts(
    private val apiKey: String,
    private val resolver: ConnectedAccountResolver<Any>? = null,
    private val configure: StripeClient.StripeClientBuilder.() -> Unit = {},
) {
    init {
        require(apiKey.isNotBlank()) { "A Stripe API key is required" }
    }

    private fun client(account: AccountId?) = StripeClient.builder()
        .apply(configure)
        .setApiKey(apiKey)
        .setStripeAccount(account?.value)
        .build()

    val platformClient: StripeClient = client(null)

    internal fun eventClient(account: AccountId?, live: Boolean?): StripeClient {
        val keyIsLive = when {
            apiKey.startsWith("sk_live_") || apiKey.startsWith("rk_live_") -> true
            apiKey.startsWith("sk_test_") || apiKey.startsWith("rk_test_") -> false
            else -> error("Cannot determine the Stripe API key mode for webhook client access")
        }
        check(live == keyIsLive) { "Stripe event livemode is missing or does not match the API key" }
        return if (account == null) platformClient else client(account)
    }

    /** Run as the platform, including when called inside a connected account block. */
    suspend fun <R> withPlatform(block: suspend StripeClient.() -> R): R =
        withContext(Dispatchers.IO) { platformClient.block() }

    /** Runs blocking SDK calls on Dispatchers.IO without changing the platform client. */
    suspend fun <R> withAccount(account: AccountId, block: suspend StripeClient.() -> R): R =
        withContext(Dispatchers.IO) { client(account).block() }

    /** Resolve a business identifier using the configured resolver, if available. */
    suspend fun <R> withAccount(source: Any, block: suspend StripeClient.() -> R): R {
        val configured = checkNotNull(resolver) {
            "No resolver configured for ${source.javaClass.name}. Use withAccount(source, resolver) { ... }."
        }
        return withAccount(source, configured, block)
    }

    suspend fun <T, R> withAccount(
        source: T,
        resolver: ConnectedAccountResolver<T>,
        block: suspend StripeClient.() -> R,
    ): R = withAccount(resolver.resolve(source), block)
}
