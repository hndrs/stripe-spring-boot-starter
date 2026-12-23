package io.hndrs.autoconfiguration

import com.stripe.Stripe
import com.stripe.StripeClient
import io.hndrs.stripe.ConnectedAccountResolver
import io.hndrs.stripe.StripeAccounts
import io.hndrs.stripe.StripeArgumentResolver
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
import org.springframework.core.ResolvableType

@AutoConfiguration
@ConditionalOnClass(Stripe::class)
class StripeWebhookAutoConfiguration {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(StripeClient::class)
    @ConditionalOnMissingBean(StripeClient::class)
    @ConditionalOnProperty("hndrs.stripe.api-key")
    class ClientConfiguration {
        @Bean
        fun stripeClient(accounts: StripeAccounts) = accounts.platformClient

        @Bean
        @ConditionalOnMissingBean
        fun stripeAccounts(
            @Value("\${hndrs.stripe.api-key}") key: String,
            factory: ConfigurableListableBeanFactory,
        ): StripeAccounts {
            val resolver = ConnectedAccountResolver<Any> { source ->
                val type = ResolvableType.forClassWithGenerics(ConnectedAccountResolver::class.java, source.javaClass)
                factory.getBeanProvider<ConnectedAccountResolver<Any>>(type).getObject().resolve(source)
            }
            return StripeAccounts(key, resolver)
        }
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
        resolvers: List<StripeArgumentResolver<*>>,
        factory: ConfigurableListableBeanFactory,
    ): StripeEventWebhook {
        val routes = handlers + annotatedHandlers(factory, resolvers.map { it.type }.toSet())
        val accounts = factory.getBeanProvider(StripeAccounts::class.java).ifAvailable
        val webhooks = StripeWebhooks(secret, routes, accounts, resolvers)
        if (mode == RegistrationMode.ADDITIVE && routes.isNotEmpty()) {
            require(endpointId.isNotBlank()) { "Set hndrs.stripe.webhook.endpoint-id for ADDITIVE registration" }
            val client = factory.getBean(StripeClient::class.java)
            runBlocking { client.addWebhookEvents(endpointId, webhooks) }
        }
        return StripeEventWebhook(webhooks)
    }
}
