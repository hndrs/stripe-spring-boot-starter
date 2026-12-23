package io.hndrs.autoconfiguration

import com.stripe.Stripe
import com.stripe.StripeClient
import io.hndrs.stripe.StripeEventWebhook
import io.hndrs.stripe.StripeHandler
import io.hndrs.stripe.StripeWebhooks
import io.hndrs.stripe.addWebhookEvents
import io.hndrs.stripe.annotatedHandlers
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@AutoConfiguration
@ConditionalOnClass(Stripe::class)
class StripeWebhookAutoConfiguration {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(StripeClient::class)
    class ClientConfiguration {
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty("hndrs.stripe.api-key")
        fun stripeClient(@Value("\${hndrs.stripe.api-key}") key: String) =
            StripeClient(key.also { require(it.isNotBlank()) })
    }

    enum class RegistrationMode { DISABLED, ADDITIVE }

    @Bean
    @ConditionalOnWebApplication
    @ConditionalOnMissingBean
    @ConditionalOnProperty("hndrs.stripe.signing-secret")
    fun stripeEventWebhook(
        @Value("\${hndrs.stripe.signing-secret}") secret: String,
        @Value("\${hndrs.stripe.webhook.registration.mode:DISABLED}") mode: RegistrationMode,
        @Value("\${hndrs.stripe.webhook.endpoint-id:}") endpointId: String,
        handlers: List<StripeHandler<*>>,
        factory: ConfigurableListableBeanFactory,
    ): StripeEventWebhook {
        val routes = handlers + annotatedHandlers(factory)
        val webhooks = StripeWebhooks(secret, routes)
        if (mode == RegistrationMode.ADDITIVE && routes.isNotEmpty()) {
            require(endpointId.isNotBlank()) { "Set hndrs.stripe.webhook.endpoint-id for ADDITIVE registration" }
            val client = factory.getBean(StripeClient::class.java)
            runBlocking { client.addWebhookEvents(endpointId, webhooks) }
        }
        return StripeEventWebhook(webhooks)
    }
}
