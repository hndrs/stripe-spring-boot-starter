# Stripe for Kotlin

Call Stripe as a platform or connected account and receive Stripe snapshot
webhooks. Use either feature independently in standalone Kotlin/JVM, Ktor or Spring Boot.

This branch targets Java 17+ and is under development. The examples use the
unreleased 2.0 API. The old `StripeEventReceiver` base class has been replaced
by typed handlers and Spring annotations.

## Standalone Kotlin

Declare the official Stripe Java SDK in your application. All modules leave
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

val webhooks = stripeWebhooks(requireNotNull(System.getenv("STRIPE_WEBHOOK_SECRET"))) {
    register(updated)
}

suspend fun receive(rawBody: String, signature: String): Int =
    when (webhooks.receive(rawBody, signature)) {
        Delivery.REJECTED -> 400
        Delivery.IGNORED, Delivery.HANDLED -> 204
    }
```

Pass the original UTF-8 request body and the `Stripe-Signature` header.
Reject a missing header. Do not parse and reserialize the JSON before verification.

### Compose standalone components

Use `stripeAccounts` for outbound calls and `stripeWebhooks` for event delivery.
Each builder returns the same type as its corresponding constructor. Either
works on its own. The webhook example above needs only a signing secret.

```kotlin
val accounts = stripeAccounts(apiKey) {
    client { setMaxNetworkRetries(3) }
    resolver<MerchantId> { id -> merchants.requireAccountId(id) }
}

val webhooks = stripeWebhooks(signingSecret) {
    accounts(accounts)
    resolver<Merchant> { accountId?.let { merchants.findByAccountId(it) } }

    on<Subscription>(trialBecameActive() and connectedAccount()) {
        onboarding.activate(resolve<Merchant>())
    }

    register(updated)
}
```

The account builder selects an outbound resolver by the identifier's exact
runtime class. Register one per concrete identifier type, then call
`accounts.withAccount(merchantId) { v1().balance().retrieve() }`.
You can also pass an existing `ConnectedAccountResolver` to `resolver(...)`.

The webhook builder resolves domain objects by result type. Use `register(...)`
for independently defined handlers or argument resolvers. Inline `on` blocks
accept a condition, an SDK event type or a raw event name. Handlers run in
registration order. Omit `accounts(...)` if handlers only need event data and
application lookups.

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

## Ktor 3

Add the adapter and the Stripe SDK to your Ktor server application.

```kotlin
dependencies {
    implementation("io.hndrs:stripe-ktor:2.0.0-SNAPSHOT")
    implementation("com.stripe:stripe-java:35.0.0")
}
```

The plugin reads the same `hndrs.stripe` keys as the Spring starter through
Ktor's application configuration. For example, in `application.conf`:

```hocon
hndrs.stripe {
    api-key = ${?STRIPE_API_KEY}
    signing-secret = ${STRIPE_WEBHOOK_SECRET}
    webhook-path = "/stripe-events"
    webhook.registration.mode = "DISABLED"
    webhook.endpoint-id = ${?STRIPE_WEBHOOK_ENDPOINT_ID}
}
```

Install the plugin, then mount the POST route explicitly. This example serves
`/integrations/stripe-events`. Use `routing { stripeWebhook() }` to serve the
configured path at the root.

```kotlin
import com.stripe.model.Subscription
import io.hndrs.stripe.*
import io.hndrs.stripe.ktor.*
import io.ktor.server.application.*
import io.ktor.server.routing.*

fun Application.module() {
    install(StripeIntegration) {
        webhooks {
            on<Subscription>(trialBecameActive()) {
                log.info("Trial became active for subscription ${data.id}")
            }
        }
    }

    routing {
        route("/integrations") {
            stripeWebhook()
        }
    }
}
```

- **Webhook only** — configure the signing secret. The default path is
  `/stripe-events`. Invalid or missing signatures return 400, handled and
  ignored events return 204, and handler failures propagate to Ktor.
- **Outbound only** — configure just the API key, omit the signing secret
  setting and use `install(StripeIntegration)` without mounting a route.
  Access `application.stripeAccounts` from services wired by the application.
- **Both** — put `client { ... }` and `webhooks { ... }` inside the same
  `install(StripeIntegration)` block. Webhook handlers share the SDK settings
  and use the account from the signed event. Kotlin settings such as
  `webhookPath = "/hooks"` override the file values.

The optional `client` block configures outbound calls. For example, if your
application identifies organisations by `OrganisationId`, register a lookup
that returns the corresponding Stripe `AccountId`.

```kotlin
install(StripeIntegration) {
    client {
        configure { setMaxNetworkRetries(3) }
        accountResolver<OrganisationId> { id ->
            organisations.requireStripeAccountId(id)
        }
    }
}
```

You can then call `stripeAccounts.withAccount(organisationId) { v1().balance().retrieve() }`.
When you already have a Stripe `AccountId`, pass it directly and omit the resolver.

Installing the plugin alone exposes no route and makes no registration call.
With `ADDITIVE`, the first route mount synchronously updates the configured
existing Stripe endpoint during startup. This requires an API key and endpoint
ID when handlers are registered. Multiple mounts share that update. Configure
the public URL in Stripe separately, including any routing prefix.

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

The first parameter is the Stripe model. You can also request one
`com.stripe.model.Event` and one `com.stripe.StripeClient` in either order.
Methods can return Unit, Java void or Reactor Mono.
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

## Resolve domain objects in webhook handlers

Register a suspending lookup for an application type. Conditions, handlers and
other resolvers can call `resolve<T>()` on the event context. For example, a
Connect handler can find the merchant that owns the subscription.

```kotlin
val merchantResolver = stripeArgumentResolver<Merchant> {
    accountId?.let { merchants.findByAccountId(it) }
}
val ownerResolver = stripeArgumentResolver<Owner> {
    users.requireOwner(resolve<Merchant>())
}

val eligible = condition<Subscription>("Enterprise") { resolveOrNull<Merchant>()?.isEnterprise == true }
val converted = stripeHandler<Subscription>(trialBecameActive() and connectedAccount() and eligible) {
    onboarding.activate(resolve<Merchant>(), resolve<Owner>())
}

val webhooks = StripeWebhooks(
    signingSecret,
    handlers = listOf(converted),
    resolvers = listOf(merchantResolver, ownerResolver),
)
```

With Spring Boot, expose each resolver as a bean. Annotated handlers can
request its result by type after the Stripe model, alongside `Event` or
`StripeClient`. No parameter annotations are required.

```kotlin
@Bean
fun merchantResolver(merchants: MerchantRepository) = stripeArgumentResolver<Merchant> {
    accountId?.let { merchants.findByAccountId(it) }
}

class ConnectedTrial : StripeCondition<Subscription> by
    (trialBecameActive() and connectedAccount())

@Bean
fun connectedTrial() = ConnectedTrial()

@StripeEvent(condition = ConnectedTrial::class)
suspend fun converted(subscription: Subscription, merchant: Merchant) {
    onboarding.activate(merchant, subscription.id)
}
```

Use one resolver per concrete, non-generic result class. Duplicate registrations
and missing resolvers for annotated arguments fail at startup. Kotlin lookups
are checked when requested. A delivery shares each lookup, including concurrent
requests for the same object. A new delivery starts with an empty cache.
Resolver exceptions and circular dependencies fail processing.

### Missing records

Return `null` from the resolver when a record is absent. The delivery caches
that result too. Choose how each consumer handles it.

| Kotlin lookup | Spring handler parameter | When the record is absent |
| --- | --- | --- |
| `resolve<Merchant>()` | `merchant: Merchant` | Fail processing |
| `resolveOrNull<Merchant>()` | `merchant: Merchant?` | Return or inject `null` |

To skip just one handler, add a condition such as
`condition<Subscription>("KnownMerchant") { resolveOrNull<Merchant>() != null }`.
Other handlers still run. Optional lookups still require a registered resolver.
Let database and network errors propagate so a temporary outage fails delivery.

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

## Stripe Connect

Use `StripeAccounts` to make calls as a connected account or as the platform.
In standalone Kotlin, create it once with your platform's secret key.
In Spring Boot, set `hndrs.stripe.api-key` and inject `StripeAccounts`.
No webhook endpoint or signing secret is required.

```kotlin
import io.hndrs.stripe.*

val stripe = StripeAccounts(apiKey)

val balance = stripe.withAccount(AccountId("acct_example")) {
    v1().balance().retrieve()
}

val link = stripe.withPlatform {
    v1().accountLinks().create(onboardingParams)
}
```

Each block receives a native `StripeClient`, runs on `Dispatchers.IO` and
returns its last expression. Use the receiver's services inside the block.
Static SDK calls and other clients do not inherit its account. Each connected
block has its own client, and platform calls reuse `stripe.platformClient`.

### Use the originating account in a webhook

Pass `StripeAccounts` to `StripeWebhooks` to access the client from a handler.
The receiver exposes `event`, `data`, `previous`, `accountId` and `stripe`.
Existing two-argument handlers still work.

```kotlin
val converted = stripeHandler<Subscription>(trialBecameActive() and connectedAccount()) {
    val customer = stripe.await { v1().customers().retrieve(data.customer) }
    onboarding.welcome(customer)
}

val webhooks = StripeWebhooks(signingSecret, listOf(converted), accounts = StripeAccounts(apiKey))
```

Use `platformAccount()` to match platform events, `connectedAccount()` for any
connected account, or `connectedAccount(AccountId("acct_example"))` for one.
These filters need no API credentials. They inspect the verified event's
top-level account independently of the payload model. They do not configure
the endpoint's delivery scope in Stripe. Use the signing secret for the
destination sending these events.

Spring Boot supplies the same client as a handler argument when you configure
`hndrs.stripe.api-key` or provide a `StripeAccounts` bean.

```kotlin
@StripeEvent(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED)
suspend fun updated(subscription: Subscription, stripe: StripeClient) {
    val customer = stripe.await { v1().customers().retrieve(subscription.customer) }
    billing.refresh(customer)
}
```

Conditions and handlers share a lazily resolved client for each delivery.
It uses the event's connected account when present and the platform otherwise.
Client access fails for events with a separate authentication `context`,
missing credentials, unknown key prefixes, or missing or mismatched
`livemode`. The library recognizes test and live secret and restricted keys.
For mixed-mode deliveries, use `liveMode()` or `testMode()` to filter before
requesting a client.

### Resolve a business identifier

With Spring Boot, register a resolver for your application's identifier type.
For example, a merchant repository can map an authorized merchant to its Stripe
account.

```kotlin
@JvmInline
value class MerchantId(val value: UUID)

@Component
class MerchantAccountResolver(
    private val merchants: MerchantRepository,
) : ConnectedAccountResolver<MerchantId> {
    override suspend fun resolve(source: MerchantId): AccountId {
        val merchant = merchants.requireAuthorizedMerchant(source)
        return AccountId(checkNotNull(merchant.stripeAccountId))
    }
}
```

The auto-configured `StripeAccounts` looks up the resolver by the identifier's
runtime class when you call `withAccount`.

```kotlin
val payment = stripe.withAccount(merchantId) {
    v1().paymentIntents().create(params)
}
```

If several beans resolve the same identifier type, mark one as `@Primary`
or pass the resolver explicitly. Missing or ambiguous beans fail the call.
The explicit form also works in standalone Kotlin and bypasses registered mappings.

```kotlin
val payment = stripe.withAccount(merchantId, resolver) {
    v1().paymentIntents().create(params)
}
```

Resolution runs once before entering the block. A failed lookup propagates
to the caller and no platform request is made. For delayed operations such as
capture, persist the resolved account ID alongside the PaymentIntent ID and
reuse that account even if the merchant's mapping changes.

### Custom clients

Use `StripeAccounts(apiKey) { setMaxNetworkRetries(2) }` to configure the
SDK builder for both platform and connected clients. Spring Boot exposes the
platform client as the standard `StripeClient` bean. If you already provide
a `StripeClient` bean, auto-configuration backs off because its settings
cannot be copied. Provide a `StripeAccounts` bean explicitly in that case.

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
