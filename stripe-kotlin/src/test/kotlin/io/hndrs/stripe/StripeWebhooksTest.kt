package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.model.Invoice
import com.stripe.model.Subscription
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

    test("composes suspending predicates over previous and current attributes in order") {
        val payload = """{"object":"event","type":"customer.subscription.updated","api_version":"${Stripe.API_VERSION}",
            "data":{"previous_attributes":{"status":"trialing","description":null},
            "object":{"object":"subscription","status":"active","id":"sub_test"}}}"""
        val calls = mutableListOf<String>()
        val converted = StripeCondition<Subscription> {
            calls.add("transition")
            it.previous["status"] == "trialing" && it.previous.containsKey("description") &&
                it.data.status == "active" && it.event.type == "customer.subscription.updated"
        }
        val lookup = StripeCondition<Subscription> {
            delay(1)
            calls.add("lookup")
            it.data.id == "sub_test"
        }
        val unexpected = StripeCondition<Subscription> { fail("Should short-circuit") }
        val condition = (converted or unexpected) and !(!lookup and unexpected)
        val handler = stripeHandler<Subscription>(
            StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED, condition
        ) { _, _ -> calls.add("handler") }
        val result = StripeWebhooks(secret, listOf(handler)).receive(payload, signature(payload))
        assertSoftly {
            result shouldBe Delivery.HANDLED
            calls shouldBe listOf("transition", "lookup", "handler")
        }
    }

    test("a false condition skips only its handler and preserves the event subscription") {
        val changed = StripeCondition<Customer> { it.previous.isNotEmpty() }
        val skipped = stripeHandler<Customer>("customer.created", changed) { _, _ -> fail("Should skip") }
        val filtered = StripeWebhooks(secret, listOf(skipped))
        var count = 0
        val accepted = stripeHandler<Customer>("customer.created", !changed) { _, _ -> count++ }
        val mixed = StripeWebhooks(secret, listOf(skipped, accepted, accepted, skipped))
        assertSoftly {
            filtered.eventTypes shouldBe setOf("customer.created")
            filtered.receive(body, signature(body)) shouldBe Delivery.IGNORED
            mixed.receive(body, signature(body)) shouldBe Delivery.HANDLED
            count shouldBe 2
        }
    }

    test("conditions run only on verified events and propagate lookup failures") {
        val lookup = StripeCondition<Customer> { throw IllegalStateException("lookup failed") }
        val handler = stripeHandler<Customer>("customer.created", lookup) { _, _ -> fail("Should skip") }
        val hooks = StripeWebhooks(secret, listOf(handler))
        hooks.receive(body, "invalid") shouldBe Delivery.REJECTED
        shouldThrow<IllegalStateException> { hooks.receive(body, signature(body)) }.message shouldBe "lookup failed"
    }

    test("delivers a signed snapshot to an explicitly typed handler") {
        val payload = body.replace("customer.created", "customer.subscription.updated")
            .replace("\"customer\"", "\"subscription\"").replace("cus_test", "sub_test")
        var received: Subscription? = null
        val handler = stripeHandler<Subscription>(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED) { subscription, _ -> received = subscription }
        val hooks = StripeWebhooks(secret, listOf(handler))
        val result = hooks.receive(payload, signature(payload))
        assertSoftly {
            result shouldBe Delivery.HANDLED
            received?.id shouldBe "sub_test"
            handler.eventType shouldBe "customer.subscription.updated"
        }
    }

    test("rejects the endpoint wildcard instead of silently ignoring events") {
        shouldThrow<IllegalArgumentException> {
            stripeHandler<Customer>(StripeEventType.ALL) { _, _ -> }
        }
    }

    test("awaits matching handlers in registration order") {
        val calls = mutableListOf<String>()
        val hooks = StripeWebhooks(secret, listOf(
            stripeHandler<Customer>(StripeEventType.CUSTOMER__CREATED) { customer, _ -> delay(10); calls.add(customer.id) },
            stripeHandler<Customer>("customer.created") { _, event -> calls.add(event.type) },
            stripeHandler<Invoice>(StripeEventType.INVOICE__PAID) { _, _ -> fail("Unexpected invoice handler") },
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
