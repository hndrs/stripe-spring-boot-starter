package io.hndrs.stripe.sample

import com.stripe.model.Subscription
import io.hndrs.stripe.StripeEventType
import io.hndrs.stripe.cancellationScheduled
import io.hndrs.stripe.stripeHandler
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class ExampleReceiver {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun scheduledCancellation() = stripeHandler<Subscription>(cancellationScheduled()) { subscription, _ ->
        log.info("Period-end cancellation scheduled for subscription {}", subscription.id)
    }

    @Bean
    fun subscriptionUpdated() = stripeHandler<Subscription>(StripeEventType.CUSTOMER__SUBSCRIPTION__UPDATED) { subscription, event ->
        log.info("Subscription {} updated by event {}", subscription.id, event.id)
    }
}
