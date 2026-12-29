package com.unitrading.chart.pine

/**
 * Private snapshots of raw bars, time windows and numeric results. Whole confirmed pages are
 * shared, the tail is rebuilt, and no subList holds on to an obsolete snapshot. Pine arrays
 * are created separately in intrabarArrays, so an array.set() never modifies these rows.
 */
internal class PineLowerPages<T> private constructor(
    private val pages: List<List<T>>,
    override val size: Int,
) : AbstractList<T>(), RandomAccess {
    override fun get(index: Int): T {
        if (index !in indices) throw IndexOutOfBoundsException()
        return pages[index / PAGE][index % PAGE]
    }

    companion object {
        private const val PAGE = 128

        fun <T> append(previous: List<T>?, retained: Int, tail: List<T>): PineLowerPages<T> {
            val size = retained + tail.size
            val pages = List((size + PAGE - 1) / PAGE) { page ->
                val start = page * PAGE
                val end = minOf(size, start + PAGE)
                if (previous is PineLowerPages<T> && end <= retained) previous.pages[page]
                else List(end - start) { slot ->
                    val index = start + slot
                    if (index < retained) checkNotNull(previous)[index] else tail[index - retained]
                }
            }
            return PineLowerPages(pages, size)
        }
    }
}

/** A suffix can run in a fresh interpreter only when it has no dependencies on earlier rows. */
internal fun PineExpr.lowerNumericColumns(): Int = when (this) {
    is PineExpr.Tuple -> if (values.all { it.lowerNumber() }) values.size else 0
    else -> if (lowerNumber()) 1 else 0
}

private fun PineExpr.lowerNumber(): Boolean = when (this) {
    is PineExpr.Name -> isNumericMarket && path in lowerFields
    is PineExpr.Literal -> value is Double
    is PineExpr.Unary -> operator != "not" && value.lowerNumber()
    is PineExpr.Binary -> arithmetic && left.lowerNumber() && right.lowerNumber()
    else -> false
}

private val lowerFields = setOf("open", "high", "low", "close", "volume", "time", "time_close",
    "hl2", "hlc3", "ohlc4", "hlcc4")

/** Dynamic targets may change on a later tick, including in a previously skipped branch. */
internal fun PineScript.fixedLowerContext(call: PineExpr.Call): Boolean {
    val names = arguments[call.id] ?: return false
    fun argument(key: String) = call.arguments.getOrNull(names.indexOf(key))?.value
    val symbol = argument("symbol")
    return (symbol is PineExpr.Literal || symbol is PineExpr.Name && symbol.isMarket && symbol.path == "syminfo.tickerid") &&
        argument("timeframe") is PineExpr.Literal
}

/** A parent script can observe a new update even when all returned prices are unchanged. */
internal fun PineScript.canSkipLowerClock(): Boolean {
    if (usesWallClock || alertConditions.isNotEmpty()) return false
    return program.statements.all { statement ->
        val expression = when (statement) {
            is PineStmt.Declare -> if (statement.intrabar) return false else statement.initializer
            is PineStmt.TupleDeclare -> statement.initializer
            is PineStmt.Evaluate -> statement.expression
            else -> return false
        }
        !pineSecurityReferencesLocal(expression) { it == "barstate" }
    }
}
