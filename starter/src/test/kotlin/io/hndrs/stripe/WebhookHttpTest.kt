package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.StripeClient
import com.stripe.model.Customer
import com.stripe.model.Event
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
    data class Merchant(val account: AccountId?)

    class Customers {
        suspend fun exists(id: String): Boolean {
            delay(1)
            return id == "cus_test"
        }
    }

    class KnownCustomer(customers: Customers) : StripeCondition<Customer> by
        (eventType(StripeEventType.CUSTOMER__UPDATED) and
            condition<Customer>("HasId") { data.id.isNotBlank() } and
            condition<Customer>("CustomerExists") { customers.exists(data.id) })

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class App(private val platform: StripeClient) {
        val calls = AtomicInteger()
        val accountCalls = AtomicInteger()
        val merchantLookups = AtomicInteger()

        @Bean
        fun merchantResolver() = stripeArgumentResolver<Merchant> {
            merchantLookups.incrementAndGet()
            when (accountId?.value) {
                "acct_missing" -> null
                "acct_offline" -> error("database unavailable")
                else -> Merchant(accountId)
            }
        }

        @StripeEvent(StripeEventType.CUSTOMER__DELETED)
        fun auditDeletion(customer: Customer, merchant: Merchant) {
            check(customer.id == "cus_test")
            check(merchant.account == null || merchant.account == AccountId("acct_1"))
        }

        @StripeEvent(StripeEventType.CUSTOMER__DELETED)
        suspend fun deleted(customer: Customer, stripe: StripeClient, merchant: Merchant, event: Event) {
            check(merchant.account?.value == event.account)
            check(customer.id == "cus_test")
            check((stripe === platform) == (event.account == null))
            accountCalls.incrementAndGet()
        }

        val optionalCalls = AtomicInteger()

        @StripeEvent(StripeEventType.CUSTOMER__UPDATED)
        suspend fun optional(customer: Customer, event: Event, merchant: Merchant?) {
            check((merchant == null) == (event.account == "acct_missing"))
            optionalCalls.incrementAndGet()
        }

        @StripeEventName("customer.updated")
        fun optionalSync(customer: Customer, merchant: Merchant?, event: Event) {
            check((merchant == null) == (event.account == "acct_missing"))
            optionalCalls.incrementAndGet()
        }

        val updates = AtomicInteger()
        val emailChanges = AtomicInteger()

        @Bean
        fun emailHandler() = stripeHandler<Customer>(customerEmailChanged()) { _, _ ->
            emailChanges.incrementAndGet()
        }

        @Bean
        fun customers() = Customers()

        @Bean
        fun knownCustomer(customers: Customers) = KnownCustomer(customers)

        @StripeEvent(condition = KnownCustomer::class)
        fun update(customer: Customer) {
            updates.incrementAndGet()
        }

        @StripeEventName("customer.updated", condition = KnownCustomer::class)
        suspend fun audit(customer: Customer) {
            updates.incrementAndGet()
        }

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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class WithoutHandlers

    init {
        for (type in listOf(WebApplicationType.SERVLET, WebApplicationType.REACTIVE)) {
            test("$type registers the default endpoint without handlers and still verifies signatures") {
                SpringApplicationBuilder(WithoutHandlers::class.java).web(type)
                    .properties("server.port=0", "hndrs.stripe.signing-secret=whsec_test")
                    .run().use { context ->
                        val endpoint = Endpoint(context.environment.getRequiredProperty("local.server.port"), "/stripe-events")
                        assertSoftly {
                            endpoint.post("cus_test", "wrong") shouldBe 400
                            endpoint.post("cus_test") shouldBe 204
                        }
                    }
            }
        }

        test("MVC verifies signatures, awaits handlers and reports failures") {
            exercise(WebApplicationType.SERVLET)
        }

        test("WebFlux verifies signatures, awaits handlers and reports failures") {
            exercise(WebApplicationType.REACTIVE)
        }
    }

    private fun exercise(type: WebApplicationType) {
        SpringApplicationBuilder(App::class.java).web(type)
            .properties(
                "server.port=0", "hndrs.stripe.signing-secret=whsec_test", "hndrs.stripe.webhook-path=/hook",
                "hndrs.stripe.api-key=sk_test_example",
            )
            .run().use { context ->
                val endpoint = Endpoint(context.environment.getRequiredProperty("local.server.port"), "/hook")
                assertSoftly {
                    endpoint.post("cus_test", "wrong") shouldBe 400
                    endpoint.post("cus_test") shouldBe 204
                    context.getBean(App::class.java).calls.get() shouldBe 4
                    endpoint.post("cus_failure") shouldBe 500
                    endpoint.post("cus_test", eventType = "customer.deleted") shouldBe 204
                    endpoint.post("cus_test", eventType = "customer.deleted", account = "acct_1") shouldBe 204
                    context.getBean(App::class.java).accountCalls.get() shouldBe 2
                    context.getBean(App::class.java).merchantLookups.get() shouldBe 2
                    endpoint.post("cus_test", eventType = "customer.deleted", account = "acct_missing") shouldBe 500
                    endpoint.post("cus_unknown", eventType = "customer.updated", account = "acct_missing") shouldBe 204
                    context.getBean(App::class.java).optionalCalls.get() shouldBe 2
                    endpoint.post("cus_unknown", eventType = "customer.updated", account = "acct_offline") shouldBe 500
                    context.getBean(App::class.java).optionalCalls.get() shouldBe 2
                    endpoint.post("cus_unknown", eventType = "customer.updated") shouldBe 204
                    context.getBean(App::class.java).updates.get() shouldBe 0
                    endpoint.post("cus_test", eventType = "customer.updated") shouldBe 204
                    context.getBean(App::class.java).updates.get() shouldBe 2
                    context.getBean(App::class.java).emailChanges.get() shouldBe 0
                    endpoint.post("cus_test", eventType = "customer.updated", previous = """{"email":null}""") shouldBe 204
                    context.getBean(App::class.java).emailChanges.get() shouldBe 1
                }
            }
    }

    private class Endpoint(port: String, path: String) {
        private val url = URI("http://localhost:$port$path")
        private val client = HttpClient.newHttpClient()

        fun post(
            id: String,
            secret: String = "whsec_test",
            eventType: String = "customer.created",
            previous: String = "{}",
            account: String? = null,
        ): Int {
            val origin = account?.let { """"account":"$it",""" }.orEmpty()
            val body = """{"object":"event","livemode":false,${origin}"type":"$eventType","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"$id","email":"new@example.com"},"previous_attributes":$previous}}"""
            val request = HttpRequest.newBuilder(url)
                .header("Stripe-Signature", Webhook.Signature.generateSignatureHeader(body, secret))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }
    }
}
