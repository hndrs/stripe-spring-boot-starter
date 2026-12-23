package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.exception.InvalidRequestException
import com.stripe.model.Customer
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue

private class StripeApi(var events: String? = null) : AutoCloseable {
    val requests = ConcurrentLinkedQueue<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = URLDecoder.decode(exchange.requestBody.reader().readText(), Charsets.UTF_8)
            requests.add("${exchange.requestMethod} ${exchange.requestURI.path} $body".trim())
            val response = if (events == null) {
                """{"error":{"type":"invalid_request_error","message":"No such endpoint"}}"""
            } else {
                """{"object":"webhook_endpoint","id":"we_1","enabled_events":[$events]}"""
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (events == null) 404 else 200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        start()
    }
    val client = StripeClient.builder().setApiKey("sk_test_fake")
        .setApiBase("http://127.0.0.1:${server.address.port}").build()

    override fun close() = server.stop(0)
}

class WebhookRegistrationTest : FunSpec({
    val webhooks = StripeWebhooks("whsec_test", listOf(
        stripeHandler<Customer>(StripeEventType.CUSTOMER__CREATED) { _, _ -> },
        stripeHandler<Customer>("customer.created") { _, _ -> },
        stripeHandler<Customer>("customer.updated") { _, _ -> },
    ))

    test("adds distinct handler events while preserving unfamiliar subscriptions") {
        StripeApi("\"other.event\",\"customer.created\"").use { api ->
            api.client.addWebhookEvents("we_1", webhooks)
            val post = api.requests.last()
            assertSoftly {
                api.requests.size shouldBe 2
                api.requests.first() shouldBe "GET /v1/webhook_endpoints/we_1"
                post.substringBefore(" enabled_events") shouldBe "POST /v1/webhook_endpoints/we_1"
                post.substringAfter(" ").substringAfter(" ").split("&").map { it.substringAfter("=") } shouldBe
                    listOf("customer.created", "customer.updated", "other.event")
            }
        }
    }

    test("unchanged and wildcard subscriptions need no update") {
        for (events in listOf("\"customer.created\",\"customer.updated\"", "\"*\"")) {
            StripeApi(events).use { api ->
                api.client.addWebhookEvents("we_1", webhooks)
                api.requests.toList() shouldBe listOf("GET /v1/webhook_endpoints/we_1")
            }
        }
    }

    test("empty handler lists never contact Stripe") {
        StripeApi().use { api ->
            api.client.addWebhookEvents("we_1", StripeWebhooks("whsec_test", emptyList()))
            api.requests.size shouldBe 0
        }
    }

    test("a missing endpoint fails without provisioning a replacement") {
        StripeApi().use { api ->
            shouldThrow<InvalidRequestException> { api.client.addWebhookEvents("we_1", webhooks) }
            api.requests.toList() shouldBe listOf("GET /v1/webhook_endpoints/we_1")
        }
    }
})
