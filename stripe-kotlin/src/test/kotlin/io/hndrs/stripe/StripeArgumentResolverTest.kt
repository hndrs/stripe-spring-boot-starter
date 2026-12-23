package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beTheSameInstanceAs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

class StripeArgumentResolverTest : FunSpec({
    val secret = "whsec_argument"
    val body = """{"object":"event","type":"customer.created","api_version":"${Stripe.API_VERSION}",
        "account":"acct_1","data":{"object":{"object":"customer","id":"cus_test"}}}"""
    val created = StripeEventType.CUSTOMER__CREATED
    suspend fun StripeWebhooks.send() = receive(body, Webhook.Signature.generateSignatureHeader(body, secret))

    test("conditions, nested resolvers and handlers share one lookup per delivery") {
        var calls = 0
        val merchants = stripeArgumentResolver<Merchant> {
            calls++
            Merchant(requireNotNull(accountId))
        }
        val owners = stripeArgumentResolver<Owner> { Owner(resolve<Merchant>()) }
        val observed = mutableListOf<Merchant>()
        val eligible = condition<Customer>("Eligible") {
            observed.add(resolve<Merchant>())
            true
        }
        val handlers = listOf(
            stripeHandler<Customer>(created and eligible) { observed.add(resolve<Owner>().merchant) },
            stripeHandler<Customer>(created) { observed.add(resolve<Merchant>()) },
        )
        val hooks = StripeWebhooks(secret, handlers, resolvers = listOf(merchants, owners))
        repeat(2) { hooks.send() }
        assertSoftly {
            calls shouldBe 2
            observed.size shouldBe 6
            observed.chunked(3).forEach { group ->
                group.forEach { it should beTheSameInstanceAs(group.first()) }
            }
        }
    }

    test("absent records are shared across conditions, optional lookups and required lookups") {
        var calls = 0
        val resolver = stripeArgumentResolver<Merchant> {
            calls++
            null
        }
        val known = condition<Customer>("Known") { resolveOrNull<Merchant>() != null }
        val filtered = stripeHandler<Customer>(created and known) { error("Unknown merchant") }
        val optional = stripeHandler<Customer>(created) { resolveOrNull<Merchant>() shouldBe null }
        val required = stripeHandler<Customer>(created) { resolve<Merchant>() }
        val hooks = StripeWebhooks(secret, listOf(filtered, optional, required), resolvers = listOf(resolver))
        val failure = shouldThrow<IllegalStateException> { hooks.send() }
        assertSoftly {
            failure.message.orEmpty().contains("No ${Merchant::class.qualifiedName} found") shouldBe true
            calls shouldBe 1
        }
    }

    test("a condition can skip a handler when a record is absent") {
        val known = condition<Customer>("Known") { resolveOrNull<Merchant>() != null }
        val handler = stripeHandler<Customer>(created and known) { error("Unknown merchant") }
        val resolver = stripeArgumentResolver<Merchant> { null }
        StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver)).send() shouldBe Delivery.IGNORED
    }

    test("optional lookups still require a resolver and propagate infrastructure failures") {
        val handler = stripeHandler<Customer>(created) { resolveOrNull<Merchant>() }
        val resolver = stripeArgumentResolver<Merchant> { error("database unavailable") }
        val failure = shouldThrow<IllegalStateException> {
            StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver)).send()
        }
        failure.message shouldBe "database unavailable"
        shouldThrow<IllegalStateException> { StripeWebhooks(secret, listOf(handler)).send() }
    }

    test("concurrent consumers await the same suspended lookup") {
        val calls = AtomicInteger()
        val resolver = stripeArgumentResolver<Merchant> {
            calls.incrementAndGet()
            delay(10)
            Merchant(requireNotNull(accountId))
        }
        val handler = stripeHandler<Customer>(created) {
            coroutineScope {
                val first = async { resolve<Merchant>() }
                val second = async { resolve<Merchant>() }
                first.await() should beTheSameInstanceAs(second.await())
            }
        }
        StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver)).send()
        calls.get() shouldBe 1
    }

    test("rejects duplicate registrations and reports missing types only when requested") {
        val resolver = stripeArgumentResolver<Merchant> { error("unused") }
        val handler = stripeHandler<Customer>(created) { resolve<Owner>() }
        shouldThrow<IllegalArgumentException> {
            StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver, resolver))
        }
        val hooks = StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver))
        val failure = shouldThrow<IllegalStateException> { hooks.send() }
        failure.message shouldBe "No Stripe argument resolver for ${Owner::class.qualifiedName}"
    }

    test("resolver failures propagate and a new delivery retries the lookup") {
        var attempts = 0
        val resolver = stripeArgumentResolver<Merchant> {
            if (++attempts == 1) error("lookup failed")
            Merchant(requireNotNull(accountId))
        }
        val handler = stripeHandler<Customer>(created) { resolve<Merchant>() }
        val hooks = StripeWebhooks(secret, listOf(handler), resolvers = listOf(resolver))
        shouldThrow<IllegalStateException> { hooks.send() }.message shouldBe "lookup failed"
        hooks.send() shouldBe Delivery.HANDLED
    }

    test("circular resolver dependencies fail before waiting on a pending lookup") {
        val merchants = stripeArgumentResolver<Merchant> { resolve<Owner>().merchant }
        val owners = stripeArgumentResolver<Owner> { Owner(resolve<Merchant>()) }
        val handler = stripeHandler<Customer>(created) { resolve<Merchant>() }
        val hooks = StripeWebhooks(secret, listOf(handler), resolvers = listOf(merchants, owners))
        val failure = shouldThrow<IllegalStateException> { withTimeout(2000) { hooks.send() } }
        failure.message shouldBe "Circular Stripe argument resolution for ${Merchant::class.qualifiedName}"
    }
}) {
    class Merchant(val account: AccountId)
    class Owner(val merchant: Merchant)
}
