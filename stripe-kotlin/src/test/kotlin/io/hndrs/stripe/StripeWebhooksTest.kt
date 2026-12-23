package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.model.Invoice
import com.stripe.net.Webhook
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class StripeWebhooksTest {
    private val secret = "whsec_example"
    private val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"cus_test"}}}"""
    private fun signature(payload: String) = Webhook.Signature.generateSignatureHeader(payload, secret)

    @Test fun dispatchesInOrderAndAwaitsCompletion() = runBlocking {
        val calls = mutableListOf<String>()
        val hooks = StripeWebhooks(secret, listOf(
            stripeHandler<Customer>("customer.created") { customer, _ -> delay(10); calls.add(customer.id) },
            stripeHandler<Customer>("customer.created") { _, event -> calls.add(event.type) },
            stripeHandler<Invoice>("invoice.paid") { _, _ -> error("wrong handler") },
        ))
        assertEquals(Delivery.HANDLED, hooks.receive(body, signature(body)))
        assertEquals(listOf("cus_test", "customer.created"), calls)
    }

    @Test fun verifiesBeforeIgnoring() = runBlocking {
        val hooks = StripeWebhooks(secret, emptyList())
        assertEquals(Delivery.REJECTED, hooks.receive(body, "t=invalid,v1=bad"))
        assertEquals(Delivery.REJECTED, hooks.receive(body, "t"))
        assertEquals(Delivery.REJECTED, hooks.receive(body, Webhook.Signature.generateSignatureHeader(body, secret, 1)))
        assertEquals(Delivery.IGNORED, hooks.receive(body, signature(body)))
        assertEquals(Delivery.REJECTED, hooks.receive("$body ", signature(body)))
        assertEquals(Delivery.REJECTED, hooks.receive("{", signature("{")))
    }

    @Test fun failsClosedOnMismatchedModelOrVersion() = runBlocking {
        val wrongType = stripeHandler<Invoice>("customer.created") { _, _ -> fail() }
        val hooks = StripeWebhooks(secret, listOf(wrongType))
        assertFailsWith<IllegalStateException> { hooks.receive(body, signature(body)) }
        val old = body.replace(Stripe.API_VERSION, "2018-01-01")
        val current = StripeWebhooks(secret, listOf(stripeHandler<Customer>("customer.created") { _, _ -> fail() }))
        assertFailsWith<IllegalStateException> { current.receive(old, signature(old)) }
        Unit
    }

    @Test fun awaitUsesTheSuppliedClientAndPropagatesFailures() = runBlocking {
        val client = com.stripe.StripeClient("sk_test_example")
        assertSame(client, client.await { this })
        val failure = IllegalStateException("request failed")
        val caught = assertFailsWith<IllegalStateException> { client.await<Unit> { throw failure } }
        assertEquals(failure.message, caught.message)
    }

    @Test fun propagatesHandlerFailure() = runBlocking {
        val failure = IllegalArgumentException("failed")
        val hooks = StripeWebhooks(secret, listOf(stripeHandler<Customer>("customer.created") { _, _ -> throw failure }))
        assertSame(failure, assertFails { hooks.receive(body, signature(body)) })
    }
}
