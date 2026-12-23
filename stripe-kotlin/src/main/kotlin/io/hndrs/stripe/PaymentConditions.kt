package io.hndrs.stripe

import com.stripe.model.Charge
import com.stripe.model.Dispute
import com.stripe.model.PaymentIntent
import com.stripe.model.checkout.Session

/** Covers immediate and delayed payment methods. Fulfillment must be idempotent by session ID. */
fun checkoutPaid() =
    (StripeEventType.CHECKOUT__SESSION__COMPLETED or StripeEventType.CHECKOUT__SESSION__ASYNC_PAYMENT_SUCCEEDED) and
        condition<Session>("CheckoutPaid") { data.paymentStatus == "paid" }

fun checkoutCompletedWithoutPayment() = StripeEventType.CHECKOUT__SESSION__COMPLETED and
    condition<Session>("NoPaymentRequired") { data.paymentStatus == "no_payment_required" }

fun paymentReadyForCapture() = StripeEventType.PAYMENT_INTENT__AMOUNT_CAPTURABLE_UPDATED and
    condition<PaymentIntent>("ReadyForCapture") {
        data.status == "requires_capture" && (data.amountCapturable ?: 0L) > 0L
    }

fun cardDeclined() = StripeEventType.PAYMENT_INTENT__PAYMENT_FAILED and
    condition<PaymentIntent>("CardDeclined") { data.lastPaymentError?.code == "card_declined" }

/** Classifies the cumulative refund state of the charge. */
fun chargeFullyRefunded() = StripeEventType.CHARGE__REFUNDED and
    condition<Charge>("FullyRefunded") { data.refunded == true }

fun chargePartiallyRefunded() = StripeEventType.CHARGE__REFUNDED and
    condition<Charge>("PartiallyRefunded") { data.refunded == false && (data.amountRefunded ?: 0L) > 0L }

fun disputeWon() = StripeEventType.CHARGE__DISPUTE__CLOSED and
    condition<Dispute>("DisputeWon") { data.status == "won" }

fun disputeLost() = StripeEventType.CHARGE__DISPUTE__CLOSED and
    condition<Dispute>("DisputeLost") { data.status == "lost" }
