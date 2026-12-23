package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import kotlinx.coroutines.delay
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class WebhookHttpTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class App {
        val calls = AtomicInteger()

        @StripeEvent("customer.created")
        suspend fun suspended(customer: Customer, event: com.stripe.model.Event) {
            delay(10)
            check(customer.id == "cus_test" && event.type == "customer.created")
            calls.incrementAndGet()
        }

        @StripeEvent("customer.created")
        fun standard(customer: Customer) {
            check(customer.id == "cus_test")
            calls.incrementAndGet()
        }

        @StripeEvent("customer.created")
        fun reactive(customer: Customer): reactor.core.publisher.Mono<Void> =
            reactor.core.publisher.Mono.fromRunnable {
                check(customer.id == "cus_test")
                calls.incrementAndGet()
            }

        @Bean
        fun handler() = stripeHandler<Customer>("customer.created") { customer, _ ->
            delay(10)
            check(customer.id == "cus_test")
            calls.incrementAndGet()
        }
    }

    @Test fun mvc() = exercise(WebApplicationType.SERVLET)
    @Test fun webflux() = exercise(WebApplicationType.REACTIVE)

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
                assertEquals(400, post("cus_test", "wrong"))
                assertEquals(204, post("cus_test"))
                assertEquals(4, context.getBean(App::class.java).calls.get())
                assertEquals(500, post("cus_failure"))
            }
    }
}
