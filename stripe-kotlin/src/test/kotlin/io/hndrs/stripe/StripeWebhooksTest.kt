package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.model.Invoice
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beTheSameInstanceAs
import kotlinx.coroutines.delay

class StripeWebhooksTest : FunSpec({
    val secret = "whsec_example"
    val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"cus_test"}}}"""
    fun signature(payload: String) = Webhook.Signature.generateSignatureHeader(payload, secret)

    test("awaits matching handlers in registration order") {
        val calls = mutableListOf<String>()
        val hooks = StripeWebhooks(secret, listOf(
            stripeHandler<Customer>("customer.created") { customer, _ -> delay(10); calls.add(customer.id) },
            stripeHandler<Customer>("customer.created") { _, event -> calls.add(event.type) },
            stripeHandler<Invoice>("invoice.paid") { _, _ -> fail("Unexpected invoice handler") },
        ))
        assertSoftly {
            hooks.receive(body, signature(body)) shouldBe Delivery.HANDLED
            calls shouldBe listOf("cus_test", "customer.created")
        }
    }

    test("verifies signatures before ignoring unmatched events") {
        val hooks = StripeWebhooks(secret, emptyList())
        assertSoftly {
            hooks.receive(body, "t=invalid,v1=bad") shouldBe Delivery.REJECTED
            hooks.receive(body, "t") shouldBe Delivery.REJECTED
            hooks.receive(body, Webhook.Signature.generateSignatureHeader(body, secret, 1)) shouldBe Delivery.REJECTED
            hooks.receive(body, signature(body)) shouldBe Delivery.IGNORED
            hooks.receive("$body ", signature(body)) shouldBe Delivery.REJECTED
            hooks.receive("{", signature("{")) shouldBe Delivery.REJECTED
        }
    }

    test("rejects incompatible models and API versions") {
        val wrongType = stripeHandler<Invoice>("customer.created") { _, _ -> fail("Unexpected handler invocation") }
        val hooks = StripeWebhooks(secret, listOf(wrongType))
        shouldThrow<IllegalStateException> { hooks.receive(body, signature(body)) }
        val old = body.replace(Stripe.API_VERSION, "2018-01-01")
        val customer = stripeHandler<Customer>("customer.created") { _, _ -> fail("Unexpected handler invocation") }
        val current = StripeWebhooks(secret, listOf(customer))
        shouldThrow<IllegalStateException> { current.receive(old, signature(old)) }
    }

    test("await uses the supplied client and propagates failures") {
        val client = com.stripe.StripeClient("sk_test_example")
        client.await { this } should beTheSameInstanceAs(client)
        val failure = IllegalStateException("request failed")
        val caught = shouldThrow<IllegalStateException> { client.await<Unit> { throw failure } }
        caught.message shouldBe failure.message
    }

    test("propagates handler failures") {
        val failure = IllegalArgumentException("failed")
        val hooks = StripeWebhooks(secret, listOf(stripeHandler<Customer>("customer.created") { _, _ -> throw failure }))
        val caught = shouldThrow<IllegalArgumentException> { hooks.receive(body, signature(body)) }
        caught should beTheSameInstanceAs(failure)
    }
})
