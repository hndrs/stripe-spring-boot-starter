package io.hndrs.stripe

import com.stripe.model.Customer
import com.stripe.model.Invoice

fun customerEmailChanged() = StripeEventType.CUSTOMER__UPDATED and changed(Customer::getEmail)

fun customerDefaultSourceChanged() = StripeEventType.CUSTOMER__UPDATED and changed(Customer::getDefaultSource)

fun customerDefaultPaymentMethodChanged() = StripeEventType.CUSTOMER__UPDATED and
    condition<Customer>("Changed(invoice_settings.default_payment_method)") {
        (previous["invoice_settings"] as? Map<*, *>)?.containsKey("default_payment_method") == true
    }

private fun invoiceReason(reason: String) = condition<Invoice>("BillingReason($reason)") {
    data.billingReason == reason
}

/** Invoice status can become paid outside Stripe as well as through a payment attempt. */
fun initialSubscriptionInvoicePaid() = StripeEventType.INVOICE__PAID and invoiceReason("subscription_create")

fun renewalInvoicePaid() = StripeEventType.INVOICE__PAID and invoiceReason("subscription_cycle")

fun subscriptionUpdateInvoicePaid() = StripeEventType.INVOICE__PAID and invoiceReason("subscription_update")

fun initialSubscriptionPaymentFailed() = StripeEventType.INVOICE__PAYMENT_FAILED and invoiceReason("subscription_create")

fun renewalPaymentFailed() = StripeEventType.INVOICE__PAYMENT_FAILED and invoiceReason("subscription_cycle")

fun subscriptionUpdatePaymentFailed() = StripeEventType.INVOICE__PAYMENT_FAILED and invoiceReason("subscription_update")
