package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import kotlin.math.abs

private const val MAX_PINE_MARKS = 10_000
private const val MAX_PINE_OFFSET = 100_000

private data class VisualRef(val id: Int, val level: Boolean, val onPrice: Boolean)

/** One bounded output buffer per plotting call site, separate from series and from persistent drawing objects. */
internal class PineVisuals(private val overlay: Boolean, private val candles: List<Candle>, private val priceFactor: Double) {
    private val plots = mutableMapOf<Int, PinePlot>()
    private val levels = mutableMapOf<Int, PineLevel>()
    private val fills = mutableMapOf<Int, PineFill>()
    private val candlePlots = mutableMapOf<Int, PineCandlePlot>()
    private val alerts = mutableMapOf<Int, PineAlertCondition>()
    private val visualOrder = mutableListOf<Int>()
    private val marks = mutableListOf<PineMark>()
    private var hasRelativeArrows = false
    private val markOrigins = mutableListOf<Pair<Int, Int>>()
    private val plotWindows = mutableMapOf<Int, Int>()
    private val candleWindows = mutableMapOf<Int, Int>()
    private val fillWindows = mutableMapOf<Int, Int>()
    private val markWindows = mutableMapOf<Int, Int>()
    private var paneTint: PineColorSamples? = null
    private var priceTint: PineColorSamples? = null
    private var barTint: PineColorSamples? = null

    /** Copy chart outputs so a speculative realtime bar cannot mutate a committed result. */
    fun checkpoint(nextCandles: List<Candle>): PineVisuals = PineVisuals(overlay, nextCandles, priceFactor).also { copy ->
        for ((id, plot) in plots) {
            copy.plots[id] = plot.copy(samples = plot.samples.checkpoint(nextCandles.size))
        }
        copy.levels.putAll(levels)
        fills.forEach { (id, fill) -> copy.fills[id] = fill.checkpoint(nextCandles.size) }
        candlePlots.forEach { (id, plot) -> copy.candlePlots[id] = plot.copy(samples = plot.samples.checkpoint(nextCandles.size)) }
        alerts.forEach { (id, alert) -> copy.alerts[id] = alert.copy(samples = alert.samples.checkpoint(nextCandles.size)) }
        copy.visualOrder.addAll(visualOrder)
        copy.marks.addAll(marks)
        copy.hasRelativeArrows = hasRelativeArrows
        copy.markOrigins.addAll(markOrigins)
        copy.plotWindows.putAll(plotWindows); copy.candleWindows.putAll(candleWindows)
        copy.fillWindows.putAll(fillWindows); copy.markWindows.putAll(markWindows)
        copy.paneTint = paneTint?.checkpoint(nextCandles.size)
        copy.priceTint = priceTint?.checkpoint(nextCandles.size)
        copy.barTint = barTint?.checkpoint(nextCandles.size)
    }

    fun result(title: String, drawings: List<PineDrawing>): PineResult {
        val filteredPlots = plots.values.map { plot ->
            val cutoff = (candles.size - (plotWindows[plot.id] ?: candles.size)).coerceAtLeast(0)
            plot.copy(samples = plot.samples.checkpoint(first = cutoff))
        }
        val filteredFills = fills.map { (id, fill) ->
            val cutoff = (candles.size - (fillWindows[id] ?: candles.size)).coerceAtLeast(0)
            fill.checkpoint(candles.size, cutoff)
        }
        val visibleMarks = marks.filterIndexed { index, _ ->
            val (id, origin) = markOrigins[index]
            origin >= candles.size - (markWindows[id] ?: candles.size)
        }
        val filteredMarks = (if (hasRelativeArrows) sizedArrows(visibleMarks) else visibleMarks).sortedBy { it.index }
        val filteredCandles = candlePlots.values.map { plot ->
            val cutoff = (candles.size - (candleWindows[plot.id] ?: candles.size)).coerceAtLeast(0)
            plot.copy(samples = plot.samples.checkpoint(first = cutoff))
        }
        val backgrounds = paneTint?.checkpoint() ?: PineColorSamples(candles.size)
        val barColors = barTint?.checkpoint() ?: PineColorSamples(candles.size)
        val priceBackgrounds = if (overlay) backgrounds else priceTint?.checkpoint() ?: PineColorSamples(candles.size)
        val conditions = alerts.values.map { it.copy(samples = it.samples.checkpoint()) }
        return PineResult(title, overlay, filteredPlots, levels.values.toList(), filteredFills, filteredMarks,
            drawings, backgrounds, barColors, priceBackgrounds, filteredCandles, conditions, visualOrder.toList())
    }

    private fun sizedArrows(visible: List<PineMark>): List<PineMark> {
        val extremes = mutableMapOf<Int, Pair<Double, Double>>()
        for (mark in visible) mark.arrow?.let { arrow ->
            val previous = extremes[mark.siteId]
            if (previous == null) extremes[mark.siteId] = arrow.magnitude to arrow.magnitude
            else if (arrow.magnitude < previous.first || arrow.magnitude > previous.second)
                extremes[mark.siteId] = minOf(previous.first, arrow.magnitude) to maxOf(previous.second, arrow.magnitude)
        }
        return visible.map { mark ->
            val arrow = mark.arrow ?: return@map mark
            val (min, max) = extremes.getValue(mark.siteId)
            val fraction = if (max == min) 0.0 else (arrow.magnitude - min) / (max - min)
            mark.copy(size = (arrow.minHeight + fraction * (arrow.maxHeight - arrow.minHeight)).toFloat())
        }
    }

    fun call(name: String, id: Int, args: PineArgs, bar: Int): Any? {
        when (name) {
            "plot", "hline", "fill", "plotcandle", "plotbar", "plotarrow", "plotshape", "plotchar" -> if (id !in visualOrder) visualOrder.add(id)
        }
        return when (name) {
        "plot" -> plot(id, args, bar)
        "hline" -> hline(id, args)
        "fill" -> fill(id, args, bar)
        "plotcandle" -> candle(id, args, bar)
        "plotbar" -> candle(id, args, bar, ohlcBar = true)
        "plotarrow" -> arrow(id, args, bar)
        "alertcondition" -> alert(id, args, bar)
        "plotshape", "plotchar" -> mark(name, id, args, bar)
        "bgcolor", "barcolor" -> tint(name, args, bar)
        else -> args.error("不支持的绘图函数 $name")
        }
    }

    private fun plot(id: Int, args: PineArgs, bar: Int): VisualRef {
        if (args.has("show_last")) plotWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
        val item = plots.getOrPut(id) {
            val format = args.text("format", "inherit")
            if (format !in setOf("inherit", "price", "percent", "volume")) args.error("plot 的 format 无效")
            PinePlot(id, args.text("title", "Plot"), PinePlotSamples(candles.size),
                args.enum("style", PinePlotStyle.LINE), args.integer("linewidth", 1, 1, 20).toFloat(), args.offset(),
                args.number("histbase", 0.0), args.onPrice(), args.displayed(), PineDisplayFlag.DATA_WINDOW in args.display(),
                args.stroke("linestyle"), format.takeUnless { it == "inherit" },
                if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                trackPrice = args.bool("trackprice"), join = args.bool("join"), editable = args.bool("editable", true),
                statusLine = PineDisplayFlag.STATUS_LINE in args.display())
        }
        if (args.showsBar(bar)) {
            item.samples.write(bar, args.number("series"), args.color("color", PINE_BLUE))
        }
        return VisualRef(id, false, item.onPrice)
    }

    private fun hline(id: Int, args: PineArgs): VisualRef {
        val item = levels.getOrPut(id) {
            PineLevel(id, args.text("title", "水平线"), args.number("price"), args.color("color", 0xFF787B86.toInt()),
                args.stroke("linestyle"), args.integer("linewidth", 1, 1, 20).toFloat(), overlay, args.displayed(), args.bool("editable", true))
        }
        return VisualRef(id, true, item.onPrice)
    }

    private fun fill(id: Int, args: PineArgs, bar: Int) {
        if (args.has("show_last")) fillWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
        val first = (args["plot1"] ?: args["hline1"]) as? VisualRef ?: args.error("fill 需要 plot 或 hline 返回的引用")
        val second = (args["plot2"] ?: args["hline2"]) as? VisualRef ?: args.error("fill 需要 plot 或 hline 返回的引用")
        if (first.level != second.level || first.onPrice != second.onPrice) args.error("fill 的两个引用必须同类型且位于同一窗格")
        val item = fills.getOrPut(id) {
            // Two plot IDs alone resolve to the ordinary overload. Any gradient-specific
            // slot selects the gradient, even when the first boundary was omitted.
            val isGradient = args.has("top_value") || args.has("bottom_value") ||
                args.has("top_color") || args.has("bottom_color")
            PineFill(first.id, second.id, PineColorSamples(candles.size), first.onPrice, id,
                if (isGradient) PineGradient(candles.size) else null, args.bool("fillgaps"))
        }
        if (args.displayed() && args.showsBar(bar)) {
            val gradient = item.gradient
            if (gradient != null) {
                val top = args.number("top_value")
                val bottom = args.number("bottom_value")
                val topColor = args.color("top_color")
                val bottomColor = args.color("bottom_color")
                gradient.topSamples.write(bar, top, topColor)
                gradient.bottomSamples.write(bar, bottom, bottomColor)
                // Keep absent channels as na. Match the renderer, which needs both finite
                // coordinates and both colors. Incomplete gradients must not move the scale.
                val ink = if (!top.isFinite() || !bottom.isFinite() || topColor == null || bottomColor == null) null
                    else topColor.takeIf { it ushr 24 != 0 } ?: bottomColor.takeIf { it ushr 24 != 0 }
                item.samples.write(bar, ink)
            } else item.samples.write(bar, args.color("color"))
        }
    }

    private fun candle(id: Int, args: PineArgs, bar: Int, ohlcBar: Boolean = false) {
        if (args.has("show_last")) candleWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
        val item = candlePlots.getOrPut(id) {
            PineCandlePlot(id, args.text("title", if (ohlcBar) "Bar" else "Candle"), PineCandleSamples(candles.size),
                args.onPrice(), args.displayed(), ohlcBar,
                statusLine = (ohlcBar || args.has("format") || args.has("precision") || args.has("display")) &&
                    PineDisplayFlag.STATUS_LINE in args.display(), valueFormat = args.valueFormat(),
                precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                dataWindow = PineDisplayFlag.DATA_WINDOW in args.display(), editable = args.bool("editable", true))
        }
        if ((!item.displayed && !item.statusLine && !item.dataWindow) || !args.showsBar(bar)) return
        val open = args.number("open"); val high = args.number("high"); val low = args.number("low"); val close = args.number("close")
        if (!open.isFinite() || !high.isFinite() || !low.isFinite() || !close.isFinite()) return
        item.samples.write(bar, open, maxOf(maxOf(open, high), maxOf(low, close)), minOf(minOf(open, high), minOf(low, close)),
            close, args.color("color", PINE_BLUE),
            if (ohlcBar) null else args.color("wickcolor", 0xFF787B86.toInt()),
            if (ohlcBar) null else args.color("bordercolor", 0xFF787B86.toInt()))
    }

    private fun arrow(id: Int, args: PineArgs, bar: Int) {
        if (args.has("show_last")) {
            markWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
            plotWindows[id] = markWindows.getValue(id)
        }
        val display = args.display()
        val onPrice = args.onPrice()
        val offset = args.offset()
        val min = args.integer("minheight", 5, 1, 1_000)
        val max = args.integer("maxheight", 100, min, 1_000)
        if (max < min) args.error("plotarrow 的 maxheight 必须大于或等于 minheight")
        val strength = args.number("series")
        val rising = strength > 0
        val color = if (rising) args.color("colorup", 0xFF26A69A.toInt()) else args.color("colordown", 0xFFEF5350.toInt())
        if (PineDisplayFlag.STATUS_LINE in display || PineDisplayFlag.DATA_WINDOW in display) {
            val values = plots.getOrPut(id) {
                PinePlot(id, args.text("title", "Arrow"), PinePlotSamples(candles.size),
                    PinePlotStyle.LINE, 1f, offset, 0.0, onPrice, displayed = false, dataWindow = PineDisplayFlag.DATA_WINDOW in display,
                    valueFormat = args.valueFormat(), precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                    statusLine = PineDisplayFlag.STATUS_LINE in display)
            }
            if (args.showsBar(bar)) { values.samples.write(bar, strength, color) }
        } else {
            args.valueFormat()
            if (args.has("precision")) args.integer("precision", 0, 0, 16)
        }
        if (PineDisplayFlag.PANE !in display || !args.showsBar(bar) || !strength.isFinite() || strength == 0.0 || color == null) return
        if (marks.size >= MAX_PINE_MARKS) args.error("图形标记超过 $MAX_PINE_MARKS 个，请使用 show_last 或减少标记")
        val target = bar + offset
        val candle = candles.getOrNull(target) ?: candles[bar]
        hasRelativeArrows = true
        marks += PineMark(target, (if (rising) candle.low else candle.high) / priceFactor,
            if (rising) PineLocation.BELOW_BAR else PineLocation.ABOVE_BAR,
            if (rising) PineShape.ARROW_UP else PineShape.ARROW_DOWN, color, "", null, min.toFloat(), onPrice, id,
            PineRelativeArrow(abs(strength), min, max))
        markOrigins += id to bar
    }

    private fun alert(id: Int, args: PineArgs, bar: Int) {
        val item = alerts.getOrPut(id) { PineAlertCondition(args.text("title"), args.text("message"), PineAlertSamples(candles.size)) }
        item.samples.write(bar, args.bool("condition"))
    }

    private fun mark(name: String, id: Int, args: PineArgs, bar: Int) {
        if (args.has("show_last")) markWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
        val onPrice = args.onPrice()
        val offset = args.offset()
        if (args.has("format") || args.has("precision") || args.has("display")) {
            val display = args.display()
            val format = args.valueFormat()
            val precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null
            val dataWindow = PineDisplayFlag.DATA_WINDOW in display
            val statusLine = PineDisplayFlag.STATUS_LINE in display
            if (dataWindow || statusLine) {
                markWindows[id]?.let { plotWindows[id] = it }
                val values = plots.getOrPut(id) {
                    PinePlot(id, args.text("title", if (name == "plotchar") "Character" else "Shape"),
                        PinePlotSamples(candles.size), PinePlotStyle.LINE, 1f, offset,
                        0.0, onPrice, displayed = false, dataWindow = dataWindow, valueFormat = format,
                        precision = precision, statusLine = statusLine)
                }
                if (args.showsBar(bar)) {
                    val sample = when (val value = args["series"]) {
                        is Boolean -> if (value) 1.0 else 0.0
                        else -> args.number("series")
                    }
                    values.samples.write(bar, sample, args.color("color", PINE_BLUE))
                }
            }
        }
        if (!args.displayed() || !args.showsBar(bar)) return
        val target = bar + offset
        val location = args.enum("location", PineLocation.ABOVE_BAR)
        val value = if (location == PineLocation.ABSOLUTE) args.number("series").also { if (!it.isFinite()) return } else {
            if (!pineTruth(args["series"], args.line)) return
            val candle = candles.getOrNull(target)
            when (location) {
                PineLocation.ABOVE_BAR -> candle?.let { it.high / priceFactor } ?: Double.NaN
                PineLocation.BELOW_BAR -> candle?.let { it.low / priceFactor } ?: Double.NaN
                else -> Double.NaN
            }
        }
        val color = args.color("color", PINE_BLUE)
        val isChar = name == "plotchar"
        val shape = if (isChar) PineShape.TEXT else args.enum("style", PineShape.X_CROSS)
        val text = if (isChar) args.text("char", "★").take(2) + args.text("text").let { if (it.isEmpty()) "" else "\n$it" } else args.text("text")
        val textColor = args.color("textcolor", if (isChar) color else PINE_WHITE)
        if (color == null && (textColor == null || text.isEmpty())) return
        if (marks.size >= MAX_PINE_MARKS) args.error("图形标记超过 $MAX_PINE_MARKS 个，请使用 show_last 或减少标记")
        marks += PineMark(target, value, location, shape, color, text.take(MAX_PINE_TEXT), textColor,
            (args.namedSize("size") ?: args.integer("size", 12, 1, 100)).toFloat(), onPrice, id)
        markOrigins += id to bar
    }

    private fun tint(name: String, args: PineArgs, bar: Int) {
        if (!args.displayed() || !args.showsBar(bar)) return
        val target = bar + args.offset()
        if (target !in candles.indices) return
        val color = args.color("color") ?: return
        val buffer = when {
            name == "barcolor" -> barTint ?: PineColorSamples(candles.size).also { barTint = it }
            !overlay && args.onPrice() -> priceTint ?: PineColorSamples(candles.size).also { priceTint = it }
            else -> paneTint ?: PineColorSamples(candles.size).also { paneTint = it }
        }
        // show_last counts source bars, even when offset shifts the colored target.
        val through = if (args.has("show_last")) bar + args.integer("show_last", candles.size, 1, 100_000) else Int.MAX_VALUE
        buffer.write(target, color, through)
    }

    private fun PineArgs.onPrice() = overlay || bool("force_overlay")
    private fun PineArgs.offset() = integer("offset", 0, -MAX_PINE_OFFSET, MAX_PINE_OFFSET)
    private fun PineArgs.showsBar(bar: Int) = bar >= candles.size - integer("show_last", candles.size, 1, 100_000)
    private fun PineArgs.display() = if (has("display")) this["display"] as? PineDisplay ?: error("display 需要显示选项")
        else PineDisplay(PineDisplayFlag.ALL.bits)
    private fun PineArgs.displayed() = PineDisplayFlag.PANE in display()
    private fun PineArgs.valueFormat(): String? {
        val format = text("format", "inherit")
        if (format !in setOf("inherit", "price", "percent", "volume")) error("绘图 format 无效")
        return format.takeUnless { it == "inherit" }
    }
}
