package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.model.Customer
import com.stripe.model.Invoice
import io.hndrs.autoconfiguration.StripeWebhookAutoConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beTheSameInstanceAs
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.context.annotation.Configuration

class ConfigurationTest : FunSpec({
    val runner = WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StripeWebhookAutoConfiguration::class.java))

    test("backs off when the application omits Stripe Java") {
        runner.withClassLoader(FilteredClassLoader("com.stripe"))
            .withPropertyValues("hndrs.stripe.api-key=sk_test_example", "hndrs.stripe.signing-secret=whsec_test")
            .run { context ->
                assertSoftly {
                    context.containsBean("stripeClient") shouldBe false
                    context.containsBean("stripeAccounts") shouldBe false
                    context.containsBean("stripeEventWebhook") shouldBe false
                }
            }
    }

    test("webhooks work without the optional StripeClient class") {
        runner.withClassLoader(FilteredClassLoader(StripeClient::class.java))
            .withUserConfiguration(Listener::class.java)
            .withPropertyValues("hndrs.stripe.api-key=sk_test_example", "hndrs.stripe.signing-secret=whsec_test")
            .run { context ->
                assertSoftly {
                    context.containsBean("stripeClient") shouldBe false
                    context.containsBean("stripeAccounts") shouldBe false
                    context.containsBean("stripeEventWebhook") shouldBe true
                }
            }
    }

    test("additive mode needs no API client when there are no handlers") {
        runner.withPropertyValues(
            "hndrs.stripe.signing-secret=whsec_test",
            "hndrs.stripe.webhook.registration.mode=ADDITIVE",
        ).run { context ->
            context.containsBean("stripeEventWebhook") shouldBe true
        }
    }

    test("additive mode requires an explicit endpoint ID when handlers are present") {
        runner.withUserConfiguration(Listener::class.java).withPropertyValues(
            "hndrs.stripe.signing-secret=whsec_test",
            "hndrs.stripe.webhook.registration.mode=ADDITIVE",
        ).run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }.last()
            failure.message shouldBe "Set hndrs.stripe.webhook.endpoint-id for ADDITIVE registration"
        }
    }

    test("creates a client without enabling webhooks") {
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example").run { context ->
            assertSoftly {
                context.getBean(StripeAccounts::class.java).platformClient should
                    beTheSameInstanceAs(context.getBean(StripeClient::class.java))
                context.getBeansOfType(StripeEventWebhook::class.java).size shouldBe 0
            }
        }
    }

    test("uses a custom account configuration for the platform client") {
        val accounts = StripeAccounts("sk_test_custom")
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example")
            .withBean(StripeAccounts::class.java, { accounts }).run {
                it.getBean(StripeClient::class.java) should beTheSameInstanceAs(accounts.platformClient)
            }
    }

    test("preserves an existing Stripe client") {
        val client = StripeClient("sk_test_custom")
        runner.withPropertyValues("hndrs.stripe.api-key=sk_test_example")
            .withBean(StripeClient::class.java, { client }).run {
                assertSoftly {
                    it.getBean(StripeClient::class.java) should beTheSameInstanceAs(client)
                    it.containsBean("stripeAccounts") shouldBe false
                }
            }
    }

    test("an unregistered domain argument fails at startup") {
        runner.withUserConfiguration(MissingResolverListener::class.java)
            .withPropertyValues("hndrs.stripe.signing-secret=whsec_test").run { context ->
                val failure = generateSequence(context.startupFailure) { it.cause }.last()
                failure.message.orEmpty().contains("No Stripe argument resolver for") shouldBe true
            }
    }

    test("a missing condition bean fails startup instead of running the handler unconditionally") {
        runner.withUserConfiguration(MissingConditionListener::class.java)
            .withPropertyValues("hndrs.stripe.signing-secret=whsec_test").run { context ->
                val failure = generateSequence(context.startupFailure) { it.cause }.last()
                (failure is NoSuchBeanDefinitionException) shouldBe true
            }
    }

    test("rejects a condition for an incompatible model at startup") {
        runner.withUserConfiguration(InvalidListener::class.java)
            .withPropertyValues("hndrs.stripe.signing-secret=whsec_test").run { context ->
                val failure = generateSequence(context.startupFailure) { it.cause }.last()
                failure.message.orEmpty().contains("cannot evaluate com.stripe.model.Customer") shouldBe true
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
    class MissingResolverListener {
        @StripeEvent(StripeEventType.CUSTOMER__CREATED)
        fun created(customer: Customer, merchant: Merchant) = Unit
    }

    class Merchant

    @Configuration(proxyBeanMethods = false)
    class MissingConditionListener {
        @StripeEventName("invoice.paid", condition = InvoiceCondition::class)
        fun paid(invoice: Invoice) = Unit
    }

    @Configuration(proxyBeanMethods = false)
    class InvalidListener {
        @StripeEvent(StripeEventType.CUSTOMER__CREATED, condition = InvoiceCondition::class)
        fun created(customer: Customer) = Unit
    }

    class InvoiceCondition : StripeCondition<Invoice> {
        override suspend fun matches(context: StripeEventContext<Invoice>) = true
    }

    @Configuration(proxyBeanMethods = false)
    class Listener {
        @StripeEvent(StripeEventType.CUSTOMER__CREATED)
        fun created(customer: Customer) = Unit
    }
}
