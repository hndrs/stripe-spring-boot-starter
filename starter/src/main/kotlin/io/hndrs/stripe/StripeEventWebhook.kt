package io.hndrs.stripe

import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@RestController
class StripeEventWebhook(private val webhooks: StripeWebhooks) {
    @PostMapping("\${hndrs.stripe.webhook-path:/stripe-events}")
    suspend fun receive(
        @RequestHeader("Stripe-Signature") signature: String,
        @RequestBody body: ByteArray,
    ): ResponseEntity<Void> =
        when (webhooks.receive(body.decodeToString(), signature)) {
            Delivery.REJECTED -> ResponseEntity.badRequest().build()
            Delivery.IGNORED, Delivery.HANDLED -> ResponseEntity.noContent().build()
        }
}
