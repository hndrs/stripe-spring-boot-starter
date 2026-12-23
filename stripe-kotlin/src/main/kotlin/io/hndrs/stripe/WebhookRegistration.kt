package io.hndrs.stripe

import com.stripe.StripeClient
import com.stripe.param.WebhookEndpointUpdateParams

/** Add missing subscriptions to an existing endpoint. Serialize updates across deployments. */
suspend fun StripeClient.addWebhookEvents(endpointId: String, webhooks: StripeWebhooks) {
    require(endpointId.isNotBlank()) { "A Stripe webhook endpoint ID is required" }
    val required = webhooks.eventTypes
    if (required.isEmpty()) return

    await {
        val endpoints = v1().webhookEndpoints()
        val current = endpoints.retrieve(endpointId).enabledEvents.toSet()
        if ("*" in current || current.containsAll(required)) return@await

        // Stripe replaces the whole list. Keep names unknown to this SDK as well.
        val params = WebhookEndpointUpdateParams.builder()
            .putExtraParam("enabled_events", (current + required).sorted())
            .build()
        endpoints.update(endpointId, params)
    }
}
