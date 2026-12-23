package io.hndrs.stripe.ktor

import com.stripe.StripeClient
import io.hndrs.stripe.ConnectedAccountResolver
import io.hndrs.stripe.Delivery
import io.hndrs.stripe.StripeAccounts
import io.hndrs.stripe.StripeAccountsBuilder
import io.hndrs.stripe.StripeWebhooks
import io.hndrs.stripe.StripeWebhooksBuilder
import io.hndrs.stripe.addWebhookEvents
import io.hndrs.stripe.stripeAccounts
import io.hndrs.stripe.stripeWebhooks
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.post
import io.ktor.util.AttributeKey
import kotlinx.coroutines.runBlocking

enum class WebhookRegistrationMode { DISABLED, ADDITIVE }

/** Configures the SDK client and outbound connected account lookups. */
class StripeClientConfiguration internal constructor(
    @PublishedApi internal val builder: StripeAccountsBuilder,
) {
    fun configure(block: StripeClient.StripeClientBuilder.() -> Unit) = builder.client(block)

    inline fun <reified T : Any> accountResolver(resolver: ConnectedAccountResolver<T>) =
        builder.resolver<T>(resolver)
}

/** Defaults come from hndrs.stripe. Values assigned in install(StripeIntegration) take precedence. */
class StripeConfiguration internal constructor(config: ApplicationConfig) {
    var apiKey: String? = config.propertyOrNull("api-key")?.getString()
    var signingSecret: String? = config.propertyOrNull("signing-secret")?.getString()
    var webhookPath: String = config.propertyOrNull("webhook-path")?.getString() ?: "/stripe-events"
    var endpointId: String? = config.propertyOrNull("webhook.endpoint-id")?.getString()
    var registrationMode: WebhookRegistrationMode = config.propertyOrNull("webhook.registration.mode")
        ?.getString()?.let { WebhookRegistrationMode.valueOf(it.uppercase()) } ?: WebhookRegistrationMode.DISABLED

    private var configureClient: (StripeAccountsBuilder.() -> Unit)? = null
    private var configureWebhooks: (StripeWebhooksBuilder.() -> Unit)? = null

    fun client(block: StripeClientConfiguration.() -> Unit) {
        require(configureClient == null) { "Configure the Stripe client only once" }
        configureClient = { StripeClientConfiguration(this).block() }
    }

    fun webhooks(configure: StripeWebhooksBuilder.() -> Unit) {
        require(configureWebhooks == null) { "Configure Stripe webhooks only once" }
        configureWebhooks = configure
    }

    internal fun buildAccounts(): StripeAccounts? {
        require(apiKey != null || configureClient == null) { "Set hndrs.stripe.api-key to configure the Stripe client" }
        return apiKey?.let { stripeAccounts(it, configureClient ?: {}) }
    }

    internal fun buildWebhooks(accounts: StripeAccounts?): StripeWebhooks? {
        require(signingSecret != null || configureWebhooks == null) {
            "Set hndrs.stripe.signing-secret to configure webhooks"
        }
        return signingSecret?.let { secret ->
            stripeWebhooks(secret) {
                if (accounts != null) accounts(accounts)
                configureWebhooks?.invoke(this)
            }
        }
    }
}

private class Integration(config: StripeConfiguration) {
    val accounts = config.buildAccounts()
    val webhooks = config.buildWebhooks(accounts)
    val path = config.webhookPath
    private val mode = config.registrationMode
    private val endpointId = config.endpointId

    // Only mounted routes subscribe. Multiple mounts share the same startup update.
    val mountedWebhooks by lazy {
        val hooks = checkNotNull(webhooks) { "Set hndrs.stripe.signing-secret before mounting stripeWebhook()" }
        require(path.isNotBlank()) { "Set a non-blank hndrs.stripe.webhook-path" }
        if (mode == WebhookRegistrationMode.ADDITIVE && hooks.eventTypes.isNotEmpty()) {
            require(!endpointId.isNullOrBlank()) { "Set hndrs.stripe.webhook.endpoint-id for ADDITIVE registration" }
            val client = checkNotNull(accounts) { "Set hndrs.stripe.api-key for ADDITIVE registration" }.platformClient
            runBlocking { client.addWebhookEvents(endpointId, hooks) }
        }
        hooks
    }
}

private val integrationKey = AttributeKey<Integration>("io.hndrs.stripe.ktor")

/** Installs Stripe services without exposing an HTTP endpoint. */
val StripeIntegration = createApplicationPlugin(
    name = "StripeIntegration",
    configurationPath = "hndrs.stripe",
    createConfiguration = ::StripeConfiguration,
) {
    application.attributes.put(integrationKey, Integration(pluginConfig))
}

private val Application.integration: Integration
    get() = checkNotNull(attributes.getOrNull(integrationKey)) { "Install StripeIntegration first" }

val Application.stripeAccounts: StripeAccounts
    get() = checkNotNull(integration.accounts) { "Set hndrs.stripe.api-key to use stripeAccounts" }

/** Mount the configured POST endpoint under this route, preserving the original signed request body. */
fun Route.stripeWebhook(): Route {
    val integration = application.integration
    val webhooks = integration.mountedWebhooks
    return post(integration.path) {
        val signature = call.request.headers["Stripe-Signature"]
            ?: return@post call.respond(HttpStatusCode.BadRequest)
        val payload = call.receive<ByteArray>().decodeToString()
        val status = when (webhooks.receive(payload, signature)) {
            Delivery.REJECTED -> HttpStatusCode.BadRequest
            Delivery.IGNORED, Delivery.HANDLED -> HttpStatusCode.NoContent
        }
        call.respond(status)
    }
}
