package io.hndrs.stripe

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.net.InetSocketAddress

internal class AccountApi : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/customers/") { exchange ->
            val account = exchange.requestHeaders.getFirst("Stripe-Account") ?: "platform"
            val body = """{"object":"customer","id":"cus_test","description":"$account"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
    val baseUrl = "http://127.0.0.1:${server.address.port}"
    val stripe = StripeAccounts("sk_test_fake") {
        setApiBase(baseUrl)
    }

    override fun close() = server.stop(0)
}

class StripeAccountsTest : FunSpec({
    test("nested platform calls leave the connected client's account intact") {
        AccountApi().use { api ->
            api.stripe.withAccount(AccountId("acct_a")) {
                val before = v1().customers().retrieve("cus_test")
                val platform = api.stripe.withPlatform { v1().customers().retrieve("cus_test") }
                val after = v1().customers().retrieve("cus_test")
                assertSoftly {
                    before.description shouldBe "acct_a"
                    platform.description shouldBe "platform"
                    after.description shouldBe "acct_a"
                }
            }
        }
    }

    test("overlapping account blocks keep separate request headers across suspension") {
        AccountApi().use { api ->
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val second = CompletableDeferred<Unit>()
                val first = async {
                    api.stripe.withAccount(AccountId("acct_a")) {
                        entered.complete(Unit)
                        second.await()
                        v1().customers().retrieve("cus_test").description
                    }
                }
                entered.await()
                val other = api.stripe.withAccount(AccountId("acct_b")) {
                    second.complete(Unit)
                    v1().customers().retrieve("cus_test").description
                }
                assertSoftly {
                    first.await() shouldBe "acct_a"
                    other shouldBe "acct_b"
                }
            }
        }
    }

    test("resolves once per block and returns its result") {
        AccountApi().use { api ->
            val lookups = mutableListOf<Int>()
            val resolver = ConnectedAccountResolver<Int> {
                lookups.add(it)
                AccountId("acct_$it")
            }
            val result = api.stripe.withAccount(42, resolver) {
                List(2) { v1().customers().retrieve("cus_test").description }
            }
            assertSoftly {
                lookups shouldBe listOf(42)
                result shouldBe listOf("acct_42", "acct_42")
            }
        }
    }

    test("standalone calls without a configured resolver explain how to supply one") {
        val stripe = StripeAccounts("sk_test_fake")
        val failure = shouldThrow<IllegalStateException> {
            stripe.withAccount("merchant") { error("Unexpected execution") }
        }
        failure.message shouldBe "No resolver configured for java.lang.String. Use withAccount(source, resolver) { ... }."
    }

    test("resolution errors prevent execution and never fall back to the platform") {
        val stripe = StripeAccounts("sk_test_fake")
        val resolver = ConnectedAccountResolver<Int> { error("Missing account") }
        val failure = shouldThrow<IllegalStateException> {
            stripe.withAccount(42, resolver) { error("Unexpected execution") }
        }
        failure.message shouldBe "Missing account"
    }

    test("rejects empty credentials and malformed account IDs") {
        shouldThrow<IllegalArgumentException> { StripeAccounts(" ") }
        for (invalid in listOf("", "acct_", "cus_123", "acct_a b")) {
            shouldThrow<IllegalArgumentException> { AccountId(invalid) }
        }
    }
})
