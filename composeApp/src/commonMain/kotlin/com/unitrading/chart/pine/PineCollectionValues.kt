package com.unitrading.chart.pine

internal fun pineCollectionMedian(sorted: List<Double>): Double {
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) sorted[middle - 1] / 2 + sorted[middle] / 2 else sorted[middle]
}

internal fun pineCollectionMode(numbers: List<Double>): Double {
    val frequencies = mutableMapOf<Double, Int>()
    var mode = Double.NaN
    var maxCount = 0
    for (number in numbers) {
        val key = if (number == 0.0) 0.0 else number
        val count = (frequencies[key] ?: 0) + 1
        frequencies[key] = count
        if (count > maxCount || count == maxCount && key < mode) {
            maxCount = count
            mode = key
        }
    }
    return mode
}

internal fun pineCollectionVariance(numbers: List<Double>, mean: Double, biased: Boolean): Double {
    val divisor = numbers.size - if (biased) 0 else 1
    if (divisor <= 0) return Double.NaN
    return numbers.sumOf { (it - mean) * (it - mean) } / divisor
}

internal fun pineCollectionSortWork(size: Int): Int = size * (1 + 32 - size.countLeadingZeroBits())

internal fun sortValue(value: Any?, field: String?, records: PineRecords, args: PineArgs): Any? =
    if (field == null || pineNa(value)) value else records.get(value, field, args.line)

internal fun pineCompareSortValues(left: Any?, right: Any?, args: PineArgs): Int {
    val missingLeft = pineNa(left) || left == ""
    val missingRight = pineNa(right) || right == ""
    return when {
        missingLeft && missingRight -> 0
        missingLeft -> 1
        missingRight -> -1
        left is Double && right is Double -> if (left == right) 0 else left.compareTo(right)
        left is String && right is String -> left.compareTo(right)
        else -> args.error("集合排序类型无效")
    }
}

internal fun pineCollectionText(values: List<Any?>, columns: Int, args: PineArgs, charge: (Int) -> Unit): String {
    if (values.isEmpty()) return "[]"
    return buildString {
        for ((index, value) in values.withIndex()) {
            charge(1)
            if (index % columns == 0) append('[') else append(", ")
            val text = when (value) {
                null -> "NaN"
                is Double -> value.toString().removeSuffix(".0")
                is String, is Boolean -> value.toString()
                is PineEnumValue -> value.title
                else -> args.error("暂不支持将该集合元素转换为文字")
            }
            if (length + text.length > MAX_PINE_STRING - 4) {
                append(text.take((MAX_PINE_STRING - length - 4).coerceAtLeast(0))).append("...]")
                break
            }
            append(text)
            if ((index + 1) % columns == 0) {
                append(']')
                if (index < values.lastIndex) append('\n')
            }
        }
    }.take(MAX_PINE_STRING)
}
