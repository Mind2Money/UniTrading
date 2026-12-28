package com.unitrading.chart.pine

// Parser call IDs are nonnegative. A drawing family has no stable per-bar object ID.
internal const val PINE_LINES_STYLE = -1
internal const val PINE_BOXES_STYLE = -2
internal val drawingStyleIds = mapOf("line.new" to PINE_LINES_STYLE, "polyline.new" to PINE_LINES_STYLE, "box.new" to PINE_BOXES_STYLE)

/** One row per compiled output. Names are presentation only: two plots may have the same title. */
internal data class PineOutputSpec(
    val id: Int,
    val title: String,
    val color: Int?,
    val width: Int?,
    val pattern: PineStroke?,
    val columns: Boolean = false,
    val supportsPattern: Boolean = pattern != null,
)

/** Resolve only scalar expressions used for styling, never run the indicator or request history here. */
internal fun PineScript.outputSpecs(overrides: Map<String, String>): List<PineOutputSpec> {
    if (styleCalls.isEmpty()) return emptyList()
    val scalar = inputs.filterNot { it.kind == PineInputKind.SOURCE || it.key == PINE_CALCULATED_BARS_INPUT }
        .associate { it.callId to (it.parse(overrides[it.key] ?: it.defaultValue) ?: DynamicInput) }
    val globals = mutableMapOf<String, Any?>()
    val evaluator = PineStaticValues(arguments, enumValues, globals, scalar, legacy = program.version == 5)
    for (statement in program.statements) {
        when (statement) {
            is PineStmt.Declare -> {
                globals[statement.name] = evaluator.staticInput(statement.initializer)
                evaluator.rememberType(statement)
            }
            is PineStmt.Assign -> globals[statement.name] = DynamicInput
            else -> Unit
        }
    }
    return styleCalls.mapNotNull { call ->
        drawingStyleIds[call.name]?.let { id ->
            val title = if (id == PINE_LINES_STYLE) "All drawing lines" else "All box borders"
            return@mapNotNull PineOutputSpec(id, title, null, null, null, supportsPattern = true)
        }
        val names = arguments.getValue(call.id)
        fun arg(name: String, fallback: Any? = null): Any? {
            val expr = call.arguments.getOrNull(names.indexOf(name))?.value ?: return fallback
            return evaluator.staticInput(expr)
        }
        val display = arg("display") as? PineDisplay
        if (arg("editable") == false || display != null && PineDisplayFlag.PANE !in display) return@mapNotNull null
        val level = call.name == "hline"
        val candle = call.name == "plotcandle" || call.name == "plotbar"
        val style = arg("style", PinePlotStyle.LINE) as? PinePlotStyle
        val columns = style == PinePlotStyle.COLUMNS
        val stroke = when (val pattern = arg("linestyle", PineStroke.SOLID)) {
            is PineStroke -> pattern
            is String -> PineStroke.entries.firstOrNull { it.name.equals(pattern, ignoreCase = true) }
            else -> null
        }
        val hasStroke = !candle && !columns && style != PinePlotStyle.HISTOGRAM && style != PinePlotStyle.CROSS &&
            style != PinePlotStyle.CIRCLES
        val title = (arg("title") as? String)?.trim().orEmpty().ifEmpty {
            when (call.name) {
                "hline" -> "Horizontal line"
                "plotcandle" -> "Candle"
                "plotbar" -> "Bar"
                else -> "Plot"
            }
        }
        val default = PineColor(if (level) 0xFF787B86.toInt() else PINE_BLUE)
        PineOutputSpec(call.id, title.take(96), (arg("color", default) as? PineColor)?.argb,
            when {
                columns -> 4
                candle -> null
                else -> (arg("linewidth", 1.0) as? Double)?.toInt()
            }, stroke.takeIf { hasStroke }, columns, hasStroke)
    }
}
