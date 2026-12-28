package com.unitrading.app

import com.unitrading.broker.ClosedTrade
import com.unitrading.broker.Side
import kotlinx.datetime.*

internal enum class HoldingBucket { UP_TO_5, UP_TO_10, UP_TO_15, OVER_15, UNKNOWN }

private fun ClosedTrade.holdingBucket(): HoldingBucket {
    if (openedAtMs <= 0 || closedAtMs < openedAtMs) return HoldingBucket.UNKNOWN
    val duration = closedAtMs - openedAtMs
    return when {
        duration <= 5 * 60_000L -> HoldingBucket.UP_TO_5
        duration <= 10 * 60_000L -> HoldingBucket.UP_TO_10
        duration <= 15 * 60_000L -> HoldingBucket.UP_TO_15
        else -> HoldingBucket.OVER_15
    }
}

/** Only closes with a known net amount participate. Gross and fees have separate coverage. */
internal data class PerformanceStats(
    val count: Int, val wins: Int, val losses: Int, val feesKnown: Int, val grossKnown: Int,
    val netMicros: Long?, val grossMicros: Long?, val feesMicros: Long?,
    val positiveMicros: Long?, val negativeMicros: Long?, val bestMicros: Long?, val worstMicros: Long?,
) {
    val winRate: Double? get() = if (count == 0) null else wins * 100.0 / count
}

internal data class PerformanceReport(
    val total: PerformanceStats,
    val symbols: Map<String, PerformanceStats>,
    val sides: Map<Side?, PerformanceStats>,
    val holding: Map<HoldingBucket, PerformanceStats>,
    val fees: Map<Boolean, PerformanceStats>,
    val days: Map<LocalDate, PerformanceStats>,
    val weeks: Map<LocalDate, PerformanceStats>,
    val months: Map<LocalDate, PerformanceStats>,
)

/**
 * Exact, reversible sum. Even Int.MAX_VALUE rows fit when adding the signed high halves
 * and unsigned low halves separately. Removing Long.MIN_VALUE never needs to negate it.
 */
private class MicrosSum {
    private var high = 0L
    private var low = 0L
    var count = 0
        private set

    fun adjust(amount: Long?, copies: Int) {
        if (amount == null) return
        high += (amount shr 32) * copies
        low += (amount and 0xffff_ffffL) * copies
        count += copies
    }

    fun value(): Long? {
        val upper = high + (low shr 32)
        if (count == 0 || upper !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        return (upper shl 32) or (low and 0xffff_ffffL)
    }
}

private class PerformanceBucket {
    private val net = MicrosSum()
    private val gross = MicrosSum()
    private val fees = MicrosSum()
    private val positive = MicrosSum()
    private val negative = MicrosSum()
    private val amounts = mutableMapOf<Long, Int>()
    private var best: Long? = null
    private var worst: Long? = null
    private var cached: PerformanceStats? = null
    val empty get() = net.count == 0

    fun adjust(row: ClosedTrade, copies: Int) {
        val value = checkNotNull(row.netPnlMicros)
        val remaining = (amounts[value] ?: 0) + copies
        if (remaining == 0) {
            amounts.remove(value)
            if (best == value) best = null
            if (worst == value) worst = null
        } else {
            amounts[value] = remaining
            if (empty || value > (best ?: Long.MAX_VALUE)) best = value
            if (empty || value < (worst ?: Long.MIN_VALUE)) worst = value
        }
        net.adjust(value, copies)
        if (value > 0) positive.adjust(value, copies)
        if (value < 0) negative.adjust(value, copies)
        gross.adjust(row.grossPnlMicros, copies)
        fees.adjust(row.feesMicros, copies)
        cached = null
    }

    fun snapshot(): PerformanceStats {
        cached?.let { return it }
        // Scan distinct amounts only if the previous extreme was withdrawn.
        if (best == null) best = amounts.keys.maxOrNull()
        if (worst == null) worst = amounts.keys.minOrNull()
        return PerformanceStats(net.count, positive.count, negative.count, fees.count, gross.count,
            net.value(), gross.value(), fees.value(), positive.value(), negative.value(), best, worst)
            .also { cached = it }
    }
}

private class PerformanceGroups<K>(private val order: Comparator<K>) {
    private val buckets = mutableMapOf<K, PerformanceBucket>()

    fun adjust(key: K, row: ClosedTrade, copies: Int) {
        val bucket = buckets.getOrPut(key) { PerformanceBucket() }
        bucket.adjust(row, copies)
        if (bucket.empty) buckets.remove(key)
    }

    fun snapshot() = buckets.keys.sortedWith(order).associateWith { buckets.getValue(it).snapshot() }
}

/**
 * One index per account and date convention. Compare snapshots as multisets so a corrected
 * close removes its former contribution, reordering is free, and reused IDs cannot merge rows.
 * Only changed records are assigned dates and applied to the running totals.
 */
internal class AnalyticsPerformance {
    private var dates: AnalysisDates? = null
    private var counts: Map<ClosedTrade, Int> = emptyMap()
    private var report: PerformanceReport? = null
    private val total = PerformanceBucket()
    private val symbols = PerformanceGroups<String>(naturalOrder())
    private val sides = PerformanceGroups<Side?>(compareBy { it?.ordinal ?: Int.MAX_VALUE })
    private val holding = PerformanceGroups<HoldingBucket>(naturalOrder())
    private val fees = PerformanceGroups<Boolean>(reverseOrder())
    private val days = PerformanceGroups<LocalDate>(reverseOrder())
    private val weeks = PerformanceGroups<LocalDate>(reverseOrder())
    private val months = PerformanceGroups<LocalDate>(reverseOrder())

    private fun adjust(row: ClosedTrade, copies: Int, basis: AnalysisDates) {
        val day = basis.close(row).date
        total.adjust(row, copies)
        symbols.adjust(row.symbol, row, copies)
        sides.adjust(row.side.takeIf { row.directionKnown }, row, copies)
        holding.adjust(row.holdingBucket(), row, copies)
        fees.adjust(row.feesMicros != null, row, copies)
        days.adjust(day, row, copies)
        // Align each weekly total with one Sunday-first row in calendarDates.
        weeks.adjust(day.minus(day.dayOfWeek.isoDayNumber % 7, DateTimeUnit.DAY), row, copies)
        months.adjust(LocalDate(day.year, day.month, 1), row, copies)
    }

    fun update(rows: List<ClosedTrade>, dates: AnalysisDates): PerformanceReport {
        val next = rows.asSequence().filter { it.netPnlMicros != null }.groupingBy { it }.eachCount()
        val previous = this.dates
        if (previous === dates && counts == next) report?.let { return it }
        if (previous != null) for ((row, count) in counts) {
            val keep = if (previous === dates) next[row] ?: 0 else 0
            if (keep < count) adjust(row, keep - count, previous)
        }
        for ((row, count) in next) {
            val kept = if (previous === dates) counts[row] ?: 0 else 0
            if (kept < count) adjust(row, count - kept, dates)
        }
        this.dates = dates
        counts = next
        return PerformanceReport(total.snapshot(), symbols.snapshot(), sides.snapshot(), holding.snapshot(),
            fees.snapshot(), days.snapshot(), weeks.snapshot(), months.snapshot()).also { report = it }
    }
}
