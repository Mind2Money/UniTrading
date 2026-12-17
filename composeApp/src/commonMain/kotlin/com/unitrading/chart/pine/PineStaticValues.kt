package com.unitrading.chart.pine

internal object DynamicInput

/** Resolve constants without evaluating bars. Only the style editor supplies scalar input values. */
internal class PineStaticValues(
    private val arguments: Map<Int, List<String>>,
    private val enumValues: Map<String, PineEnumValue>,
    private val globalConstants: Map<String, Any?>,
    private val inputs: Map<Int, Any?> = emptyMap(),
) {
    fun staticInput(expr: PineExpr): Any? = when (expr) {
        is PineExpr.Literal -> expr.value
        is PineExpr.ColorLiteral -> parsePineInputColor(expr.hex) ?: DynamicInput
        is PineExpr.Name -> if (expr.path == "na") null else if (expr.path in enumValues) enumValues[expr.path] else if (expr.path in globalConstants) globalConstants[expr.path]
            else pineConstants[expr.path] ?: DynamicInput
        is PineExpr.Unary -> {
            val value = staticInput(expr.value)
            when {
                value is Double && expr.operator == "-" -> -value
                value is Double && expr.operator == "+" -> value
                value is Boolean && expr.operator == "not" -> !value
                else -> DynamicInput
            }
        }
        is PineExpr.Binary -> {
            val left = staticInput(expr.left)
            when {
                left === DynamicInput -> DynamicInput
                expr.operator == "and" && left == false -> false
                expr.operator == "or" && left == true -> true
                else -> {
                    val right = staticInput(expr.right)
                    when {
                        right === DynamicInput -> DynamicInput
                        expr.operator == "and" || expr.operator == "or" -> if (left is Boolean && right is Boolean) right else DynamicInput
                        else -> try {
                            pineBinary(left, expr.operator, right, expr.line) { }
                        } catch (_: PineException) {
                            DynamicInput
                        }
                    }
                }
            }
        }
        is PineExpr.Choose -> when (staticInput(expr.condition)) {
            true -> staticInput(expr.yes)
            false -> staticInput(expr.no)
            else -> DynamicInput
        }
        is PineExpr.Call -> {
            if (expr.id in inputs) inputs[expr.id]
            else if (expr.name == "timestamp" && !expr.isMethod && expr.arguments.size == 1) {
                val text = staticInput(expr.arguments.single().value) as? String
                text?.let(::pineTimestampText)?.toDouble() ?: DynamicInput
            } else if (expr.isMethod || expr.name !in pineConstCalls) DynamicInput else {
                val names = arguments[expr.id]
                val values = expr.arguments.map { staticInput(it.value) }
                if (names == null || values.any { it === DynamicInput }) DynamicInput else runCatching {
                    PineFunctions().call(expr.name, expr.id, PineArgs(expr.line, names.zip(values).toMap()),
                        0, Double.NaN, Double.NaN, Double.NaN) { }
                }.getOrElse { DynamicInput }
            }
        }
        is PineExpr.Tuple -> expr.values.map(::staticInput).let { if (it.any { item -> item === DynamicInput }) DynamicInput else it }
        else -> DynamicInput
    }
}
