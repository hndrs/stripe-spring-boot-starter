# Run the sample locally

Use a JDK 21 installation and the Stripe CLI in test mode. From the project root,
run the tests and start forwarding events.

```shell
./gradlew clean check
stripe listen --forward-to localhost:8080/stripe-events
```

In a second terminal, set `STRIPE_WEBHOOK_SECRET` to the signing secret printed
by the listener. Keep it out of source control. Start the MVC sample.

```shell
./gradlew :sample:run
```

Trigger a test event from another terminal.

```shell
stripe trigger customer.subscription.updated
```

Look for a subscription update in the application log and HTTP 204 in the CLI.
The sample uses a [typed handler bean](sample/src/main/kotlin/io/hndrs/stripe/sample/ExampleReceiver.kt).
The [HTTP tests](starter/src/test/kotlin/io/hndrs/stripe/WebhookHttpTest.kt)
exercise both MVC and WebFlux locally without a Stripe account.
