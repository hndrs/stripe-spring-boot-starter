package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class StripeBuildersTest : FunSpec({
    val secret = "whsec_example"
    val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}",
        "livemode":false,"account":"acct_1","data":{"object":{"object":"customer","id":"cus_test"}}}"""
    suspend fun StripeWebhooks.send() = receive(body, Webhook.Signature.generateSignatureHeader(body, secret))

    test("outbound calls use the configured SDK and select resolvers by identifier type") {
        AccountApi().use { api ->
            val byNumber = ConnectedAccountResolver<Int> { AccountId("acct_number_$it") }
            val accounts = stripeAccounts("sk_test_example") {
                client { setApiBase(api.baseUrl) }
                resolver<MerchantId> { AccountId("acct_merchant_${it.value}") }
                resolver(byNumber)
            }
            assertSoftly {
                accounts.withAccount(MerchantId(42)) { v1().customers().retrieve("cus_test").description } shouldBe
                    "acct_merchant_42"
                accounts.withAccount(42) { v1().customers().retrieve("cus_test").description } shouldBe "acct_number_42"
                accounts.withPlatform { v1().customers().retrieve("cus_test").description } shouldBe "platform"
            }
            shouldThrow<IllegalStateException> { accounts.withAccount("42") { error("Unexpected call") } }
                .message shouldBe "No connected account resolver for kotlin.String"
        }
    }

    test("webhook-only configuration composes existing and inline handlers and resolvers") {
        val calls = mutableListOf<String>()
        val merchant = stripeArgumentResolver<MerchantId> { MerchantId(42) }
        val created = stripeHandler<Customer>(StripeEventType.CUSTOMER__CREATED) { customer, _ ->
            calls.add(customer.id)
        }
        val hooks = stripeWebhooks(secret) {
            register(merchant)
            resolver<String> { "merchant_${resolve<MerchantId>().value}" }
            register(created)
            on<Customer>(StripeEventType.CUSTOMER__CREATED and connectedAccount()) {
                calls.add(resolve<String>())
            }
            on<Customer>("customer.created", platformAccount()) { error("Wrong origin") }
            on<Customer>(StripeEventType.CUSTOMER__UPDATED) { error("Wrong event") }
        }
        assertSoftly {
            hooks.eventTypes shouldBe setOf("customer.created", "customer.updated")
            hooks.send() shouldBe Delivery.HANDLED
            calls shouldBe listOf("cus_test", "merchant_42")
        }
    }

    test("an injected accounts instance supplies the webhook client for the verified origin") {
        AccountApi().use { api ->
            val accounts = stripeAccounts("sk_test_example") {
                client { setApiBase(api.baseUrl) }
            }
            val hooks = stripeWebhooks(secret) {
                accounts(accounts)
                on<Customer>(StripeEventType.CUSTOMER__CREATED) {
                    stripe.await { v1().customers().retrieve(data.id).description } shouldBe "acct_1"
                }
            }
            hooks.send() shouldBe Delivery.HANDLED
        }
    }

    test("the default client works without SDK customization or account mappings") {
        val accounts = stripeAccounts("sk_test_example") {}
        accounts.withPlatform { this } shouldBe accounts.platformClient
    }

    test("rejects a second client configuration instead of replacing the first") {
        val failure = shouldThrow<IllegalArgumentException> {
            stripeAccounts("sk_test_example") {
                client { setMaxNetworkRetries(2) }
                client { setMaxNetworkRetries(3) }
            }
        }
        failure.message shouldBe "Configure the Stripe client only once"
    }

    test("a webhook cannot silently switch account configurations") {
        val first = stripeAccounts("sk_test_first") {}
        val second = stripeAccounts("sk_test_second") {}
        val failure = shouldThrow<IllegalArgumentException> {
            stripeWebhooks(secret) {
                accounts(first)
                accounts(second)
            }
        }
        failure.message shouldBe "Configure Stripe accounts only once"
    }

    test("rejects identifier types whose generic arguments are erased at runtime") {
        val failure = shouldThrow<IllegalArgumentException> {
            stripeAccounts("sk_test_example") {
                resolver<List<MerchantId>> { AccountId("acct_1") }
            }
        }
        failure.message shouldBe "Use a concrete identifier type instead of kotlin.collections.List"
    }

    test("duplicate mappings fail during configuration") {
        shouldThrow<IllegalArgumentException> {
            stripeAccounts("sk_test_example") {
                resolver<MerchantId> { AccountId("acct_1") }
                resolver<MerchantId> { AccountId("acct_2") }
            }
        }
        shouldThrow<IllegalArgumentException> {
            stripeWebhooks(secret) {
                resolver<MerchantId> { MerchantId(1) }
                resolver<MerchantId> { MerchantId(2) }
            }
        }
    }
}) {
    @JvmInline
    value class MerchantId(val value: Int)
}
