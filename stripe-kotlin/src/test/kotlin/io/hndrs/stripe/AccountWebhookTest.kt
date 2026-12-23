package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.StripeClient
import com.stripe.model.Customer
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beTheSameInstanceAs

class AccountWebhookTest : FunSpec({
    val secret = "whsec_example"
    val created = StripeEventType.CUSTOMER__CREATED

    suspend fun StripeWebhooks.send(fields: String): Delivery {
        val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}",
            $fields,"data":{"object":{"object":"customer","id":"cus_test"}}}"""
        return receive(body, Webhook.Signature.generateSignatureHeader(body, secret))
    }

    test("account filters compose without API credentials and retain the event subscription") {
        val calls = mutableListOf<String>()
        val hooks = StripeWebhooks(secret, listOf(
            stripeHandler<Customer>(created and platformAccount()) { calls.add("platform") },
            stripeHandler<Customer>(created and connectedAccount()) { calls.add("connected") },
            stripeHandler<Customer>(created and connectedAccount(AccountId("acct_a"))) { calls.add("a") },
        ))
        assertSoftly {
            hooks.eventTypes shouldBe setOf("customer.created")
            hooks.send(""""livemode":false""") shouldBe Delivery.HANDLED
            hooks.send(""""account":"acct_a"""") shouldBe Delivery.HANDLED
            hooks.send(""""account":"acct_b"""") shouldBe Delivery.HANDLED
            hooks.send(""""context":"org"""") shouldBe Delivery.IGNORED
            calls shouldBe listOf("platform", "connected", "a", "connected")
        }
    }

    test("client follows verified origin and is shared by predicates and handlers only within a delivery") {
        AccountApi().use { api ->
            val clients = mutableListOf<StripeClient>()
            val origins = mutableListOf<String>()
            val inspect = condition<Customer>("Inspect") {
                clients.add(stripe)
                true
            }
            val hooks = StripeWebhooks(secret, listOf(
                stripeHandler<Customer>(created and inspect) {
                    clients.add(stripe)
                    origins.add(stripe.await { v1().customers().retrieve(data.id).description })
                },
                stripeHandler<Customer>(created) { clients.add(stripe) },
            ), api.stripe)
            hooks.send(""""livemode":false,"account":"acct_a"""")
            hooks.send(""""livemode":false""")
            hooks.send(""""livemode":false,"account":"acct_b"""")
            assertSoftly {
                origins shouldBe listOf("acct_a", "platform", "acct_b")
                clients.size shouldBe 9
                clients.chunked(3).forEach { group ->
                    group.forEach { it should beTheSameInstanceAs(group.first()) }
                }
                clients[3] should beTheSameInstanceAs(api.stripe.platformClient)
            }
        }
    }

    test("client access rejects missing configuration, unsupported contexts and mode mismatches") {
        val handler = stripeHandler<Customer>(created) { stripe }
        val hooks = StripeWebhooks(secret, listOf(handler), StripeAccounts("sk_test_example"))
        for (fields in listOf(""""livemode":true""", """"livemode":false,"context":"org"""", """"account":"acct_a"""")) {
            shouldThrow<IllegalStateException> { hooks.send(fields) }
        }
        shouldThrow<IllegalStateException> {
            StripeWebhooks(secret, listOf(handler)).send(""""livemode":false""")
        }
    }
})
