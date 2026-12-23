package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.model.Customer
import io.hndrs.autoconfiguration.StripeWebhookAutoConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beTheSameInstanceAs
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.context.annotation.Configuration

class ConfigurationTest : FunSpec({
    val runner = WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StripeWebhookAutoConfiguration::class.java))

    test("creates a client without enabling webhooks") {
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example").run { context ->
            assertSoftly {
                context.getBeansOfType(StripeClient::class.java).size shouldBe 1
                context.getBeansOfType(StripeEventWebhook::class.java).size shouldBe 0
            }
        }
    }

    test("preserves an existing Stripe client") {
        val client = StripeClient("sk_test_custom")
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example")
            .withBean(StripeClient::class.java, { client }).run {
                it.getBean(StripeClient::class.java) should beTheSameInstanceAs(client)
            }
    }

    test("enables annotated handlers without an API key") {
        runner.withUserConfiguration(Listener::class.java)
            .withPropertyValues("hndrs.stripe.signing-secret=whsec_test").run { context ->
                assertSoftly {
                    context.getBeansOfType(StripeEventWebhook::class.java).size shouldBe 1
                    context.getBeansOfType(StripeClient::class.java).size shouldBe 0
                }
            }
    }
}) {
    @Configuration(proxyBeanMethods = false)
    class Listener {
        @StripeEvent("customer.created")
        fun created(customer: Customer) = Unit
    }
}
