import com.stripe.param.WebhookEndpointCreateParams.EnabledEvent
import java.io.File

private fun String.pascalCase() = split('.', '_').joinToString("") { it.replaceFirstChar(Char::uppercase) }

private fun groupName(prefix: String) = when (prefix) {
    "customer.subscription" -> "Subscription"
    "invoiceitem" -> "InvoiceItem"
    else -> prefix.pascalCase()
} + "Events"

fun main(args: Array<String>) {
    val groups = EnabledEvent.values().filterNot { it == EnabledEvent.ALL }
        .map { it.value }.sorted().groupBy { it.substringBeforeLast('.') }

    val source = buildString {
        appendLine("// Generated from stripe-java. Do not edit.")
        appendLine("package io.hndrs.stripe")
        for ((prefix, events) in groups) {
            appendLine()
            appendLine("object ${groupName(prefix)} {")
            for (event in events) {
                val action = event.substringAfterLast('.')
                val constant = action.uppercase()
                appendLine("    const val $constant = \"$event\"")
            }
            appendLine("}")
        }
    }
    File(args.single(), "StripeEvents.kt").apply { parentFile.mkdirs(); writeText(source) }
}
