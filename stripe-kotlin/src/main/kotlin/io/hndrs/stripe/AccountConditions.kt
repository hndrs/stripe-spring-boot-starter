package io.hndrs.stripe

import com.stripe.model.Account

fun chargesEnabled() = StripeEventType.ACCOUNT__UPDATED and
    transitioned(Account::getChargesEnabled, from = false, to = true)

fun chargesDisabled() = StripeEventType.ACCOUNT__UPDATED and
    transitioned(Account::getChargesEnabled, from = true, to = false)

fun payoutsEnabled() = StripeEventType.ACCOUNT__UPDATED and
    transitioned(Account::getPayoutsEnabled, from = false, to = true)

fun payoutsDisabled() = StripeEventType.ACCOUNT__UPDATED and
    transitioned(Account::getPayoutsEnabled, from = true, to = false)
