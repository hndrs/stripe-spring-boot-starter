package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

class WebhookHttpTest : FunSpec() {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class App {
        val calls = AtomicInteger()

        @StripeEvent(StripeEventType.CUSTOMER__CREATED)
        suspend fun suspended(customer: Customer, event: com.stripe.model.Event) {
            delay(10)
            check(customer.id == "cus_test" && event.type == "customer.created")
            calls.incrementAndGet()
        }

        @StripeEventName("customer.created")
        fun standard(customer: Customer) {
            check(customer.id == "cus_test")
            calls.incrementAndGet()
        }

        @StripeEvent(StripeEventType.CUSTOMER__CREATED)
        fun reactive(customer: Customer): reactor.core.publisher.Mono<Void> =
            reactor.core.publisher.Mono.fromRunnable {
                check(customer.id == "cus_test")
                calls.incrementAndGet()
            }

        @Bean
        fun handler() = stripeHandler<Customer>(StripeEventType.CUSTOMER__CREATED) { customer, _ ->
            delay(10)
            check(customer.id == "cus_test")
            calls.incrementAndGet()
        }
    }

    init {
        test("MVC verifies signatures, awaits handlers and reports failures") {
            exercise(WebApplicationType.SERVLET)
        }

        test("WebFlux verifies signatures, awaits handlers and reports failures") {
            exercise(WebApplicationType.REACTIVE)
        }
    }

    private fun exercise(type: WebApplicationType) {
        SpringApplicationBuilder(App::class.java).web(type)
            .properties("server.port=0", "hndrs.stripe.signing-secret=whsec_test", "hndrs.stripe.webhook-path=/hook")
            .run().use { context ->
                val url = URI("http://localhost:${context.environment.getProperty("local.server.port")}/hook")
                val client = HttpClient.newHttpClient()
                fun post(id: String, secret: String = "whsec_test"): Int {
                    val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"$id"}}}"""
                    val request = HttpRequest.newBuilder(url)
                        .header("Stripe-Signature", Webhook.Signature.generateSignatureHeader(body, secret))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                    return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                }
                assertSoftly {
                    post("cus_test", "wrong") shouldBe 400
                    post("cus_test") shouldBe 204
                    context.getBean(App::class.java).calls.get() shouldBe 4
                    post("cus_failure") shouldBe 500
                }
            }
    }
}
