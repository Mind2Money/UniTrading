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
    private val backgrounds = arrayOfNulls<Int>(candles.size)
    private val priceBackgrounds = if (overlay) backgrounds else arrayOfNulls<Int>(candles.size)
    private val barColors = arrayOfNulls<Int>(candles.size)

    /** Copy chart outputs so a speculative realtime bar cannot mutate a committed result. */
    fun checkpoint(nextCandles: List<Candle>): PineVisuals = PineVisuals(overlay, nextCandles, priceFactor).also { copy ->
        for ((id, plot) in plots) {
            val values = plot.values.copyOf(nextCandles.size)
            if (nextCandles.size > plot.values.size) values.fill(Double.NaN, plot.values.size, nextCandles.size)
            copy.plots[id] = plot.copy(values = values, colors = plot.colors.copyOf(nextCandles.size))
        }
        copy.levels.putAll(levels)
        fills.forEach { (id, fill) -> copy.fills[id] = fill.copy(colors = fill.colors.copyOf(nextCandles.size),
            gradient = fill.gradient?.let { gradient -> PineGradient(gradient.top.copyOf(nextCandles.size), gradient.bottom.copyOf(nextCandles.size),
                gradient.topColors.copyOf(nextCandles.size), gradient.bottomColors.copyOf(nextCandles.size)) }) }
        candlePlots.forEach { (id, plot) ->
            fun DoubleArray.resized() = copyOf(nextCandles.size).also { if (nextCandles.size > size) it.fill(Double.NaN, size, nextCandles.size) }
            copy.candlePlots[id] = plot.copy(opens = plot.opens.resized(), highs = plot.highs.resized(), lows = plot.lows.resized(), closes = plot.closes.resized(),
                colors = plot.colors.copyOf(nextCandles.size), wickColors = plot.wickColors.copyOf(nextCandles.size), borderColors = plot.borderColors.copyOf(nextCandles.size))
        }
        alerts.forEach { (id, alert) -> copy.alerts[id] = alert.copy(values = alert.values.copyOf(nextCandles.size)) }
        copy.visualOrder.addAll(visualOrder)
        copy.marks.addAll(marks)
        copy.hasRelativeArrows = hasRelativeArrows
        copy.markOrigins.addAll(markOrigins)
        copy.plotWindows.putAll(plotWindows); copy.candleWindows.putAll(candleWindows)
        copy.fillWindows.putAll(fillWindows); copy.markWindows.putAll(markWindows)
        backgrounds.copyInto(copy.backgrounds, endIndex = minOf(backgrounds.size, nextCandles.size))
        if (!overlay) priceBackgrounds.copyInto(copy.priceBackgrounds, endIndex = minOf(priceBackgrounds.size, nextCandles.size))
        barColors.copyInto(copy.barColors, endIndex = minOf(barColors.size, nextCandles.size))
    }

    fun result(title: String, drawings: List<PineDrawing>): PineResult {
        val filteredPlots = plots.values.map { plot ->
            val cutoff = (candles.size - (plotWindows[plot.id] ?: candles.size)).coerceAtLeast(0)
            if (cutoff == 0) plot else plot.copy(values = plot.values.copyOf().also { it.fill(Double.NaN, 0, cutoff) },
                colors = plot.colors.copyOf().also { it.fill(null, 0, cutoff) })
        }
        val filteredFills = fills.map { (id, fill) ->
            val cutoff = (candles.size - (fillWindows[id] ?: candles.size)).coerceAtLeast(0)
            if (cutoff == 0) fill else fill.copy(colors = fill.colors.copyOf().also { it.fill(null, 0, cutoff) })
        }
        val visibleMarks = marks.filterIndexed { index, _ ->
            val (id, origin) = markOrigins[index]
            origin >= candles.size - (markWindows[id] ?: candles.size)
        }
        val filteredMarks = (if (hasRelativeArrows) sizedArrows(visibleMarks) else visibleMarks).sortedBy { it.index }
        val filteredCandles = candlePlots.values.map { plot ->
            val cutoff = (candles.size - (candleWindows[plot.id] ?: candles.size)).coerceAtLeast(0)
            if (cutoff == 0) plot else plot.copy(
                opens = plot.opens.copyOf().also { it.fill(Double.NaN, 0, cutoff) },
                highs = plot.highs.copyOf().also { it.fill(Double.NaN, 0, cutoff) },
                lows = plot.lows.copyOf().also { it.fill(Double.NaN, 0, cutoff) },
                closes = plot.closes.copyOf().also { it.fill(Double.NaN, 0, cutoff) },
                colors = plot.colors.copyOf().also { it.fill(null, 0, cutoff) },
                wickColors = plot.wickColors.copyOf().also { it.fill(null, 0, cutoff) },
                borderColors = plot.borderColors.copyOf().also { it.fill(null, 0, cutoff) })
        }
        return PineResult(title, overlay, filteredPlots, levels.values.toList(), filteredFills, filteredMarks,
            drawings, backgrounds, barColors, priceBackgrounds, filteredCandles, alerts.values.toList(), visualOrder.toList())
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
            PinePlot(id, args.text("title", "Plot"), DoubleArray(candles.size) { Double.NaN }, arrayOfNulls(candles.size),
                args.enum("style", PinePlotStyle.LINE), args.integer("linewidth", 1, 1, 20).toFloat(), args.offset(),
                args.number("histbase", 0.0), args.onPrice(), args.displayed(), PineDisplayFlag.DATA_WINDOW in args.display(),
                args.stroke("linestyle"), format.takeUnless { it == "inherit" },
                if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                trackPrice = args.bool("trackprice"), join = args.bool("join"), editable = args.bool("editable", true),
                statusLine = PineDisplayFlag.STATUS_LINE in args.display())
        }
        if (args.showsBar(bar)) {
            item.values[bar] = args.number("series")
            item.colors[bar] = args.color("color", PINE_BLUE)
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
        val isGradient = args.has("top_value")
        val item = fills.getOrPut(id) { PineFill(first.id, second.id, arrayOfNulls(candles.size), first.onPrice, id,
            if (isGradient) PineGradient(DoubleArray(candles.size) { Double.NaN }, DoubleArray(candles.size) { Double.NaN },
                arrayOfNulls(candles.size), arrayOfNulls(candles.size)) else null, args.bool("fillgaps")) }
        if (args.displayed() && args.showsBar(bar)) {
            if (isGradient) {
                val gradient = item.gradient!!
                gradient.top[bar] = args.number("top_value"); gradient.bottom[bar] = args.number("bottom_value")
                gradient.topColors[bar] = args.color("top_color"); gradient.bottomColors[bar] = args.color("bottom_color")
                item.colors[bar] = listOfNotNull(gradient.topColors[bar], gradient.bottomColors[bar]).firstOrNull { it ushr 24 != 0 }
            } else item.colors[bar] = args.color("color")
        }
    }

    private fun candle(id: Int, args: PineArgs, bar: Int, ohlcBar: Boolean = false) {
        if (args.has("show_last")) candleWindows[id] = args.integer("show_last", candles.size, 1, 100_000)
        val item = candlePlots.getOrPut(id) {
            fun data() = DoubleArray(candles.size) { Double.NaN }
            PineCandlePlot(id, args.text("title", if (ohlcBar) "Bar" else "Candle"), data(), data(), data(), data(), arrayOfNulls(candles.size),
                arrayOfNulls(candles.size), arrayOfNulls(candles.size), args.onPrice(), args.displayed(), ohlcBar,
                statusLine = (ohlcBar || args.has("format") || args.has("precision") || args.has("display")) &&
                    PineDisplayFlag.STATUS_LINE in args.display(), valueFormat = args.valueFormat(),
                precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                dataWindow = PineDisplayFlag.DATA_WINDOW in args.display(), editable = args.bool("editable", true))
        }
        if ((!item.displayed && !item.statusLine && !item.dataWindow) || !args.showsBar(bar)) return
        val open = args.number("open"); val high = args.number("high"); val low = args.number("low"); val close = args.number("close")
        if (listOf(open, high, low, close).any { !it.isFinite() }) return
        item.opens[bar] = open; item.closes[bar] = close
        item.highs[bar] = maxOf(open, high, low, close); item.lows[bar] = minOf(open, high, low, close)
        item.colors[bar] = args.color("color", PINE_BLUE)
        if (!ohlcBar) {
            item.wickColors[bar] = args.color("wickcolor", 0xFF787B86.toInt())
            item.borderColors[bar] = args.color("bordercolor", 0xFF787B86.toInt())
        }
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
                PinePlot(id, args.text("title", "Arrow"), DoubleArray(candles.size) { Double.NaN }, arrayOfNulls(candles.size),
                    PinePlotStyle.LINE, 1f, offset, 0.0, onPrice, displayed = false, dataWindow = PineDisplayFlag.DATA_WINDOW in display,
                    valueFormat = args.valueFormat(), precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null,
                    statusLine = PineDisplayFlag.STATUS_LINE in display)
            }
            if (args.showsBar(bar)) { values.values[bar] = strength; values.colors[bar] = color }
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
        val item = alerts.getOrPut(id) { PineAlertCondition(args.text("title"), args.text("message"), BooleanArray(candles.size)) }
        item.values[bar] = args.bool("condition")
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
                        DoubleArray(candles.size) { Double.NaN }, arrayOfNulls(candles.size), PinePlotStyle.LINE, 1f, offset,
                        0.0, onPrice, displayed = false, dataWindow = dataWindow, valueFormat = format,
                        precision = precision, statusLine = statusLine)
                }
                if (args.showsBar(bar)) {
                    values.values[bar] = when (val value = args["series"]) {
                        is Boolean -> if (value) 1.0 else 0.0
                        else -> args.number("series")
                    }
                    values.colors[bar] = args.color("color", PINE_BLUE)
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
            name == "barcolor" -> barColors
            args.onPrice() -> priceBackgrounds
            else -> backgrounds
        }
        buffer[target] = color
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
