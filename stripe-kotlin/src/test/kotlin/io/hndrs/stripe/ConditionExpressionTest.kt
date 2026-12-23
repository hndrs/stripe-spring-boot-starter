package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.model.Event
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ConditionExpressionTest : FunSpec({
    val created = StripeEventType.CUSTOMER__CREATED
    val updated = StripeEventType.CUSTOMER__UPDATED
    val changed = created or updated
    val active = condition<Customer>("Active") { data.id == "cus_test" }

    test("discovers distinct subscriptions without executing business conditions") {
        var calls = 0
        val lookup = condition<Customer>("Lookup") { calls++; true }
        val rules = ((changed or eventType(created)) and lookup) and !condition<Customer>("Internal") { false }
        val handled = mutableListOf<String>()
        val handler = stripeHandler<Customer>(rules) { _, event -> handled.add(event.type) }
        val hooks = StripeWebhooks("whsec_test", listOf(handler))
        calls shouldBe 0
        suspend fun deliver(type: String): Delivery {
            val body = """{"object":"event","type":"$type","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"cus_test"}}}"""
            return hooks.receive(body, Webhook.Signature.generateSignatureHeader(body, "whsec_test"))
        }
        assertSoftly {
            hooks.eventTypes shouldBe setOf("customer.created", "customer.updated")
            deliver("customer.deleted") shouldBe Delivery.IGNORED
            deliver("customer.created") shouldBe Delivery.HANDLED
            deliver("customer.updated") shouldBe Delivery.HANDLED
            handled shouldBe listOf("customer.created", "customer.updated")
            calls shouldBe 2
        }
    }

    test("intersects bounded scopes and keeps custom raw names") {
        val rules = (eventType("custom.event") or changed) and (eventType("custom.event") or eventType(updated))
        assertSoftly {
            rules.scope shouldBe EventScope.Restricted(setOf("custom.event", "customer.updated"))
            (active and changed).scope shouldBe changed.scope
            (updated and active).scope shouldBe EventScope.Restricted(setOf("customer.updated"))
        }
    }

    test("rejects unbounded and empty subscriptions before dispatch") {
        for (invalid in listOf(active, changed or active, !changed, eventType(created) and eventType(updated))) {
            shouldThrow<IllegalArgumentException> { stripeHandler<Customer>(invalid) { _, _ -> } }
        }
    }

    test("reports short circuits and repeated operands without reevaluating them") {
        val event = Event().apply { type = "customer.updated"; data = Event.Data() }
        val context = StripeEventContext(event, Customer().apply { id = "cus_test" })
        var lookups = 0
        val lookup = condition<Customer>("Lookup") { lookups++; true }
        val skipped = condition<Customer>("Never") { fail("unexpected evaluation") }
        val rule = (updated and (lookup or lookup)) and !(condition<Customer>("Internal") { false } and skipped)
        val report = rule.evaluate(context)
        assertSoftly {
            report.matched shouldBe true
            lookups shouldBe 1
            report.children.first().children.last().children.last().status shouldBe ConditionStatus.SKIPPED
            report.render() shouldBe """
                ✓ AND
                ├── ✓ AND
                │   ├── ✓ EventType(customer.updated)
                │   └── ✓ OR
                │       ├── ✓ Lookup
                │       └── ○ Lookup (skipped)
                └── ✓ NOT
                    └── ✗ AND
                        ├── ✗ Internal
                        └── ○ Never (skipped)
            """.trimIndent()
        }
    }
})
