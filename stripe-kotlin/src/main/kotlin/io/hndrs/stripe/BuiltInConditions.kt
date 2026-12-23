package io.hndrs.stripe

import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import com.stripe.model.MetadataStore
import com.stripe.model.StripeObject
import kotlin.reflect.KFunction1
import kotlin.reflect.KProperty1

/** Stripe includes a previous_attributes key even when its old value was null. */
fun changed(field: String) = condition<StripeObject>("Changed($field)") {
    field in previous
}

fun changedFrom(field: String, from: Any?) = condition<StripeObject>("ChangedFrom($field)") {
    field in previous && equivalent(previous[field], from)
}

fun changedTo(field: String, to: Any?) = condition<StripeObject>(changedToLabel(field, to)) {
    field in previous && currentMatches(field, to)
}

fun transitioned(field: String, from: Any?, to: Any?) = condition<StripeObject>(transitionLabel(field, from, to)) {
    field in previous && equivalent(previous[field], from) && currentMatches(field, to)
}

fun <T : StripeObject> changed(field: KFunction1<T, *>): StripeCondition<T> =
    changed(field.stripeName())

fun <T : StripeObject, V> changedFrom(field: KFunction1<T, V>, from: V): StripeCondition<T> =
    changedFrom(field.stripeName(), from)

fun <T : StripeObject, V> changedTo(field: KFunction1<T, V>, to: V): StripeCondition<T> =
    changedTo(field.stripeName(), field, to)

fun <T : StripeObject, V> transitioned(field: KFunction1<T, V>, from: V, to: V): StripeCondition<T> =
    transitioned(field.stripeName(), field, from, to)

fun <T : StripeObject> changed(field: KProperty1<T, *>): StripeCondition<T> =
    changed(field.name.toSnakeCase())

fun <T : StripeObject, V> changedFrom(field: KProperty1<T, V>, from: V): StripeCondition<T> =
    changedFrom(field.name.toSnakeCase(), from)

fun <T : StripeObject, V> changedTo(field: KProperty1<T, V>, to: V): StripeCondition<T> =
    changedTo(field.name.toSnakeCase(), field, to)

fun <T : StripeObject, V> transitioned(field: KProperty1<T, V>, from: V, to: V): StripeCondition<T> =
    transitioned(field.name.toSnakeCase(), field, from, to)

private fun <T : StripeObject, V> changedTo(key: String, read: (T) -> V, to: V) =
    condition<T>(changedToLabel(key, to)) {
        key in previous && currentMatches(key, read, to)
    }

private fun <T : StripeObject, V> transitioned(key: String, read: (T) -> V, from: V, to: V) =
    condition<T>(transitionLabel(key, from, to)) {
        key in previous && equivalent(previous[key], from) && currentMatches(key, read, to)
    }

private fun <T : StripeObject, V> StripeEventContext<T>.currentMatches(key: String, read: (T) -> V, to: V): Boolean =
    if (to == null) currentMatches(key, null) else equivalent(read(data), to)

private fun changedToLabel(key: String, to: Any?) =
    if (key == "status" && to is String) "ChangedTo(status, $to)" else "ChangedTo($key)"

private fun transitionLabel(key: String, from: Any?, to: Any?) = when {
    key == "status" && from is String && to is String -> "Transitioned(status, $from → $to)"
    from is Boolean && to is Boolean -> "Transitioned($key, $from → $to)"
    else -> "Transitioned($key)"
}

fun hasMetadata(key: String) = condition<StripeObject>("HasMetadata($key)") {
    (data as? MetadataStore<*>)?.metadata?.containsKey(key) == true
}

fun hasMetadata(key: String, value: String) = condition<StripeObject>("HasMetadata($key)") {
    (data as? MetadataStore<*>)?.metadata?.get(key) == value
}

fun liveMode() = condition<StripeObject>("LiveMode") { event.livemode == true }
fun testMode() = condition<StripeObject>("TestMode") { event.livemode == false }

private val upperCase = Regex("[A-Z]")
private fun String.toSnakeCase() = replace(upperCase) { "_${it.value.lowercase()}" }

private fun KFunction1<*, *>.stripeName(): String {
    require(name.startsWith("get") && name.length > 3 && name[3].isUpperCase()) {
        "Expected a Stripe model getter such as Subscription::getStatus"
    }
    return name.drop(3).replaceFirstChar(Char::lowercase).toSnakeCase()
}

private fun equivalent(actual: Any?, expected: Any?): Boolean =
    if (actual is Number && expected is Number) {
        actual.toString().toBigDecimal().compareTo(expected.toString().toBigDecimal()) == 0
    } else actual == expected

private fun StripeEventContext<*>.currentMatches(field: String, expected: Any?): Boolean {
    val value = snapshot.get(field) ?: return false
    return when (value) {
        is JsonNull -> expected == null
        is JsonPrimitive -> when {
            value.isBoolean -> value.asBoolean == expected
            value.isNumber -> equivalent(value.asNumber, expected)
            else -> value.asString == expected
        }
        else -> false
    }
}
