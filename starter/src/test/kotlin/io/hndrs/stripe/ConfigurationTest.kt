package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.model.Customer
import io.hndrs.autoconfiguration.StripeWebhookAutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.context.annotation.Configuration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConfigurationTest {
    private val runner = WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StripeWebhookAutoConfiguration::class.java))

    @Test fun clientOnly() {
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example").run {
            assertNotNull(it.getBean(StripeClient::class.java))
            assertTrue(it.getBeansOfType(StripeEventWebhook::class.java).isEmpty())
        }
    }

    @Test fun respectsExistingClient() {
        val client = StripeClient("sk_test_custom")
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example")
            .withBean(StripeClient::class.java, { client }).run {
                assertSame(client, it.getBean(StripeClient::class.java))
            }
    }

    @Configuration(proxyBeanMethods = false)
    class Listener {
        @StripeEvent("customer.created")
        fun created(customer: Customer) = Unit
    }

    @Test fun annotationsAloneEnableWebhookWithoutApiKey() {
        runner.withUserConfiguration(Listener::class.java)
            .withPropertyValues("hndrs.stripe.signing-secret=whsec_test").run {
                assertEquals(1, it.getBeansOfType(StripeEventWebhook::class.java).size)
                assertTrue(it.getBeansOfType(StripeClient::class.java).isEmpty())
            }
    }
}
