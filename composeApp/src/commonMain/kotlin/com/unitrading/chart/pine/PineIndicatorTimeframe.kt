package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe

/** Execute on the declared bars, then map their visual series back to the chart's bars. */
internal class PineIndicatorTimeframe(
    private val script: PineScript,
    private val instrument: Instrument,
    private val chartFrame: Timeframe,
    private val target: PineResolution,
    foreground: Int,
    background: Int,
    inputs: Map<String, String>,
    private val checkCancelled: () -> Unit,
    budget: PineWorkBudget,
    private val chartBarCap: Int = Int.MAX_VALUE,
) {
    private val session = PineRealtimeSession(script.copy(declaredTimeframe = null), instrument, target.nominalFrame,
        foreground, background, inputs, checkCancelled, executionFrame = target, budget = budget, chartBarCap = chartBarCap)
    private data class Projection(val input: PineResult, val selection: IntArray, val result: PineResult)
    private var projection: Projection? = null

    fun update(chart: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext?,
        chartContext: PineChartContext): PineResult? {
        if (chart.isEmpty()) {
            session.update(emptyList(), realtime, lastConfirmed)
            projection = null
            return null
        }
        val data = security ?: PineSecurityContext(emptyMap())
        val lastChart = data.chartWindow(chart, chart.lastIndex, chartFrame, instrument)
        val fallbackEnd = if (lastChart.end == Long.MAX_VALUE) lastChart.start + chartFrame.millis else lastChart.end
        val latest = minOf(lastChart.end, data.asOf ?: (fallbackEnd - if (lastConfirmed) 0L else 1L))
        val (feed, windows) = data.indicatorBars(target, chart, chartFrame, instrument, latest,
            script.program.statements.first().line, checkCancelled, minOf(chartBarCap, maxOf(MAX_PINE_BARS, session.historyLimit)))
        val targetConfirmed = windows.lastOrNull()?.let { it.end <= latest } ?: true
        val result = session.update(feed, realtime, targetConfirmed, data, windows, chartContext)
            ?: return PineResult(script.title, script.overlay, emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyArray(), emptyArray(), valueFormat = script.valueFormat, precision = script.precision,
                explicitPlotZorder = script.explicitPlotZorder, behindChart = script.behindChart)
        val evaluated = windows.subList(windows.size - session.evaluatedBars.size, windows.size)
        val developing = (realtime || data.replay) && !script.timeframeGaps
        val selection = IntArray(chart.size) { -1 }
        val firstChartBar = IntArray(evaluated.size) { -1 }
        var closed = -1
        var previousEnd = Long.MIN_VALUE
        for (i in chart.indices) {
            if (i % 256 == 0) checkCancelled()
            val chartWindow = data.chartWindow(chart, i, chartFrame, instrument)
            val cutoff = minOf(chartWindow.end, latest)
            while (closed + 1 < evaluated.size && evaluated[closed + 1].end <= cutoff) closed++
            val next = evaluated.getOrNull(closed + 1)
            val previous = if (i == 0) chartWindow.start else previousEnd
            val selected = when {
                i == chart.lastIndex && developing && next != null && next.start < cutoff -> closed + 1
                closed < 0 -> -1
                script.timeframeGaps && evaluated[closed].end <= previous -> -1
                else -> closed
            }
            selection[i] = selected
            if (selected >= 0 && firstChartBar[selected] < 0) firstChartBar[selected] = i
            previousEnd = cutoff
        }
        val previous = projection
        if (previous != null && previous.input === result && previous.selection.contentEquals(selection)) return previous.result
        return result.toChartBars(selection, firstChartBar, checkCancelled).also { projection = Projection(result, selection, it) }
    }
}

private fun PineResult.toChartBars(
    selection: IntArray, firstChartBar: IntArray, checkCancelled: () -> Unit,
): PineResult {
    fun PinePlotSamples.align(offset: Int = 0): PinePlotSamples {
        val mapped = PinePlotSamples(selection.size)
        for (i in selection.indices) {
            val index = selection[i]
            if (index < 0) continue
            val source = index - offset
            mapped.write(i, get(source), color(source))
        }
        return mapped
    }

    fun PineColorSamples.align(): PineColorSamples {
        if (size == 0) return this
        val mapped = PineColorSamples(selection.size)
        if (hasColor) for (i in selection.indices) {
            val color = get(selection[i]) ?: continue
            mapped.write(i, color)
        }
        return mapped
    }

    val pane = backgroundSamples.align()
    return copy(
        plots = plots.map { plot ->
            checkCancelled()
            plot.copy(samples = plot.samples.align(plot.offset), offset = 0)
        },
        fills = fills.map { f ->
            checkCancelled()
            f.copy(samples = f.samples.align(), gradient = f.gradient?.let {
                PineGradient(it.topSamples.align(), it.bottomSamples.align())
            })
        },
        marks = marks.mapNotNull { mark ->
            firstChartBar.getOrNull(mark.index)?.takeIf { it >= 0 }?.let { mark.copy(index = it) }
        },
        backgroundSamples = pane,
        priceBackgroundSamples = if (priceBackgroundSamples === backgroundSamples) pane else priceBackgroundSamples.align(),
        barColorSamples = barColorSamples.align(),
        candlePlots = candlePlots.map { plot ->
            checkCancelled()
            val mapped = PineCandleSamples(selection.size)
            val source = plot.samples
            for (i in selection.indices) {
                val index = selection[i]
                if (index < 0 || !source.open(index).isFinite()) continue
                mapped.write(i, source.open(index), source.high(index), source.low(index), source.close(index),
                    source.color(index), source.wickColor(index), source.borderColor(index))
            }
            plot.copy(samples = mapped)
        },
        alerts = alerts.map { alert ->
            checkCancelled()
            val mapped = PineAlertSamples(selection.size)
            for (i in selection.indices) {
                val index = selection[i]
                if (index >= 0 && firstChartBar[index] == i && alert.samples[index]) mapped.write(i, true)
            }
            alert.copy(samples = mapped)
        },
    )
}
