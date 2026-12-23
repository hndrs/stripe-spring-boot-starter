package io.hndrs.stripe

import com.stripe.model.Subscription

private val subscriptionUpdated = StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED

/** The period-end cancellation flag was turned on. */
fun cancellationScheduled() = subscriptionUpdated and
    transitioned(Subscription::getCancelAtPeriodEnd, from = false, to = true)

/** The period-end cancellation flag was turned off. */
fun cancellationRevoked() = subscriptionUpdated and
    transitioned(Subscription::getCancelAtPeriodEnd, from = true, to = false)

/** Includes subscriptions created in trial and updates entering a trial. */
fun trialStarted() =
    (StripeEventType.CUSTOMER__SUBSCRIPTION__CREATED and condition<Subscription>("Trialing") { data.status == "trialing" }) or
        (subscriptionUpdated and changedTo(Subscription::getStatus, "trialing"))

/** A status transition alone does not establish that a payment succeeded. */
fun trialBecameActive() = subscriptionUpdated and
    transitioned(Subscription::getStatus, from = "trialing", to = "active")

fun subscriptionBecameActive() = subscriptionUpdated and changedTo(Subscription::getStatus, "active")

fun subscriptionBecamePastDue() = subscriptionUpdated and changedTo(Subscription::getStatus, "past_due")

fun subscriptionBecameUnpaid() = subscriptionUpdated and changedTo(Subscription::getStatus, "unpaid")

fun subscriptionDefaultPaymentMethodChanged() = subscriptionUpdated and changed(Subscription::getDefaultPaymentMethod)

/** Pausing collection is separate from changing the subscription status to paused. */
fun paymentCollectionPaused() = subscriptionUpdated and
    changedFrom(Subscription::getPauseCollection, null) and
    condition<Subscription>("CollectionPauseConfigured") { data.pauseCollection != null }

fun paymentCollectionResumed() = subscriptionUpdated and
    changedTo(Subscription::getPauseCollection, null)
