package io.hndrs.stripe

import com.stripe.model.StripeObject

class ConditionExpression<in T : StripeObject> internal constructor(
    val name: String,
    override val scope: EventScope,
    val children: List<ConditionExpression<T>> = emptyList(),
    private val evaluateNode: suspend (StripeEventContext<T>, ConditionReport?) -> Boolean,
) : StripeCondition<T> {
    override val expression get() = this

    override suspend fun matches(context: StripeEventContext<T>) = run(context, null)

    internal suspend fun run(context: StripeEventContext<T>, report: ConditionReport?): Boolean {
        if (report == null) return evaluateNode(context, null)
        report.status = ConditionStatus.ERROR
        val matched = evaluateNode(context, report)
        report.status = if (matched) ConditionStatus.MATCHED else ConditionStatus.FAILED
        return matched
    }

    fun render(): String = renderTree(this, null)
}

enum class ConditionStatus(val symbol: String) {
    MATCHED("✓"), FAILED("✗"), SKIPPED("○"), ERROR("!")
}

/** Each occurrence gets its own result, even if a predicate is reused. */
class ConditionReport internal constructor(private val expression: ConditionExpression<*>) {
    val name get() = expression.name
    var status = ConditionStatus.SKIPPED
        internal set
    val matched get() = status == ConditionStatus.MATCHED
    val children: List<ConditionReport> = expression.children.map(::ConditionReport)

    fun render(): String = renderTree(expression, this)
}

suspend fun <T : StripeObject> StripeCondition<T>.evaluate(context: StripeEventContext<T>): ConditionReport {
    val root = expression
    return ConditionReport(root).also { root.run(context, it) }
}

private fun renderTree(root: ConditionExpression<*>, report: ConditionReport?): String = buildString {
    fun visit(node: ConditionExpression<*>, result: ConditionReport?, prefix: String) {
        if (result != null) append(result.status.symbol).append(' ')
        append(node.name.replace('\n', ' ').replace('\r', ' '))
        if (result?.status == ConditionStatus.SKIPPED) append(" (skipped)")
        node.children.forEachIndexed { index, child ->
            val last = index == node.children.lastIndex
            append('\n').append(prefix).append(if (last) "└── " else "├── ")
            visit(child, result?.children?.get(index), prefix + if (last) "    " else "│   ")
        }
    }
    visit(root, report, "")
}
