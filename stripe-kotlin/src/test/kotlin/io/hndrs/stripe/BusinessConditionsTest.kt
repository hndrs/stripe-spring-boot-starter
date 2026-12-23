package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.StripeObject
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private class Scenarios(
    private val model: String,
    handlers: List<StripeHandler<*>>,
    private val matches: MutableList<String>,
) {
    private val hooks = StripeWebhooks("whsec_test", handlers)
    val events get() = hooks.eventTypes

    suspend fun deliver(type: String, fields: String, previous: String = ""): List<String> {
        val payload = """{
            "type":"$type","object":"event","api_version":"${Stripe.API_VERSION}",
            "data":{"object":{"object":"$model",$fields},"previous_attributes":{$previous}}
        }"""
        matches.clear()
        hooks.receive(payload, Webhook.Signature.generateSignatureHeader(payload, "whsec_test"))
        return matches.toList()
    }
}

private inline fun <reified T : StripeObject> scenarios(
    model: String,
    vararg rules: Pair<String, StripeCondition<T>>,
): Scenarios {
    val matches = mutableListOf<String>()
    val handlers = rules.map { (name, rule) -> stripeHandler<T>(rule) { _, _ -> matches.add(name) } }
    return Scenarios(model, handlers, matches)
}

class BusinessConditionsTest : FunSpec({
    val updated = "customer.subscription.updated"

    test("distinguishes starting a trial, activation after trial and other activations") {
        val routes = scenarios("subscription",
            "trial" to trialStarted(),
            "trialActive" to trialBecameActive(),
            "active" to subscriptionBecameActive(),
            "pastDue" to subscriptionBecamePastDue(),
            "unpaid" to subscriptionBecameUnpaid(),
        )
        suspend fun status(old: String, new: String) =
            routes.deliver(updated, """"status":"$new"""", """"status":"$old"""")
        assertSoftly {
            routes.events shouldBe setOf("customer.subscription.created", updated)
            routes.deliver("customer.subscription.created", """"status":"trialing"""") shouldBe listOf("trial")
            status("active", "trialing") shouldBe listOf("trial")
            status("trialing", "active") shouldBe listOf("trialActive", "active")
            status("past_due", "active") shouldBe listOf("active")
            status("active", "past_due") shouldBe listOf("pastDue")
            status("past_due", "unpaid") shouldBe listOf("unpaid")
            routes.deliver(updated, """"status":"active"""") shouldBe emptyList()
        }
    }

    test("composed rules retain event scope and distinguish opposite transitions in reports") {
        val rule = (cancellationScheduled() or cancellationRevoked()) and liveMode()
        val tree = rule.render()
        assertSoftly {
            rule.scope shouldBe EventScope.Restricted(setOf(updated))
            tree.contains("Transitioned(cancel_at_period_end, false → true)") shouldBe true
            tree.contains("Transitioned(cancel_at_period_end, true → false)") shouldBe true
            subscriptionBecamePastDue().render().contains("ChangedTo(status, past_due)") shouldBe true
        }
    }

    test("matches changes to period-end cancellation, collection and subscription payment method") {
        val routes = scenarios("subscription",
            "scheduled" to cancellationScheduled(),
            "revoked" to cancellationRevoked(),
            "paused" to paymentCollectionPaused(),
            "resumed" to paymentCollectionResumed(),
            "method" to subscriptionDefaultPaymentMethodChanged(),
        )
        val on = """"cancel_at_period_end":true"""
        val off = """"cancel_at_period_end":false"""
        val paused = """"pause_collection":{"behavior":"void"}"""
        val collecting = """"pause_collection":null"""
        assertSoftly {
            routes.deliver(updated, on, off) shouldBe listOf("scheduled")
            routes.deliver(updated, off, on) shouldBe listOf("revoked")
            routes.deliver(updated, on) shouldBe emptyList()
            routes.deliver(updated, paused, collecting) shouldBe listOf("paused")
            routes.deliver(updated, collecting, paused) shouldBe listOf("resumed")
            routes.deliver(updated, paused, """"pause_collection":{"behavior":"keep_as_draft"}""") shouldBe emptyList()
            routes.deliver(updated, """"default_payment_method":"pm_new"""", """"default_payment_method":null""") shouldBe listOf("method")
            routes.deliver("customer.subscription.deleted", off, on) shouldBe emptyList()
        }
    }

    test("checks nested customer invoice settings without matching unrelated changes") {
        val routes = scenarios("customer",
            "email" to customerEmailChanged(),
            "source" to customerDefaultSourceChanged(),
            "method" to customerDefaultPaymentMethodChanged(),
        )
        suspend fun customer(previous: String) = routes.deliver("customer.updated", """"id":"cus_test"""", previous)
        assertSoftly {
            customer(""""email":null,"default_source":"card_old"""") shouldBe listOf("email", "source")
            customer(""""invoice_settings":{"default_payment_method":null}""") shouldBe listOf("method")
            customer(""""invoice_settings":{"footer":"old"}""") shouldBe emptyList()
        }
    }

    test("classifies paid invoices and failed attempts using the billing reason") {
        val routes = scenarios("invoice",
            "initialPaid" to initialSubscriptionInvoicePaid(),
            "renewalPaid" to renewalInvoicePaid(),
            "updatePaid" to subscriptionUpdateInvoicePaid(),
            "initialFailed" to initialSubscriptionPaymentFailed(),
            "renewalFailed" to renewalPaymentFailed(),
            "updateFailed" to subscriptionUpdatePaymentFailed(),
        )
        for ((reason, label) in mapOf("subscription_create" to "initial", "subscription_cycle" to "renewal", "subscription_update" to "update")) {
            val fields = """"billing_reason":"$reason""""
            assertSoftly {
                routes.deliver("invoice.paid", fields) shouldBe listOf("${label}Paid")
                routes.deliver("invoice.payment_failed", fields) shouldBe listOf("${label}Failed")
            }
        }
        routes.deliver("invoice.paid", """"billing_reason":"manual"""") shouldBe emptyList()
    }

    test("checkout waits for payment confirmation and keeps no-payment sessions separate") {
        val routes = scenarios("checkout.session", "paid" to checkoutPaid(), "free" to checkoutCompletedWithoutPayment())
        val completed = "checkout.session.completed"
        val delayed = "checkout.session.async_payment_succeeded"
        assertSoftly {
            routes.events shouldBe setOf(completed, delayed)
            routes.deliver(completed, """"payment_status":"unpaid"""") shouldBe emptyList()
            routes.deliver(completed, """"payment_status":"paid"""") shouldBe listOf("paid")
            routes.deliver(delayed, """"payment_status":"paid"""") shouldBe listOf("paid")
            routes.deliver(completed, """"payment_status":"no_payment_required"""") shouldBe listOf("free")
        }
    }

    test("distinguishes a card decline and a positive capturable balance") {
        val routes = scenarios("payment_intent", "declined" to cardDeclined(), "capture" to paymentReadyForCapture())
        val failed = "payment_intent.payment_failed"
        val capture = "payment_intent.amount_capturable_updated"
        assertSoftly {
            routes.deliver(failed, """"last_payment_error":{"code":"card_declined"}""") shouldBe listOf("declined")
            routes.deliver(failed, """"last_payment_error":null""") shouldBe emptyList()
            routes.deliver(capture, """"status":"requires_capture","amount_capturable":100""") shouldBe listOf("capture")
            routes.deliver(capture, """"status":"requires_capture","amount_capturable":0""") shouldBe emptyList()
        }
    }

    test("classifies cumulative refunds and excludes closed dispute warnings") {
        val refunds = scenarios("charge", "full" to chargeFullyRefunded(), "partial" to chargePartiallyRefunded())
        val disputes = scenarios("dispute", "won" to disputeWon(), "lost" to disputeLost())
        val closed = "charge.dispute.closed"
        assertSoftly {
            refunds.deliver("charge.refunded", """"refunded":true,"amount_refunded":100""") shouldBe listOf("full")
            refunds.deliver("charge.refunded", """"refunded":false,"amount_refunded":50""") shouldBe listOf("partial")
            disputes.deliver(closed, """"status":"won"""") shouldBe listOf("won")
            disputes.deliver(closed, """"status":"lost"""") shouldBe listOf("lost")
            disputes.deliver(closed, """"status":"warning_closed"""") shouldBe emptyList()
        }
    }

    test("connect charge and payout changes are independent") {
        val routes = scenarios("account",
            "chargesOn" to chargesEnabled(), "chargesOff" to chargesDisabled(),
            "payoutsOn" to payoutsEnabled(), "payoutsOff" to payoutsDisabled(),
        )
        val on = """"charges_enabled":true,"payouts_enabled":true"""
        val off = """"charges_enabled":false,"payouts_enabled":false"""
        assertSoftly {
            routes.deliver("account.updated", on, off) shouldBe listOf("chargesOn", "payoutsOn")
            routes.deliver("account.updated", off, on) shouldBe listOf("chargesOff", "payoutsOff")
            routes.deliver("account.updated", on, """"charges_enabled":false""") shouldBe listOf("chargesOn")
        }
    }
})
