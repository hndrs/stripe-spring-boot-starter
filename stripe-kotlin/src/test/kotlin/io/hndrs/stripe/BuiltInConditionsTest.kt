package io.hndrs.stripe

import com.stripe.Stripe
import com.stripe.model.Subscription
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private val Subscription.cancel_at_period_end: Boolean? get() = cancelAtPeriodEnd

class BuiltInConditionsTest : FunSpec({
    fun snapshot(mode: Boolean? = true): StripeEventContext<Subscription> {
        val payload = """
            {
              "object":"event","type":"customer.subscription.updated",
              "api_version":"${Stripe.API_VERSION}","livemode":$mode,
              "data":{
                "previous_attributes":{"status":"trialing","cancel_at_period_end":false,
                  "description":null,"trial_end":123,"cancel_at":456},
                "object":{"object":"subscription","id":"sub_test","status":"active",
                  "cancel_at_period_end":true,"description":"new","trial_end":null,
                  "metadata":{"tier":"enterprise"}}
              }
            }
        """.trimIndent()
        val signature = Webhook.Signature.generateSignatureHeader(payload, "whsec_test")
        val event = Webhook.constructEvent(payload, signature, "whsec_test")
        return StripeEventContext(event, event.dataObjectDeserializer.getObject().get() as Subscription)
    }

    test("combines a typed transition with event routing and mode") {
        val rule = StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED and
            transitioned(Subscription::getStatus, from = "trialing", to = "active") and liveMode()
        val ctx = snapshot()
        assertSoftly {
            rule.matches(ctx) shouldBe true
            rule.render().contains("Transitioned(status, trialing → active)") shouldBe true
            rule.matches(snapshot(false)) shouldBe false
            transitioned("status", "trialing", "active").matches(ctx) shouldBe true
            transitioned("status", "active", "trialing").matches(ctx) shouldBe false
            changedFrom(Subscription::getStatus, "active").matches(ctx) shouldBe false
            changedTo(Subscription::getStatus, "active").matches(ctx) shouldBe true
        }
    }

    test("maps Kotlin names to Stripe field names and compares booleans and numbers") {
        val ctx = snapshot()
        assertSoftly {
            transitioned(Subscription::cancel_at_period_end, false, true).matches(ctx) shouldBe true
            changed(Subscription::getCancelAtPeriodEnd).matches(ctx) shouldBe true
            transitioned(Subscription::getCancelAtPeriodEnd, false, true).matches(ctx) shouldBe true
            changedTo("cancel_at_period_end", true).matches(ctx) shouldBe true
            changedTo("cancel_at_period_end", "true").matches(ctx) shouldBe false
            changedFrom(Subscription::getTrialEnd, 123L).matches(ctx) shouldBe true
        }
    }

    test("distinguishes explicit nulls from missing keys") {
        val ctx = snapshot()
        assertSoftly {
            changed("description").matches(ctx) shouldBe true
            changedFrom("description", null).matches(ctx) shouldBe true
            transitioned(Subscription::getDescription, null, "new").matches(ctx) shouldBe true
            transitioned("trial_end", 123, null).matches(ctx) shouldBe true
            changedTo("cancel_at", null).matches(ctx) shouldBe false
            changedTo(Subscription::getCancelAt, null).matches(ctx) shouldBe false
            changedTo(Subscription::getTrialEnd, null).matches(ctx) shouldBe true
            changedFrom("id", null).matches(ctx) shouldBe false
            changedTo(Subscription::getId, "sub_test").matches(ctx) shouldBe false
        }
    }

    test("matches metadata and distinguishes absent mode from test mode") {
        val ctx = snapshot(false)
        assertSoftly {
            hasMetadata("tier").matches(ctx) shouldBe true
            hasMetadata("tier", "enterprise").matches(ctx) shouldBe true
            hasMetadata("tier", "free").matches(ctx) shouldBe false
            hasMetadata("tier", "enterprise").render().contains("enterprise") shouldBe false
            hasMetadata("missing").matches(ctx) shouldBe false
            testMode().matches(ctx) shouldBe true
            liveMode().matches(snapshot(null)) shouldBe false
            testMode().matches(snapshot(null)) shouldBe false
        }
    }
})
