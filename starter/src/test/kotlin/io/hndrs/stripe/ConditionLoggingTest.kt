package io.hndrs.stripe

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.stripe.Stripe
import com.stripe.model.Customer
import com.stripe.net.Webhook
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.slf4j.LoggerFactory

class ConditionLoggingTest : FunSpec({
    test("DEBUG logs registration and one evaluation per delivery without logging customer data or exceptions") {
        val logger = LoggerFactory.getLogger("io.hndrs.stripe.conditions") as Logger
        val previous = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            logger.level = Level.DEBUG
            var calls = 0
            val lookup = condition<Customer>("Lookup") {
                if (++calls == 2) error("private error")
                false
            }
            val rule = eventType("customer.created") and lookup and condition<Customer>("Later") { true }
            val handler = stripeHandler<Customer>(rule, name = "Billing.welcome") { _, _ -> error("unexpected") }
            val secret = "whsec_private"
            val hooks = StripeWebhooks(secret, listOf(handler))
            val body = """{"object":"event","type":"customer.created","id":"evt_123","api_version":"${Stripe.API_VERSION}","data":{"object":{"object":"customer","id":"cus_private"}}}"""
            val signature = Webhook.Signature.generateSignatureHeader(body, secret)
            hooks.receive(body, signature) shouldBe Delivery.IGNORED
            shouldThrow<IllegalStateException> { hooks.receive(body, signature) }
            val messages = appender.list.map { it.formattedMessage }
            assertSoftly {
                calls shouldBe 2
                messages.size shouldBe 3
                messages[0].contains("Registered Stripe handler Billing.welcome\nAND") shouldBe true
                messages[1].contains("evt_123") shouldBe true
                messages[1].contains("✗ Lookup") shouldBe true
                messages[1].contains("○ Later (skipped)") shouldBe true
                messages[1].contains("Result: SKIPPED") shouldBe true
                messages[2].contains("! Lookup") shouldBe true
                messages[2].contains("Result: ERROR") shouldBe true
                messages.none { "private" in it || signature in it } shouldBe true
            }
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
            appender.stop()
        }
    }
})
