package io.hndrs.stripe.ktor

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import com.sun.net.httpserver.HttpServer
import io.hndrs.stripe.AccountId
import io.hndrs.stripe.StripeEventType
import io.hndrs.stripe.await
import io.hndrs.stripe.connectedAccount
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

private const val SECRET = "whsec_example"
private const val PATH = "/stripe-events"
private val payload = """{
    "object":"event", "type":"customer.created", "api_version":"${Stripe.API_VERSION}",
    "account":"acct_1", "livemode":false,
    "data":{"object":{"object":"customer", "id":"cus_test", "name":"Renée"}}
}"""

private suspend fun HttpClient.send(path: String = PATH, body: String = payload, secret: String = SECRET) =
    post(path) {
        header("Stripe-Signature", Webhook.Signature.generateSignatureHeader(body, secret))
        setBody(body.toByteArray())
    }.status

class StripeIntegrationTest : FunSpec({
    test("installation alone never exposes a route or registers subscriptions") {
        testApplication {
            application {
                install(StripeIntegration) {
                    signingSecret = SECRET
                    registrationMode = WebhookRegistrationMode.ADDITIVE
                    webhooks { on<Customer>("customer.created") { error("Unreachable") } }
                }
            }
            client.send() shouldBe HttpStatusCode.NotFound
        }
    }

    test("explicit nested routing uses the configured path, raw UTF-8 bytes and domain resolvers") {
        testApplication {
            environment {
                config = MapApplicationConfig(
                    "hndrs.stripe.signing-secret" to SECRET,
                    "hndrs.stripe.webhook-path" to "/events",
                )
            }
            val names = ConcurrentLinkedQueue<String>()
            application {
                install(StripeIntegration) {
                    webhooks {
                        resolver<String> { accountId?.value }
                        on<Customer>(StripeEventType.CUSTOMER__CREATED, connectedAccount()) {
                            names.add("${resolve<String>()}:${data.name}")
                        }
                    }
                }
                routing { route("/integrations") { stripeWebhook() } }
            }
            val path = "/integrations/events"
            assertSoftly {
                client.send("/events") shouldBe HttpStatusCode.NotFound
                client.post(path).status shouldBe HttpStatusCode.BadRequest
                client.send(path, secret = "wrong") shouldBe HttpStatusCode.BadRequest
                client.send(path, body = "{") shouldBe HttpStatusCode.BadRequest
                client.send(path, body = payload.replace("created", "updated")) shouldBe HttpStatusCode.NoContent
                client.send(path) shouldBe HttpStatusCode.NoContent
                names.toList() shouldBe listOf("acct_1:Renée")
            }
        }
    }

    test("Kotlin overrides file settings and a handler-free endpoint still verifies requests") {
        testApplication {
            environment {
                config = MapApplicationConfig(
                    "hndrs.stripe.signing-secret" to "wrong",
                    "hndrs.stripe.webhook-path" to "/old",
                )
            }
            application {
                install(StripeIntegration) {
                    signingSecret = SECRET
                    webhookPath = "/new"
                    registrationMode = WebhookRegistrationMode.ADDITIVE
                }
                routing { stripeWebhook() }
            }
            assertSoftly {
                client.send("/old") shouldBe HttpStatusCode.NotFound
                client.send("/new") shouldBe HttpStatusCode.NoContent
                client.send("/new", secret = "wrong") shouldBe HttpStatusCode.BadRequest
            }
        }
    }

    test("outbound-only configuration needs no signing secret") {
        testApplication {
            environment { config = MapApplicationConfig("hndrs.stripe.api-key" to "sk_test_example") }
            application {
                install(StripeIntegration)
                stripeAccounts.platformClient
            }
            client.send() shouldBe HttpStatusCode.NotFound
        }
    }

    test("the configured client serves outbound calls and signed events, with one additive update per installation") {
        StripeApi().use { api ->
            testApplication {
                environment {
                    config = MapApplicationConfig(
                        "hndrs.stripe.api-key" to "sk_test_example",
                        "hndrs.stripe.signing-secret" to SECRET,
                        "hndrs.stripe.webhook.endpoint-id" to "we_1",
                        "hndrs.stripe.webhook.registration.mode" to "ADDITIVE",
                    )
                }
                application {
                    install(StripeIntegration) {
                        client {
                            configure { setApiBase(api.url) }
                            accountResolver<Int> { AccountId("acct_$it") }
                        }
                        webhooks {
                            on<Customer>("customer.created") {
                                stripe.await { v1().customers().retrieve(data.id) }
                            }
                        }
                    }
                    routing {
                        stripeWebhook()
                        route("/other") { stripeWebhook() }
                    }
                }
                startApplication()
                application.stripeAccounts.withAccount(2) { v1().customers().retrieve("cus_outbound") }
                assertSoftly {
                    client.send() shouldBe HttpStatusCode.NoContent
                    api.calls.toList() shouldBe listOf(
                        "GET /v1/webhook_endpoints/we_1 platform",
                        "POST /v1/webhook_endpoints/we_1 platform",
                        "GET /v1/customers/cus_outbound acct_2",
                        "GET /v1/customers/cus_test acct_1",
                    )
                }
            }
        }
    }

    test("handler failures reach Ktor error handling instead of acknowledging the delivery") {
        testApplication {
            environment { config = MapApplicationConfig("ktor.test.throwOnException" to "false") }
            application {
                install(StripeIntegration) {
                    signingSecret = SECRET
                    webhooks { on<Customer>("customer.created") { error("lookup failed") } }
                }
                routing { stripeWebhook() }
            }
            client.send() shouldBe HttpStatusCode.InternalServerError
        }
    }

    test("configuration blocks require their own credentials") {
        val missingKey = shouldThrow<IllegalArgumentException> {
            testApplication {
                application { install(StripeIntegration) { client {} } }
                startApplication()
            }
        }
        val missingSecret = shouldThrow<IllegalArgumentException> {
            testApplication {
                application { install(StripeIntegration) { webhooks {} } }
                startApplication()
            }
        }
        assertSoftly {
            missingKey.message shouldBe "Set hndrs.stripe.api-key to configure the Stripe client"
            missingSecret.message shouldBe "Set hndrs.stripe.signing-secret to configure webhooks"
        }
    }

    test("additive updates require an existing endpoint ID and platform credentials") {
        suspend fun mount(endpoint: String?) {
            testApplication {
                application {
                    install(StripeIntegration) {
                        signingSecret = SECRET
                        endpointId = endpoint
                        registrationMode = WebhookRegistrationMode.ADDITIVE
                        webhooks { on<Customer>("customer.created") {} }
                    }
                    routing { stripeWebhook() }
                }
                startApplication()
            }
        }
        for (endpoint in listOf(null, " ")) {
            shouldThrow<IllegalArgumentException> { mount(endpoint) }.message shouldBe
                "Set hndrs.stripe.webhook.endpoint-id for ADDITIVE registration"
        }
        shouldThrow<IllegalStateException> { mount("we_1") }.message shouldBe
            "Set hndrs.stripe.api-key for ADDITIVE registration"
    }

    test("an explicit route requires plugin installation and a signing secret") {
        shouldThrow<IllegalStateException> {
            testApplication {
                application { routing { stripeWebhook() } }
                startApplication()
            }
        }
        shouldThrow<IllegalStateException> {
            testApplication {
                application {
                    install(StripeIntegration)
                    routing { stripeWebhook() }
                }
                startApplication()
            }
        }
    }
})

private class StripeApi : AutoCloseable {
    val calls = ConcurrentLinkedQueue<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val scope = exchange.requestHeaders.getFirst("Stripe-Account") ?: "platform"
            calls.add("${exchange.requestMethod} ${exchange.requestURI.path} $scope")
            exchange.requestBody.use { it.readBytes() }
            val response = if (exchange.requestURI.path.startsWith("/v1/customers/")) {
                """{"object":"customer","id":"cus_test"}"""
            } else {
                """{"object":"webhook_endpoint","id":"we_1","enabled_events":["other.event"]}"""
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
    override fun close() = server.stop(0)
}
