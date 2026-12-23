# Stripe for Kotlin

Receive Stripe snapshot webhooks in a Kotlin/JVM application. Use the same
suspending handlers standalone, in Spring MVC or in WebFlux.

This branch targets Java 17+ and is under development. The examples use the
unreleased 2.0 API. The old `StripeEventReceiver` base class has been replaced
by typed handlers and Spring annotations.

## Standalone Kotlin

Declare the official Stripe Java SDK in your application. Both libraries leave
the SDK version to you. The examples use the version used to build this project.

```kotlin
dependencies {
    implementation("io.hndrs:stripe-kotlin:2.0.0-SNAPSHOT")
    implementation("com.stripe:stripe-java:35.0.0")
}
```

```kotlin
import com.stripe.model.Subscription
import io.hndrs.stripe.*

val updated = stripeHandler<Subscription>(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED) { subscription, event ->
    // Call a suspending service here. Previous values are in event.data.previousAttributes.
    println("Subscription ${subscription.id} changed in ${event.id}")
}

val webhooks = StripeWebhooks(
    signingSecret = requireNotNull(System.getenv("STRIPE_WEBHOOK_SECRET")),
    handlers = listOf(updated),
)

suspend fun receive(rawBody: String, signature: String): Int =
    when (webhooks.receive(rawBody, signature)) {
        Delivery.REJECTED -> 400
        Delivery.IGNORED, Delivery.HANDLED -> 204
    }
```

Pass the original UTF-8 request body and the `Stripe-Signature` header.
Reject a missing header. Do not parse and reserialize the JSON before verification.

## Choosing an event

Kotlin's `StripeEventType` is an alias for Stripe Java's
`WebhookEndpointCreateParams.EnabledEvent`. Your installed SDK determines
which events are available. Java callers can use the SDK enum directly.
Choose a concrete event and specify its payload model in the handler.
The endpoint wildcard `ALL` is unsupported.

For a name missing from your SDK, use `stripeHandler<T>("event.name")` or
`@StripeEventName("event.name")`. When upgrading from the earlier string
annotation, replace `@StripeEvent("customer.subscription.updated")` with
`@StripeEvent(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED)` or use
`@StripeEventName` to keep the string.

## Business conditions

A `StripeCondition<T>` can inspect the verified event, the current Stripe model
and the previous attributes. `previous` is empty when Stripe omits the field.
Use `containsKey` to distinguish a missing attribute from a previous null value.

```kotlin
import io.hndrs.stripe.*

val internal = hasMetadata("internal", "true")

class WelcomeCustomer(customers: CustomerRepository) : StripeCondition<Subscription> by (
    trialBecameActive() and !internal and
        condition<Subscription>("CustomerExists") { customers.existsByStripeId(data.customer) }
)

val welcome = stripeHandler<Subscription>(
    condition = WelcomeCustomer(customers),
    name = "Billing.welcome",
) { subscription, _ ->
    onboarding.welcome(subscription.customer)
}
```

Compose predicates in Kotlin with `and`, `or` and `!`. Both binary operators
short-circuit from left to right. Use parentheses when mixing them. In this
example the repository lookup can suspend and runs only for external customers
whose subscription moved from trialing to active.

### Common Stripe events

These predicates include their event types. They work directly in Kotlin, in
Spring handler beans and in composed conditions for annotated methods.

```kotlin
val notify = cancellationScheduled() and hasMetadata("tier", "enterprise") and liveMode()

val handler = stripeHandler<Subscription>(notify) { subscription, _ ->
    notifyAccountTeam(subscription.id)
}
```

| Subscription condition | Matches |
| --- | --- |
| `trialStarted()` | A subscription created in trial or updated to `trialing` |
| `trialBecameActive()` | A `trialing` → `active` update. Check payment events separately for proof of payment. |
| `subscriptionBecameActive()`, `subscriptionBecamePastDue()`, `subscriptionBecameUnpaid()` | A status update entering the corresponding state |
| `cancellationScheduled()`, `cancellationRevoked()` | The `cancel_at_period_end` flag switches on or off. A custom `cancel_at` change alone does not match. |
| `paymentCollectionPaused()`, `paymentCollectionResumed()` | `pause_collection` changes between null and a configured pause. Changing pause behavior alone does not match. |
| `subscriptionDefaultPaymentMethodChanged()` | The subscription's own default payment method changes |

| Customer and billing condition | Matches |
| --- | --- |
| `customerEmailChanged()` | Customer update includes a previous email, even if null |
| `customerDefaultPaymentMethodChanged()` | Change to `invoice_settings.default_payment_method` |
| `customerDefaultSourceChanged()` | Change to the legacy `default_source` |
| `initialSubscriptionInvoicePaid()`, `initialSubscriptionPaymentFailed()` | Invoice paid or payment attempt failed for `subscription_create` |
| `renewalInvoicePaid()`, `renewalPaymentFailed()` | Same two events for `subscription_cycle` |
| `subscriptionUpdateInvoicePaid()`, `subscriptionUpdatePaymentFailed()` | Same two events for `subscription_update` |

A paid invoice can be marked paid outside Stripe. A failed payment attempt
can still be retried.

| Checkout, payments and Connect condition | Matches |
| --- | --- |
| `checkoutPaid()` | Completed or asynchronously successful Checkout session with `payment_status=paid`. Deduplicate fulfillment by session ID. |
| `checkoutCompletedWithoutPayment()` | Completed Checkout session with `no_payment_required` |
| `paymentReadyForCapture()` | Capturable amount update with `requires_capture` and a positive amount |
| `cardDeclined()` | Failed PaymentIntent with error code `card_declined` |
| `chargeFullyRefunded()`, `chargePartiallyRefunded()` | Cumulative refund state on `charge.refunded` |
| `disputeWon()`, `disputeLost()` | Closed dispute with the corresponding outcome. Closed warnings match neither. |
| `chargesEnabled()`, `chargesDisabled()` | A connected account's `charges_enabled` flag changes |
| `payoutsEnabled()`, `payoutsDisabled()` | A connected account's `payouts_enabled` flag changes |

For events that need no extra checks, use the [Stripe event type](https://docs.stripe.com/api/events/types)
directly. Keep application-specific rules such as what constitutes a plan upgrade
in your own predicates.

### Built-in conditions

Use a Stripe Java getter reference, a Kotlin property reference or a top-level
Stripe field name. Java getter references work with the default Kotlin compiler
settings. For example, `Subscription::getCancelAtPeriodEnd` maps to
`cancel_at_period_end`.

```kotlin
val trialEnded = changedFrom(Subscription::getStatus, "trialing")
val activated = changedTo("status", "active")
val cancellationChanged = changed(Subscription::getCancelAtPeriodEnd)
val converted = transitioned("status", from = "trialing", to = "active")
val enterprise = hasMetadata("tier", "enterprise")
val productionConversion = converted and enterprise and liveMode()
```

All change predicates require the field in `previous_attributes`. String-based
current values are compared as JSON scalars. A missing field differs from
an explicit null. Use a custom condition for nested objects. `hasMetadata(key)`
checks key presence on models with metadata. `liveMode()` and `testMode()`
check the event's `livemode` flag. Neither matches a missing flag.

### Event routing

An event type is a condition. The single-event shorthand
`stripeHandler<T>(type, condition)` combines `eventType(type) and condition`.
Use `eventType("custom.event")` for raw names. To route multiple events to
one handler, combine events carrying the same model.

```kotlin
val changed = StripeEventType.CUSTOMER__SUBSCRIPTION__CREATED or
    StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED

val handler = stripeHandler<Subscription>(changed and !internal) { subscription, _ ->
    sync(subscription)
}
```

The router and additive registration derive distinct event names without
running predicates. AND intersects possible names and OR takes their union.
Custom predicates and negations alone are unbounded. Registration rejects
unbounded scopes such as `changed or internal` and empty intersections.
Use `handler.eventTypes` for all names. The singular `eventType` is null
when more than one name is possible.

A false result skips only that handler. If every handler skips, the result is
`Delivery.IGNORED`. Exceptions propagate like handler failures.

### Debugging conditions

Enable the SLF4J logger `io.hndrs.stripe.conditions` at DEBUG. In Spring Boot:

```properties
logging.level.io.hndrs.stripe.conditions=DEBUG
```

Registration prints the expression. Each routed delivery logs the event ID,
handler name, decisions and elapsed evaluation time. For example, a failed
transition check skips the subsequent lookup.

```text
Stripe event evt_123 | Handler: Billing.welcome
✗ AND
├── ✗ AND
│   ├── ✗ AND
│   │   ├── ✓ EventType(customer.subscription.updated)
│   │   └── ✗ Transitioned(status, trialing → active)
│   └── ○ NOT (skipped)
│       └── ○ HasMetadata(internal) (skipped)
└── ○ CustomerExists (skipped)
Result: SKIPPED (0ms)
```

An exclamation mark identifies an exception. Use static labels without
sensitive data. Status transitions display the configured status names.
Reports omit payloads, predicate inputs and exception messages.
No report is allocated during normal dispatch with DEBUG disabled.

Use `rule.expression.render()` to inspect a tree without executing it.
For tests, `val report = rule.evaluate(context)` runs the expression once.
Inspect `report.matched`, `report.status`, `report.children` or `report.render()`.
Evaluating a rule explicitly is a separate invocation from dispatch.

## Spring Boot 4

Alongside your MVC or WebFlux starter, declare both dependencies.

```kotlin
dependencies {
    implementation("io.hndrs:stripe-spring-boot-starter:2.0.0-SNAPSHOT")
    implementation("com.stripe:stripe-java:35.0.0")
}
```

Without Stripe Java, Spring skips Stripe auto-configuration. Client configuration
also requires an SDK with `StripeClient`.
Expose the handler above as a Spring bean, or annotate a method on a Spring bean.

```kotlin
import com.stripe.model.Event
import com.stripe.model.Subscription
import io.hndrs.stripe.StripeEvent
import io.hndrs.stripe.StripeEventType
import org.springframework.stereotype.Component

@Component
class Billing {
    @StripeEvent(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED)
    suspend fun updated(subscription: Subscription, event: Event) {
        println("Subscription ${subscription.id} changed in ${event.id}")
    }
}
```

Both `@StripeEvent` and `@StripeEventName` accept one optional condition class.
Register the composed condition as a Spring bean, for example with
`@Bean fun welcomeCustomer(customers: CustomerRepository) = WelcomeCustomer(customers)`.
Spring resolves the bean and checks its model type at startup. Omit the event
on `@StripeEvent` when the condition already restricts the possible event names.

```kotlin
@StripeEvent(condition = WelcomeCustomer::class)
suspend fun onConversion(subscription: Subscription) {
    onboarding.welcome(subscription.customer)
}
```

The first parameter is the Stripe model. The second, optional parameter is
`com.stripe.model.Event`. Methods can return Unit, Java void or Reactor Mono.
Suspending methods must return Unit. The starter waits for completion.

```properties
hndrs.stripe.signing-secret=${STRIPE_WEBHOOK_SECRET}
hndrs.stripe.webhook-path=/stripe-events
```

With Stripe Java on the classpath, setting the signing secret registers
`POST /stripe-events` in MVC or WebFlux. Override the path with
`hndrs.stripe.webhook-path`. No outbound API key or handler is required.

The endpoint verifies signatures even when no handlers are registered.
It returns 400 for invalid signatures and 204 for verified, unhandled events.
Stripe considers those events delivered, so register your handlers before
directing live traffic to the endpoint.

This registers a route in your application. Configure its public URL separately
in Stripe or forward events with the Stripe CLI.
See the [local setup guide](GETTING_STARTED_GUIDE.md) and [sample](sample).

## Adding subscriptions to an existing endpoint

Provision the endpoint in Stripe and supply its signing secret to the application.
Remote updates are disabled by default. To add subscriptions at Spring startup,
configure the existing endpoint ID and a Stripe client with read and update access.

```properties
hndrs.stripe.signing-secret=${STRIPE_WEBHOOK_SECRET}
hndrs.stripe.api-key=${STRIPE_API_KEY}
hndrs.stripe.webhook.endpoint-id=${STRIPE_WEBHOOK_ENDPOINT_ID}
hndrs.stripe.webhook.registration.mode=ADDITIVE
```

Standalone Kotlin applications can call the same operation from a coroutine.

```kotlin
client.addWebhookEvents(endpointId, webhooks)
```

The operation reads the subscriptions for that ID and adds missing names from
`webhooks.eventTypes`. Empty handler lists make no API calls. Unchanged lists
and wildcard subscriptions need no update. A missing endpoint or API failure
propagates to the caller and fails Spring startup when enabled.

Stripe replaces the subscription list on update. Use a single writer per
endpoint to avoid overwriting concurrent changes.

## Outbound calls

Use a StripeClient directly, or configure `hndrs.stripe.api-key` to have Spring
provide one. The `io.hndrs.stripe.await` extension runs blocking SDK calls on
`Dispatchers.IO`. It still uses a thread during the request.

```kotlin
suspend fun customer(client: StripeClient, id: String) =
    client.await { v1().customers().retrieve(id) }
```

## Delivery guarantees

- This version handles Stripe v1 snapshot events. Configure a webhook API
  version compatible with your chosen SDK. A matching event that cannot be
  safely decoded fails processing.
- Verified events without a handler receive 204. Matching handlers run
  sequentially. An exception stops dispatch and normally produces HTTP 500.
- Keep handlers short. Stripe can deliver an event more than once, including
  after a later handler fails. Make each side effect idempotent. For slow work,
  persist a job before returning. There is no built-in queue or deduplication.

See [Stripe's webhook guidance](https://docs.stripe.com/webhooks) for retry and ordering behaviour.

## Roadmap

- [ ] Explore optional webhook endpoint provisioning (`CREATE`) once the design
  covers ownership, secure storage of the initial signing secret, recovery after
  a failed deployment and coordination between application instances.
