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

The first parameter is the Stripe model. The second, optional parameter is
`com.stripe.model.Event`. Methods can return Unit, Java void or Reactor Mono.
Suspending methods must return Unit. The starter waits for completion.

```properties
hndrs.stripe.signing-secret=${STRIPE_WEBHOOK_SECRET}
hndrs.stripe.webhook-path=/stripe-events
```

The endpoint is enabled by the signing secret. An outbound API key is optional.
See the [local setup guide](GETTING_STARTED_GUIDE.md) and [sample](sample).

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
