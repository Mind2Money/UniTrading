package com.unitrading.chart.pine

internal const val DEFAULT_PINE_SOURCE = """//@version=6
indicator("布林带", overlay=true)
length = 20
basis = ta.sma(close, length)
deviation = 2 * ta.stdev(close, length)
plot(basis, "中轨", color=color.orange)
plot(basis + deviation, "上轨", color=color.blue)
plot(basis - deviation, "下轨", color=color.blue)"""

internal const val MAX_PINE_BARS = 5_000
internal const val MAX_PINE_EXTENDED_BARS = 20_000
internal const val MAX_PINE_HISTORY = 5_000
internal const val PINE_BLUE = 0xFF2196F3.toInt()
internal const val PINE_WHITE = 0xFFFFFFFF.toInt()
private const val MAX_PINE_VARIABLES = 1_024
private val marketColumns = setOf("open", "high", "low", "close", "volume", "time", "time_close")
internal const val MAX_PINE_VISUAL_CALLS = 64
internal const val MAX_PINE_TEXT = 512
internal const val MAX_PINE_STRING = 4_096

internal class PineSignature(
    val required: Int, val fixedParameters: List<String>, val unsupported: Set<String> = emptySet(),
    val positionalVararg: String? = null, val namedVararg: String? = null, val varargLimit: Int = 0,
    requiredNames: List<String>? = null,
) {
    val parameters = if (namedVararg == null) fixedParameters
        else fixedParameters + List(varargLimit) { "$namedVararg$it" }
    // A required argument can follow an optional one. Positional arguments still
    // bind in declaration order, so omitting a middle slot needs a named argument.
    val requiredNames = requiredNames ?: parameters.take(required)
}
private fun visual(required: Int, parameters: String, unsupported: String = "") =
    PineSignature(required, parameters.split(' '), unsupported.split(' ').filter(String::isNotEmpty).toSet())

internal enum class PineDisplayFlag(val bits: Int) {
    NONE(0), PANE(1), DATA_WINDOW(2), STATUS_LINE(4), PRICE_SCALE(8), PINE_SCREENER(16), ALL(31)
}
internal data class PineDisplay(val bits: Int) {
    operator fun contains(flag: PineDisplayFlag) = bits and flag.bits != 0
}
internal data class PineTextFormatting(val bits: Int)

internal enum class PineOrder { ASCENDING, DESCENDING }
internal enum class PineBarMerge { GAPS_ON, GAPS_OFF, LOOKAHEAD_ON, LOOKAHEAD_OFF }

private val pineCurrencyCodes = """
    AED ARS AUD BDT BHD BRL BTC CAD CHF CLP CNY COP CZK DKK EGP ETH EUR GBP HKD HUF IDR ILS INR ISK
    JPY KES KRW KWD LKR MAD MXN MYR NGN NOK NONE NZD PEN PHP PKR PLN QAR RON RSD RUB SAR SEK SGD THB
    TND TRY TWD USD USDT VES VND ZAR
""".trimIndent().split(Regex("""\s+"""))

internal val pineConstants: Map<String, Any> = buildMap {
    for (code in pineCurrencyCodes) put("currency.$code", code)
    for (scale in PinePriceScale.entries) if (scale != PinePriceScale.DEFAULT) put("scale.${scale.name.lowercase()}", scale)
    put("runtime.calculation.mode.chart", "chart")
    put("runtime.calculation.mode.alert", "alert")
    put("session.regular", "regular")
    put("session.extended", "extended")
    mapOf(
        "aqua" to 0x00BCD4, "black" to 0x363A45, "blue" to (PINE_BLUE and 0xFFFFFF), "fuchsia" to 0xE040FB,
        "gray" to 0x787B86, "green" to 0x4CAF50, "lime" to 0x00E676, "maroon" to 0x880E4F,
        "navy" to 0x311B92, "olive" to 0x808000, "orange" to 0xFF9800, "purple" to 0x9C27B0,
        "red" to 0xF23645, "silver" to 0xB2B5BE, "teal" to 0x089981, "white" to 0xFFFFFF, "yellow" to 0xFDD835,
    ).forEach { (name, rgb) -> put("color.$name", PineColor(rgb or 0xFF000000.toInt())) }
    PineStroke.entries.forEach {
        val style = "style_${it.name.lowercase()}"
        put("line.$style", it.name.lowercase()); put("hline.$style", it)
        put("plot.linestyle_${it.name.lowercase()}", it)
    }
    for (arrows in PineLineArrows.entries) if (arrows != PineLineArrows.NONE) {
        val style = "arrow_" + arrows.name.lowercase()
        put("line.style_$style", style)
    }
    put("text.wrap_none", "none")
    put("text.wrap_auto", "auto")
    put("text.format_none", PineTextFormatting(0))
    put("text.format_bold", PineTextFormatting(1))
    put("text.format_italic", PineTextFormatting(2))
    put("font.family_default", "default")
    put("font.family_monospace", "monospace")
    PineExtend.entries.forEach { put("extend.${it.name.lowercase()}", it) }
    PineXloc.entries.forEach { put("xloc.${it.name.lowercase()}", it) }
    pineWeekdays.forEachIndexed { index, name -> put("dayofweek.$name", (index + 1).toDouble()) }
    put("aggressor.buy", 1.0)
    put("aggressor.sell", 2.0)
    PineDisplayFlag.entries.forEach { put("display.${it.name.lowercase()}", PineDisplay(it.bits)) }
    PineTablePosition.entries.forEach { put("position.${it.name.lowercase()}", it.name.lowercase()) }
    PineTextVertical.entries.forEach { put("text.align_${it.name.lowercase()}", it.name.lowercase()) }
    put("yloc.price", PineLocation.ABSOLUTE)
    put("yloc.abovebar", PineLocation.ABOVE_BAR)
    put("yloc.belowbar", PineLocation.BELOW_BAR)
    PineLocation.entries.forEach { put("location.${it.name.lowercase().replace("_", "")}", it) }
    PinePlotStyle.entries.forEach { put("plot.style_${it.pineName}", it) }
    put("math.pi", kotlin.math.PI)
    put("math.e", kotlin.math.E)
    put("math.phi", 1.618033988749895)
    put("math.rphi", 0.6180339887498948)
    put("order.ascending", PineOrder.ASCENDING)
    put("order.descending", PineOrder.DESCENDING)
    put("barmerge.gaps_on", PineBarMerge.GAPS_ON)
    put("barmerge.gaps_off", PineBarMerge.GAPS_OFF)
    put("barmerge.lookahead_on", PineBarMerge.LOOKAHEAD_ON)
    put("barmerge.lookahead_off", PineBarMerge.LOOKAHEAD_OFF)
    for (name in pineSizeOptions.keys) put("size.$name", name)
    mapOf(
        "circle" to PineShape.CIRCLE, "triangleup" to PineShape.TRIANGLE_UP, "triangledown" to PineShape.TRIANGLE_DOWN,
        "arrowup" to PineShape.ARROW_UP, "arrowdown" to PineShape.ARROW_DOWN, "cross" to PineShape.CROSS,
        "xcross" to PineShape.X_CROSS, "diamond" to PineShape.DIAMOND, "square" to PineShape.SQUARE,
        "labelup" to PineShape.LABEL_UP, "labeldown" to PineShape.LABEL_DOWN, "flag" to PineShape.FLAG,
    ).forEach { (name, shape) -> put("shape.$name", shape) }
    for (style in pineLabelStyles.keys) put("label.style_$style", style)
    PineTextAlign.entries.forEach { put("text.align_${it.name.lowercase()}", it.name.lowercase()) }
    put("format.mintick", "mintick")
    put("format.percent", "percent")
    put("format.volume", "volume")
    put("format.price", "price")
    put("format.inherit", "inherit")
    for (option in listOf("on", "off", "inherit", "default")) put("settlement_as_close.$option", option)
    for (option in listOf("on", "off", "inherit")) put("backadjustment.$option", option)
    for (option in listOf("none", "splits", "dividends")) put("adjustment.$option", option)
    for (name in listOf("freq_once_per_bar", "freq_once_per_bar_close", "freq_all")) put("alert.$name", name)
    for (field in listOf("earnings.actual", "earnings.estimate", "earnings.standardized",
        "dividends.gross", "dividends.net", "splits.denominator", "splits.numerator"))
        put(field, field)
}

internal val pineTaVariables = setOf("ta.accdist", "ta.iii", "ta.nvi", "ta.obv", "ta.pvi", "ta.pvt",
    "ta.tr", "ta.vwap", "ta.wad", "ta.wvad")

internal val pineQuoteNames = setOf("bid", "ask", "aggressor_side")

internal val pineNumericMarketNames = setOf(
    "open", "high", "low", "close", "volume", "time", "time_close", "time_tradingday", "timenow", "hl2", "hlc3", "ohlc4", "hlcc4", "bar_index", "last_bar_index",
    "last_bar_time", "syminfo.mintick", "timeframe.multiplier",
    "syminfo.pointvalue", "syminfo.mincontract", "syminfo.minmove", "syminfo.pricescale",
) + pineDateFields + pineTaVariables + pineChartViewportNames + pineQuoteNames + pineMetadataNumbers.keys

internal val pineSeriesBooleanMarkets = setOf(
    "barstate.isfirst", "barstate.islast", "barstate.isnew", "barstate.ishistory", "barstate.isrealtime", "barstate.isconfirmed",
    "barstate.islastconfirmedhistory",
    "session.ismarket", "session.ispremarket", "session.ispostmarket",
    "session.isfirstbar", "session.islastbar", "session.isfirstbar_regular", "session.islastbar_regular",
)
internal val pineSimpleBooleanMarkets = setOf(
    "timeframe.isticks", "timeframe.isseconds", "timeframe.isminutes", "timeframe.isintraday",
    "timeframe.isdaily", "timeframe.isweekly", "timeframe.ismonthly", "timeframe.isdwm",
) + pineChartTypeNames

internal val pineSimpleStringMarkets = setOf(
    "runtime.calculation.mode",
    "syminfo.ticker", "syminfo.tickerid", "syminfo.currency", "syminfo.timezone",
    "syminfo.main_tickerid", "syminfo.root", "syminfo.prefix", "syminfo.type", "syminfo.session",
    "timeframe.period", "timeframe.main_period", "syminfo.description", "syminfo.current_contract", "syminfo.volumetype",
    "syminfo.basecurrency", "syminfo.country",
) + pineMetadataStrings
internal val pineMarketNames = pineNumericMarketNames + pineSeriesBooleanMarkets + pineSimpleBooleanMarkets +
    pineSimpleStringMarkets + setOf("chart.fg_color", "chart.bg_color", "syminfo.expiration_date")

internal val indicatorSignature = visual(1,
    "title shorttitle overlay format precision scale max_bars_back timeframe timeframe_gaps explicit_plot_zorder max_lines_count max_labels_count max_boxes_count calc_bars_count max_polylines_count dynamic_requests behind_chart")

internal val pineRequestSignatures = mapOf(
    "request.seed" to visual(3, "source symbol expression ignore_invalid_symbol calc_bars_count"),
    "request.security" to visual(3, "symbol timeframe expression gaps lookahead ignore_invalid_symbol currency calc_bars_count"),
    "request.security_lower_tf" to visual(3, "symbol timeframe expression ignore_invalid_symbol currency ignore_invalid_timeframe calc_bars_count"),
)

internal val visualSignatures = mapOf(
    "plot" to visual(1, "series title color linewidth style trackprice histbase offset join editable show_last display format precision force_overlay linestyle"),
    "hline" to visual(1, "price title color linestyle linewidth editable display"),
    "fill" to visual(2, "plot1 plot2 color title editable show_last fillgaps display"),
    "plotcandle" to visual(4, "open high low close title color wickcolor editable show_last bordercolor display format precision force_overlay"),
    "plotbar" to visual(4, "open high low close title color editable show_last display format precision force_overlay"),
    "plotarrow" to visual(1, "series title colorup colordown offset minheight maxheight editable show_last display format precision force_overlay"),
    "alertcondition" to visual(1, "condition title message"),
    "plotshape" to visual(1, "series title style location color offset text textcolor editable size show_last display format precision force_overlay"),
    "plotchar" to visual(1, "series title char location color offset text textcolor editable size show_last display format precision force_overlay"),
    "bgcolor" to visual(1, "color offset editable show_last title display force_overlay"),
    "barcolor" to visual(1, "color offset editable show_last title display"),
)

internal val pineInputSignatures = mapOf(
    "input" to pineSignature(1, "defval", "title", "tooltip", "inline", "group", "display", "active"),
    "input.int" to pineSignature(1, "defval", "title", "minval", "maxval", "step", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.float" to pineSignature(1, "defval", "title", "minval", "maxval", "step", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.bool" to pineSignature(1, "defval", "title", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.string" to pineSignature(1, "defval", "title", "options", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.symbol" to pineSignature(1, "defval", "title", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.session" to pineSignature(1, "defval", "title", "options", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.timeframe" to visual(1, "defval title options tooltip inline group confirm display active"),
    "input.text_area" to pineSignature(1, "defval", "title", "tooltip", "group", "confirm", "display", "active"),
    "input.color" to pineSignature(1, "defval", "title", "tooltip", "inline", "group", "confirm", "display", "active"),
    "input.source" to pineSignature(1, "defval", "title", "tooltip", "inline", "group", "display", "active", "confirm"),
    "input.time" to visual(1, "defval title tooltip inline group confirm display active"),
    "input.price" to visual(1, "defval title tooltip inline group confirm display active"),
    "input.enum" to pineSignature(1, "defval", "title", "options", "tooltip", "inline", "group", "confirm", "display", "active"),
)

internal val numericInputOptionsSignature = pineSignature(1, "defval", "title", "options", "tooltip", "inline", "group", "confirm", "display", "active")
internal val pineHlineFillSignature = visual(2, "hline1 hline2 color title editable fillgaps display")
internal val pineGradientFillSignature = visual(2, "plot1 plot2 top_value bottom_value top_color bottom_color title display fillgaps editable")
internal val pineFillSignatures = listOf(visualSignatures.getValue("fill"), pineHlineFillSignature, pineGradientFillSignature)
internal val pineGenericArraySignature = pineSignature(0, "size", "initial_value")
internal val pineGenericMapSignature = pineSignature(0)
internal val pineGenericMatrixSignature = pineSignature(0, "rows", "columns", "initial_value")
internal val pineArrayGetMatrixSignature = pineSignature(3, "id", "index", "column")
internal val pineArraySetMatrixSignature = pineSignature(4, "id", "index", "column", "value")

internal data class PineScript(
    val program: PineProgram,
    val title: String,
    val overlay: Boolean,
    val lineLimit: Int,
    val labelLimit: Int,
    val boxLimit: Int,
    val polylineLimit: Int,
    val arguments: Map<Int, List<String>>,
    val booleanIfLines: Set<Int>,
    val inputs: List<PineInputSpec>,
    val callBindings: Map<String, PineResolvedCall>,
    val booleanFunctions: Set<String>,
    val arrayConstructTypes: Map<String, String>,
    val enumValues: Map<String, PineEnumValue>,
    val userTypes: Map<String, PineStmt.TypeDef>,
    val booleanConditionalSites: Set<String>,
    val booleanCallSites: Set<String>,
    val securityTypes: Map<String, PineSecurityType>,
    val valueFormat: String,
    val precision: Int?,
    val explicitPlotZorder: Boolean,
    val behindChart: Boolean?,
    val usesMatrixRows: Boolean,
    val usesFootprint: Boolean,
    val usesWallClock: Boolean = false,
    val temporaryArrayCalls: Set<Int> = emptySet(),
    val declaredTimeframe: PineResolution? = null,
    val timeframeGaps: Boolean = true,
    val usesRequestBarLimit: Boolean = false,
    val declarationCount: Int = 0,
    val calculatedBars: Int = 0,
    val securityCaptures: Map<String, PineSecurityCapturePlan> = emptyMap(),
    val integerHistoryOffsets: Set<String> = emptySet(),
    val integerPlotOffsets: Set<String> = emptySet(),
    val tupleTypes: Map<String, PineSecurityType.Tuple> = emptyMap(),
    val numericVariables: Map<String, Set<String>> = emptyMap(),
    val localHistoryVariables: Map<String, Set<String>> = emptyMap(),
    val dynamicRequests: Boolean = true,
    val staticRequestCaptures: Map<String, PineSecurityCapturePlan> = emptyMap(),
    val taCalls: Map<String, PineTaCallOptions> = emptyMap(),
    val usesChartViewport: Boolean = false,
    val usesChartType: Boolean = false,
    val priceScale: PinePriceScale = PinePriceScale.DEFAULT,
    val referenceLookbacks: Map<String, Int> = emptyMap(),
    val alertConditions: List<Pair<String, String>> = emptyList(),
    val styleCalls: List<PineExpr.Call> = emptyList(),
    val usesIntrabarContext: Boolean = false,
) {
    val hasManyDeclarations get() = declarationCount > 512
    fun chartContext(context: PineChartContext): PineChartContext {
        if (usesChartType && usesChartViewport) return context
        return PineChartContext(
            type = if (usesChartType) context.type else PineChartType.STANDARD,
            leftTime = context.leftTime.takeIf { usesChartViewport },
            rightTime = context.rightTime.takeIf { usesChartViewport },
        )
    }
}

internal suspend fun pineScriptError(source: String, overrides: Map<String, String> = emptyMap(),
    libraries: Map<String, String> = emptyMap()): String? = try {
    pineInputError(pineCompileCache.compile(source, libraries), overrides)
} catch (error: PineException) {
    error.message
}

internal fun compilePine(source: String, libraries: Map<String, String> = emptyMap()): PineScript =
    compilePine(source, libraries, null)

internal fun compilePine(
    source: String, libraries: Map<String, String>, observeCallType: ((PineCallType) -> Unit)?,
): PineScript {
    return compilePineProgram(parsePine(source, libraries), observeCallType)
}

/** Run the same semantic checks and rebuild all derived bindings for both entry points. */
internal fun compilePineProgram(
    program: PineProgram, observeCallType: ((PineCallType) -> Unit)? = null,
): PineScript {
    return try { PineCompiler(program, observeCallType).compile() } catch (error: PineException) { throw program.locate(error) }
}

private class PineCompiler(
    private val program: PineProgram,
    private val observeCallType: ((PineCallType) -> Unit)?,
) {
    private val arguments = mutableMapOf<Int, List<String>>()
    private val alertConditions = mutableListOf<Pair<String, String>>()
    private val styleCalls = mutableListOf<PineExpr.Call>()
    private var variables = 0
    private var visuals = 0
    private val booleanIfLines = mutableSetOf<Int>()
    private val inputs = mutableListOf<PineInputSpec>()
    private val userFunctions = linkedMapOf<String, MutableList<PineStmt.Function>>()
    private val functionCandidates = mutableMapOf<Int, List<PineStmt.Function>>()
    private val userMethods = mutableMapOf<String, MutableList<PineStmt.Function>>()
    private val booleanFunctions = mutableSetOf<String>()
    private val enumValues = linkedMapOf<String, PineEnumValue>()
    private val userTypes = linkedMapOf<String, PineStmt.TypeDef>()
    private val globalConstants = mutableMapOf<String, Any?>()
    private val temporaryArrayCalls = mutableSetOf<Int>()
    // Also count writes and nested scopes. A shadowed name can only keep an extra feed alive.
    private val referencedNames = mutableSetOf<String>()
    private val referenceLookbacks = mutableMapOf<String, Int>()
    private val customMethodNames = program.statements.filterIsInstance<PineStmt.Function>()
        .filter { it.isMethod }.map { it.methodName }.toSet()
    private var declaringType: String? = null
    private var loopDepth = 0
    private lateinit var indicator: PineExpr.Call

    fun compile(): PineScript {
        val indicatorIndex = program.statements.indexOfFirst {
            ((it as? PineStmt.Evaluate)?.expression as? PineExpr.Call)?.let { call ->
                !call.isMethod && call.name == "indicator"
            } == true
        }
        val first = program.statements.getOrNull(indicatorIndex)?.let { (it as? PineStmt.Evaluate)?.expression as? PineExpr.Call }
        if (first?.name != "indicator") {
            throw PineException("脚本必须以 indicator(…) 开始；不支持 strategy(…) 或下单", program.statements.firstOrNull()?.line ?: 1)
        }
        indicator = first
        block(program.statements, Scope(null))
        val values = arguments.getValue(first.id).zip(first.arguments.map { constant(it.value) }).toMap()
        val args = PineArgs(first.line, values)
        val dynamicRequests = args.bool("dynamic_requests", program.version >= 6)
        val typeAnalysis = PineTypeChecker(program, arguments, functionCandidates, userMethods, enumValues, userTypes,
            dynamicRequests, observeCallType).check()
        val title = args.text("title").trim()
        if (title.isEmpty()) args.error("指标名称不能为空")
        args.integer("max_bars_back", MAX_PINE_HISTORY, 0, MAX_PINE_HISTORY)
        val timeframeText = args.text("timeframe")
        val declaredTimeframe = if (timeframeText.isEmpty()) null else
            pineParseResolution(timeframeText) ?: args.error("indicator 的 timeframe 无效：$timeframeText")
        if (args.has("timeframe_gaps") && !args.has("timeframe")) args.error("timeframe_gaps 需要同时声明 timeframe")
        val timeframeGaps = args.bool("timeframe_gaps", true)
        if (declaredTimeframe != null) typeAnalysis.drawingLine?.let {
            throw PineException("使用绘图对象的指标不能声明非空 timeframe，请在图表周期绘图并用 request.security 读取数据", it)
        }
        val valueFormat = args.text("format", "inherit")
        if (valueFormat !in setOf("inherit", "price", "percent", "volume")) args.error("indicator 的 format 无效")
        val precision = if (args.has("precision")) args.integer("precision", 0, 0, 16) else null
        val overlay = args.bool("overlay")
        val priceScale = if (args.has("scale")) args["scale"] as? PinePriceScale
            ?: args.error("scale 需要 scale.left、scale.right 或 scale.none") else PinePriceScale.DEFAULT
        if (priceScale == PinePriceScale.NONE && !overlay) args.error("scale.none 需要 overlay=true")
        if (overlay && priceScale in setOf(PinePriceScale.LEFT, PinePriceScale.RIGHT))
            args.error("主图暂不支持为同一窗格的指标增加独立价格轴，请使用 scale.none 或单独窗格")
        val explicitPlotZorder = args.bool("explicit_plot_zorder")
        val behindChart = args.bool("behind_chart", true)
        val calculatedBars = args.integer("calc_bars_count", 0, 0, Int.MAX_VALUE)
        if (calculatedBars > 0) {
            inputs.add(PineInputSpec(PINE_CALCULATED_BARS_INPUT, first.id, pineCalculationTitle, PineInputKind.INT,
                calculatedBars.toString(), min = 0.0, max = Int.MAX_VALUE.toDouble(), step = 1.0, line = first.line,
                tooltip = pineCalculationHelp, group = "Calculation"))
        }
        // Uncalled library exports must not invalidate replay checkpoints.
        val linked = if (program.libraryLocations.isEmpty()) program else program.copy(
            usesWallClock = typeAnalysis.usesWallClock, usesRightEdge = typeAnalysis.usesRightEdge)
        // Validate the entire source first, retaining original call IDs, source locations and inputs.
        val executable = if (linked.statements.none { it is PineStmt.TupleDeclare }) linked else
            linked.copy(statements = linked.statements.filterNot(::unusedMarketTuple))
        return PineScript(executable, args.text("shorttitle").trim().ifEmpty { title }.take(96), overlay,
            args.integer("max_lines_count", 50, 1, 500), args.integer("max_labels_count", 50, 1, 500),
            args.integer("max_boxes_count", 50, 1, 500), args.integer("max_polylines_count", 50, 1, 100),
            arguments.toMap(), booleanIfLines.toSet(), inputs.toList(),
            typeAnalysis.callBindings, booleanFunctions.toSet(), typeAnalysis.arrayTypes, enumValues.toMap(), userTypes.toMap(),
            typeAnalysis.booleanConditionals, typeAnalysis.booleanCalls, typeAnalysis.securityTypes,
            valueFormat, precision, explicitPlotZorder, behindChart, typeAnalysis.usesMatrixRows, typeAnalysis.usesFootprint, executable.usesWallClock,
            temporaryArrayCalls.toSet(), declaredTimeframe, timeframeGaps, typeAnalysis.usesRequestBarLimit,
            maxOf(variables, typeAnalysis.runtimeVariables), calculatedBars,
            securityCaptures = typeAnalysis.securityCaptures, integerHistoryOffsets = typeAnalysis.integerHistoryOffsets,
            integerPlotOffsets = typeAnalysis.integerPlotOffsets, tupleTypes = typeAnalysis.tupleTypes,
            numericVariables = typeAnalysis.numericVariables, localHistoryVariables = typeAnalysis.localHistoryVariables,
            dynamicRequests = dynamicRequests, staticRequestCaptures = typeAnalysis.staticRequestCaptures,
            taCalls = typeAnalysis.taCalls, usesChartViewport = typeAnalysis.usesChartViewport,
            usesChartType = typeAnalysis.usesChartType, priceScale = priceScale,
            referenceLookbacks = referenceLookbacks.toMap(), alertConditions = alertConditions.toList(), styleCalls = styleCalls.toList(),
            usesIntrabarContext = typeAnalysis.usesIntrabarContext)
    }

    /** Only direct, top-level reads of market columns. Never drop computations, nested requests,
     * input definitions or functions, even when their return values look unused. */
    private fun unusedMarketTuple(statement: PineStmt): Boolean {
        if (statement !is PineStmt.TupleDeclare || statement.names.any { it in referencedNames }) return false
        val call = statement.initializer as? PineExpr.Call ?: return false
        if (!call.request || call.name != "request.security") return false
        val names = arguments.getValue(call.id)
        return call.arguments.withIndex().all { (index, arg) ->
            val expr = arg.value
            if (names[index] == "expression") {
                expr is PineExpr.Tuple && expr.values.size == statement.names.size && expr.values.all {
                    it is PineExpr.Name && it.isMarket && it.path in marketColumns
                }
            } else expr is PineExpr.Literal || expr is PineExpr.Name
        }
    }

    private class Scope(val parent: Scope?, val inFunction: Boolean = parent?.inFunction ?: false) {
        val locals = mutableSetOf<String>()
        val booleans = mutableSetOf<String>()
        val readOnly = mutableSetOf<String>()
        val series = mutableSetOf<String>()
        val arrayCalls = mutableMapOf<String, Int>()
        fun contains(name: String): Boolean = name in locals || parent?.contains(name) == true
        fun arrayCall(name: String): Int? = if (name in locals) arrayCalls[name] else parent?.arrayCall(name)
        fun isBoolean(name: String): Boolean = if (name in locals) name in booleans else parent?.isBoolean(name) == true
        fun isSeries(name: String): Boolean = if (name in locals) name in series else parent?.isSeries(name) == true
        fun canAssign(name: String): Boolean {
            var owner: Scope? = this
            while (owner != null) {
                if (name in owner.locals) return name !in owner.readOnly && !(inFunction && !owner.inFunction)
                owner = owner.parent
            }
            return false
        }
    }

    private fun declare(name: String, line: Int, scope: Scope) {
        if ((name in pineMarketNames && name !in pineQuoteNames) ||
            name in pineConstants || name == "na" || !scope.locals.add(name)) {
            throw PineException("不能重复或重新声明 $name", line)
        }
        countVariable(line)
    }

    private fun countVariable(line: Int) {
        if (++variables > MAX_PINE_VARIABLES) throw PineException("变量与历史表达式合计最多 $MAX_PINE_VARIABLES 个", line)
    }

    private fun block(statements: List<PineStmt>, scope: Scope) {
        statements.forEachIndexed { index, statement ->
            when (statement) {
                is PineStmt.Declare -> {
                    if (statement.declaredType == "bool" && statement.initializer.isConditionalValue())
                        booleanIfLines.add(statement.initializer.line)
                    expression(statement.initializer, scope)
                    registerInputs(statement.name, statement.initializer)
                    val boolean = statement.declaredType == "bool" || isBoolean(statement.initializer, scope)
                    declare(statement.name, statement.line, scope)
                    val array = statement.initializer as? PineExpr.Call
                    // The result of a block is its last statement, which can return the array to its caller.
                    if (!statement.persistent && index < statements.lastIndex && array != null && !array.isMethod &&
                        (array.name == "array.from" || scope.inFunction && array.name == "str.split")) {
                        scope.arrayCalls[statement.name] = array.id
                        temporaryArrayCalls.add(array.id)
                    }
                    val reference = statement.declaredType?.let { isPineReferenceType(it, userTypes) } == true
                    val constantValue = if (reference) DynamicInput else staticInput(statement.initializer)
                    if (statement.qualifier == "const") scope.readOnly.add(statement.name)
                    if (scope.parent == null && constantValue !== DynamicInput) {
                        globalConstants[statement.name] = constantValue
                        constants.rememberType(statement)
                    }
                    if (boolean) scope.booleans.add(statement.name)
                    if (statement.qualifier == "series" || isSeries(statement.initializer, scope)) scope.series.add(statement.name)
                }
                is PineStmt.Assign -> {
                    referencedNames.add(statement.name)
                    scope.arrayCall(statement.name)?.let(temporaryArrayCalls::remove)
                    if (!scope.contains(statement.name)) throw PineException("未声明变量 ${statement.name}", statement.line)
                    if (!scope.canAssign(statement.name)) throw PineException("不能重新赋值常量、函数参数或函数中的全局变量 ${statement.name}", statement.line)
                    if (scope.isBoolean(statement.name) && statement.value.isConditionalValue())
                        booleanIfLines.add(statement.value.line)
                    expression(statement.value, scope)
                }
                is PineStmt.FieldAssign -> {
                    referencedNames.add(statement.path.substringBefore('.'))
                    scope.arrayCall(statement.path.substringBefore('.'))?.let(temporaryArrayCalls::remove)
                    if (!scope.contains(statement.path.substringBefore('.'))) throw PineException("未声明对象 ${statement.path.substringBefore('.')}", statement.line)
                    expression(statement.value, scope)
                }
                is PineStmt.Evaluate -> expression(statement.expression, scope)
                is PineStmt.TupleDeclare -> {
                    expression(statement.initializer, scope)
                    for (name in statement.names) if (name != "_") { declare(name, statement.line, scope); scope.series.add(name) }
                }
                is PineStmt.Function -> function(statement, scope)
                is PineStmt.Enum -> {
                    if (scope.parent != null || statement.name in scope.locals || statement.name in setOf("array", "math", "ta", "str", "input", "color", "syminfo", "timeframe", "chart"))
                        throw PineException("枚举名称重复或与内置类型冲突：${statement.name}", statement.line)
                    scope.locals.add(statement.name)
                    for (member in statement.members) enumValues["${statement.name}.${member.name}"] = PineEnumValue(statement.name, member.name, member.title)
                }
                is PineStmt.TypeDef -> {
                    if (scope.parent != null || statement.name in scope.locals) throw PineException("自定义类型名称重复：${statement.name}", statement.line)
                    scope.locals.add(statement.name)
                    userTypes[statement.name] = statement
                    val previous = declaringType
                    declaringType = statement.name
                    try { statement.fields.forEach { it.default?.let { value -> expression(value, scope) } } }
                    finally { declaringType = previous }
                }
                is PineStmt.If -> conditional(statement, scope)
                is PineStmt.Switch -> conditional(statement, scope)
                is PineStmt.Once -> {
                    statement.condition?.let { expression(it, scope) }
                    block(statement.body, Scope(scope))
                }
                is PineStmt.For -> {
                    expression(statement.from, scope)
                    expression(statement.to, scope)
                    statement.step?.let { expression(it, scope) }
                    val body = Scope(scope)
                    declare(statement.variable, statement.line, body)
                    body.series.add(statement.variable)
                    insideLoop { block(statement.body, body) }
                }
                is PineStmt.ForEach -> {
                    expression(statement.collection, scope)
                    val body = Scope(scope)
                    declare(statement.variable, statement.line, body)
                    statement.indexVariable?.takeIf { it != "_" }?.let { declare(it, statement.line, body); body.series.add(it) }
                    insideLoop { block(statement.body, body) }
                }
                is PineStmt.While -> { expression(statement.condition, scope); insideLoop { block(statement.body, Scope(scope)) } }
                is PineStmt.Break, is PineStmt.Continue -> if (loopDepth == 0) throw PineException("break/continue 只能用于循环", statement.line)
            }
        }
    }

    private inline fun insideLoop(body: () -> Unit) {
        loopDepth++
        try { body() } finally { loopDepth-- }
    }

    private fun function(statement: PineStmt.Function, scope: Scope) {
        if (scope.parent != null || !statement.isMethod && (statement.name in pineFunctionSignatures ||
                statement.name in pineInputSignatures || statement.name in visualSignatures || statement.name == "indicator")) {
            throw PineException("函数 ${statement.name} 重复或不在顶层", statement.line)
        }
        if (statement.parameters.size > 32) throw PineException("函数参数最多 32 个", statement.line)
        val local = Scope(scope, inFunction = true)
        var optional = false
        for (parameter in statement.parameters) {
            if (parameter.default != null) {
                optional = true
                expression(parameter.default, scope)
                if (staticInput(parameter.default) === DynamicInput &&
                    (parameter.default as? PineExpr.Name)?.isMarket != true)
                    throw PineException("函数默认参数须为常量或内置序列", parameter.line)
            } else if (optional) throw PineException("必填参数须在默认参数之前", parameter.line)
            declare(parameter.name, parameter.line, local)
            local.readOnly.add(parameter.name)
            if (parameter.type == "bool") local.booleans.add(parameter.name)
            if (parameter.qualifier != "simple") local.series.add(parameter.name)
        }
        val overloads = if (statement.isMethod) userMethods.getOrPut(statement.methodName) { mutableListOf() }
            else userFunctions.getOrPut(statement.name) { mutableListOf() }
        fun requiredTypes(fn: PineStmt.Function) = fn.parameters.takeWhile { it.default == null }
            .map { it.type to (it.qualifier ?: "series".takeIf { _ -> it.type != null }) }
        val required = requiredTypes(statement)
        if (overloads.any { it.library == statement.library && requiredTypes(it) == required })
            throw PineException("函数 ${statement.name} 的必填参数类型重复", statement.line)
        overloads.add(statement)
        if (statement.isMethod && statement.library != null)
            userFunctions.getOrPut(statement.name) { mutableListOf() }.add(statement)
        block(statement.body, local)
        if (!statement.isMethod && returnsBoolean(statement.body, local)) booleanFunctions.add(statement.name)
    }

    private fun isSeries(expr: PineExpr, scope: Scope): Boolean = when (expr) {
        is PineExpr.Literal, is PineExpr.ColorLiteral -> false
        is PineExpr.Name -> scope.isSeries(expr.path) || expr.isMarket &&
            (pineMetadataNumbers[expr.path]?.qualifier == Qualifier.SERIES ||
                !expr.path.startsWith("syminfo.") && !expr.path.startsWith("timeframe.") && !expr.path.startsWith("chart."))
        is PineExpr.Field -> true
        is PineExpr.Unary -> isSeries(expr.value, scope)
        is PineExpr.Binary -> isSeries(expr.left, scope) || isSeries(expr.right, scope)
        is PineExpr.Choose -> isSeries(expr.condition, scope) || isSeries(expr.yes, scope) || isSeries(expr.no, scope)
        is PineExpr.Tuple -> expr.values.any { isSeries(it, scope) }
        is PineExpr.History, is PineExpr.IfValue, is PineExpr.SwitchValue, is PineExpr.LoopValue -> true
        is PineExpr.Call -> expr.name.startsWith("ta.") || expr.name.startsWith("array.") || expr.name.startsWith("request.") || expr.name in userFunctions ||
            expr.arguments.any { isSeries(it.value, scope) }
    }

    private fun conditional(statement: PineStmt.If, scope: Scope) {
        expression(statement.condition, scope)
        block(statement.thenBranch, Scope(scope))
        block(statement.elseBranch, Scope(scope))
    }

    private val constants = PineStaticValues(arguments, enumValues, globalConstants, program = program)
    private fun staticInput(expr: PineExpr): Any? = constants.staticInput(expr)

    private fun registerInputs(variable: String, initializer: PineExpr) {
        val calls = mutableListOf<PineExpr.Call>()
        fun collect(expr: PineExpr) {
            when (expr) {
                is PineExpr.Call -> {
                    if (!expr.isMethod && expr.name in pineInputSignatures) calls.add(expr)
                    else for (argument in expr.arguments) collect(argument.value)
                }
                is PineExpr.Binary -> { collect(expr.left); collect(expr.right) }
                is PineExpr.Unary -> collect(expr.value)
                is PineExpr.Choose -> { collect(expr.condition); collect(expr.yes); collect(expr.no) }
                is PineExpr.Tuple -> expr.values.forEach(::collect)
                else -> Unit
            }
        }
        collect(initializer)
        for ((index, call) in calls.withIndex())
            registerInput(variable, call, if (calls.size == 1) "" else ":${index + 1}")
    }

    private fun numericOptions(call: PineExpr.Call, expressions: Map<String, PineExpr>): List<Double> {
        val options = expressions["options"] ?: return emptyList()
        val values = staticInput(options) as? List<*>
            ?: throw PineException("${call.name} 的 options 必须是常量列表", call.line)
        val whole = call.name == "input.int"
        val numbers = values.map { value ->
            (value as? Double)?.takeIf { it.isFinite() && (!whole || it % 1.0 == 0.0 && it in -1e15..1e15) }
                ?: throw PineException("${call.name} 的选项必须是${if (whole) "整数" else "数值"}", call.line)
        }
        if (numbers.isEmpty() || expressions["defval"]?.let(::staticInput) !in numbers)
            throw PineException("${call.name} 的默认值必须位于选项列表中", call.line)
        return numbers
    }

    private fun registerInput(variable: String, call: PineExpr.Call, keySuffix: String) {
        val names = arguments[call.id] ?: return
        val expressions = names.zip(call.arguments.map { it.value }).toMap()
        val source = (expressions["defval"] as? PineExpr.Name)?.path
        val generic = expressions["defval"]?.let(::staticInput)
        val kind = when (call.name) {
            "input.int" -> PineInputKind.INT
            "input.float" -> PineInputKind.FLOAT
            "input.time" -> PineInputKind.TIME
            "input.price" -> PineInputKind.PRICE
            "input.bool" -> PineInputKind.BOOL
            "input.color" -> PineInputKind.COLOR
            "input.enum" -> PineInputKind.ENUM
            "input.timeframe" -> PineInputKind.TIMEFRAME
            "input.text_area" -> PineInputKind.TEXT_AREA
            "input.string", "input.symbol" -> PineInputKind.STRING
            "input.session" -> PineInputKind.SESSION
            "input.source" -> if (source in pineSourceOptions) PineInputKind.SOURCE else return
            "input" -> when {
                source in pineSourceOptions -> PineInputKind.SOURCE
                generic is Boolean -> PineInputKind.BOOL
                generic is PineColor -> PineInputKind.COLOR
                generic is String -> PineInputKind.STRING
                generic is Double -> if ((expressions["defval"] as? PineExpr.Literal)?.numericKind == "int") PineInputKind.INT else PineInputKind.FLOAT
                else -> return
            }
            else -> return
        }
        val default = if (kind == PineInputKind.SOURCE) source else generic
        if (default === DynamicInput && (kind == PineInputKind.TIME || kind == PineInputKind.PRICE))
            throw PineException("${call.name} 的默认值需要常量", call.line)
        val display = when (kind) {
            PineInputKind.INT -> (default as? Double)?.takeIf { it.isFinite() && it % 1.0 == 0.0 && it in -1e15..1e15 }?.toLong()?.toString()
            PineInputKind.FLOAT, PineInputKind.PRICE -> (default as? Double)?.takeIf(Double::isFinite)?.toString()
            PineInputKind.TIME -> (default as? Double)?.let(::pineInputTimeText)
            PineInputKind.BOOL -> (default as? Boolean)?.toString()
            PineInputKind.COLOR -> (default as? PineColor)?.let(::pineInputColorText)
            PineInputKind.ENUM -> (default as? PineEnumValue)?.let { "${it.typeName}.${it.member}" }
            PineInputKind.TIMEFRAME -> default as? String
            PineInputKind.STRING, PineInputKind.TEXT_AREA, PineInputKind.SESSION, PineInputKind.SOURCE -> default as? String
        } ?: if (kind == PineInputKind.TIME || kind == PineInputKind.PRICE)
            throw PineException("${call.name} 的默认值无效", call.line) else return
        val enumOptions = if (default is PineEnumValue) {
            val declared = expressions["options"]?.let(::staticInput)
            if (declared === DynamicInput) throw PineException("input.enum 的 options 必须是枚举常量", call.line)
            val options = if (declared == null) enumValues.values.filter { it.typeName == default.typeName }
                else (declared as? List<*>)?.map { it as? PineEnumValue ?: throw PineException("input.enum 的选项必须是枚举值", call.line) }
                    ?: throw PineException("input.enum 的 options 必须是枚举列表", call.line)
            if (options.isEmpty() || options.any { it.typeName != default.typeName } || default !in options)
                throw PineException("input.enum 的默认值必须在同一枚举类型的选项内", call.line)
            options
        } else emptyList()
        val stringOptions = if (kind in setOf(PineInputKind.STRING, PineInputKind.TIMEFRAME, PineInputKind.SESSION) &&
            "options" in expressions) {
            val values = expressions["options"]?.let(::staticInput) as? List<*>
                ?: throw PineException("${call.name} 的 options 必须是常量列表", call.line)
            val options = values.map { it as? String ?: throw PineException("${call.name} 的选项必须是文本", call.line) }
            if (options.isEmpty() || display !in options || options.any {
                    it.length > 64 || kind == PineInputKind.TIMEFRAME && it.isNotEmpty() && pineParseResolution(it) == null ||
                        kind == PineInputKind.SESSION && parsePineSession(it) == null
                }) throw PineException("${call.name} 默认值必须在有效选项中", call.line)
            options
        } else emptyList()
        fun numeric(name: String): Double? = (expressions[name]?.let(::staticInput) as? Double)?.takeIf(Double::isFinite)
        fun text(name: String): String? = expressions[name]?.let(::staticInput) as? String
        val title = text("title")?.trim()
        val inline = text("inline")?.take(96).orEmpty()
        val tooltip = (expressions["tooltip"]?.let(::staticInput) as? String)?.take(MAX_PINE_STRING).orEmpty()
        val activeDependency = (expressions["active"] as? PineExpr.Name)?.path?.let { name ->
            inputs.lastOrNull { it.kind == PineInputKind.BOOL && it.key.substringAfter(':') == name }
        }
        val spec = PineInputSpec("${call.line}:$variable$keySuffix", call.id, title.orEmpty().ifEmpty { variable }.take(96), kind, display,
            numeric("minval"), numeric("maxval"), numeric("step"), call.line, enumOptions, stringOptions, tooltip,
            group = text("group")?.take(120).orEmpty(), inline = inline, showTitle = title != "" || inline.isEmpty(),
            numericOptions = if (kind == PineInputKind.INT || kind == PineInputKind.FLOAT) numericOptions(call, expressions) else emptyList(),
            confirm = expressions["confirm"]?.let(::staticInput) == true, active = expressions["active"]?.let(::staticInput) != false,
            activeKey = activeDependency?.key, activeDefault = activeDependency?.defaultValue?.toBooleanStrictOrNull() ?: true)
        if (spec.parse(display) == null) {
            if (kind == PineInputKind.SESSION) throw PineException("input.session 的默认交易时段无效", call.line)
            return
        }
        if (inputs.size >= MAX_PINE_INPUTS) throw PineException("可配置输入不能超过 $MAX_PINE_INPUTS 个", call.line)
        inputs += spec
    }

    private fun conditional(statement: PineStmt.Switch, scope: Scope) {
        statement.subject?.let { expression(it, scope) }
        statement.cases.forEach { case ->
            case.condition?.let { expression(it, scope) }
            block(case.body, Scope(scope))
        }
    }

    private fun PineExpr.isConditionalValue() = this is PineExpr.IfValue || this is PineExpr.SwitchValue

    // Pine v6 uses false (not na) for an unmatched bool-valued conditional. Infer the common
    // boolean forms without evaluating either branch; explicit bool declarations take precedence.
    private fun isBoolean(expr: PineExpr, scope: Scope): Boolean = when (expr) {
        is PineExpr.Literal -> expr.value is Boolean
        is PineExpr.Name -> scope.isBoolean(expr.path) || expr.path in pineSeriesBooleanMarkets || expr.path in pineSimpleBooleanMarkets
        is PineExpr.Unary -> expr.operator == "not"
        is PineExpr.Binary -> expr.operator in setOf("and", "or", "==", "!=", "<", "<=", ">", ">=")
        is PineExpr.Choose -> isBoolean(expr.yes, scope) || isBoolean(expr.no, scope)
        is PineExpr.History -> isBoolean(expr.value, scope)
        is PineExpr.Call -> !expr.isMethod && (expr.name in booleanFunctions || expr.name in setOf("bool", "na", "input.bool", "timeframe.change", "ta.cross", "ta.crossover", "ta.crossunder",
            "array.includes", "array.every", "array.some", "str.contains", "str.startswith", "str.endswith") ||
            expr.name.startsWith("matrix.") && expr.name.substringAfter('.') in pineMatrixPredicates ||
            expr.name in setOf("ta.change", "ta.valuewhen") && arguments[expr.id]?.indexOf("source")?.let { index ->
                index >= 0 && isBoolean(expr.arguments[index].value, scope)
            } == true)
        is PineExpr.IfValue -> returnsBoolean(expr.conditional.thenBranch, scope) || returnsBoolean(expr.conditional.elseBranch, scope)
        is PineExpr.SwitchValue -> expr.conditional.cases.any { returnsBoolean(it.body, scope) }
        is PineExpr.Tuple, is PineExpr.LoopValue -> false
        is PineExpr.ColorLiteral, is PineExpr.Field -> false
    }

    private fun returnsBoolean(statements: List<PineStmt>, parent: Scope): Boolean {
        val local = Scope(parent)
        var result = false
        for (statement in statements) result = when (statement) {
            is PineStmt.Declare -> {
                val boolean = statement.declaredType == "bool" || isBoolean(statement.initializer, local)
                local.locals.add(statement.name)
                if (boolean) local.booleans.add(statement.name)
                boolean
            }
            is PineStmt.Assign -> local.isBoolean(statement.name) || isBoolean(statement.value, local)
            is PineStmt.Evaluate -> isBoolean(statement.expression, local)
            is PineStmt.If -> returnsBoolean(statement.thenBranch, local) || returnsBoolean(statement.elseBranch, local)
            is PineStmt.Switch -> statement.cases.any { returnsBoolean(it.body, local) }
            is PineStmt.For -> returnsBoolean(statement.body, local)
            is PineStmt.ForEach -> returnsBoolean(statement.body, local)
            is PineStmt.While -> returnsBoolean(statement.body, local)
            is PineStmt.FieldAssign -> isBoolean(statement.value, local)
            is PineStmt.TupleDeclare, is PineStmt.Function, is PineStmt.Enum, is PineStmt.TypeDef,
            is PineStmt.Once, is PineStmt.Break, is PineStmt.Continue -> false
        }
        return result
    }

    private fun expression(expr: PineExpr, scope: Scope, readsArray: Boolean = false) {
        when (expr) {
            is PineExpr.Literal -> if (expr.value is String && expr.value.length > MAX_PINE_STRING) {
                throw PineException("文本最多 $MAX_PINE_STRING 个字符", expr.line)
            }
            is PineExpr.ColorLiteral -> Unit
            is PineExpr.Name -> {
                val path = expr.path
                referencedNames.add(path)
                if (expr.parts != null) referencedNames.add(expr.parts.first())
                // Keep existing user declarations of tick-only variables bound to their own scopes.
                if (path in pineQuoteNames && scope.contains(path)) {
                    expr.isMarket = false
                    expr.isNumericMarket = false
                }
                if (expr.parts != null && !expr.isMarket && expr.drawingEnumeration == null) {
                    expr.constant = enumValues[path] ?: pineConstants[path]
                    expr.recordPath = expr.constant == null && !scope.contains(path)
                }
                if (!readsArray || expr.parts != null) scope.arrayCall(path.substringBefore('.'))?.let(temporaryArrayCalls::remove)
                if (path != "na" && path !in pineConstants && path !in pineMarketNames && path !in enumValues &&
                    path !in pineDrawingEnumerations && !scope.contains(path) &&
                    !(expr.parts != null && scope.contains(expr.parts.first()))) {
                    throw PineException("不支持或未声明的名称 $path", expr.line)
                }
            }
            is PineExpr.Field -> expression(expr.receiver, scope)
            is PineExpr.Unary -> expression(expr.value, scope)
            is PineExpr.Binary -> { expression(expr.left, scope); expression(expr.right, scope) }
            is PineExpr.Choose -> { expression(expr.condition, scope); expression(expr.yes, scope); expression(expr.no, scope) }
            is PineExpr.Tuple -> expr.values.forEach { expression(it, scope) }
            is PineExpr.LoopValue -> block(listOf(expr.loop), scope)
            is PineExpr.IfValue -> {
                conditional(expr.conditional, scope)
                if (isBoolean(expr, scope)) booleanIfLines.add(expr.line)
            }
            is PineExpr.SwitchValue -> {
                conditional(expr.conditional, scope)
                if (isBoolean(expr, scope)) booleanIfLines.add(expr.line)
            }
            is PineExpr.History -> {
                if (expr.value !is PineExpr.Name) countVariable(expr.line)
                // A dynamic index can still reach every slot. Shadowed names conservatively
                // share the largest lookback. Expression histories have their own numeric IDs.
                val key = (expr.value as? PineExpr.Name)?.path?.substringBefore('.') ?: expr.id.toString()
                val literal = (expr.offset as? PineExpr.Literal)?.value as? Double
                val depth = literal?.toInt()?.coerceIn(0, MAX_PINE_HISTORY) ?: MAX_PINE_HISTORY
                referenceLookbacks[key] = maxOf(referenceLookbacks[key] ?: 0, depth)
                expression(expr.value, scope); expression(expr.offset, scope)
            }
            is PineExpr.Call -> {
                if (expr.isMethod) {
                    val method = expr.name.substringAfterLast('.')
                    val readsReceiver = "array.$method" in pineArrayReaders && method !in customMethodNames
                    expr.arguments.forEachIndexed { index, arg -> expression(arg.value, scope, readsArray = readsReceiver && index == 0) }
                    return
                }
                userFunctions[expr.name]?.let { visible ->
                    expr.arguments.forEach { expression(it.value, scope) }
                    functionCandidates[expr.id] = visible.filter { it.library == expr.library || it.exported }
                    return
                }
                if (expr.name == "${declaringType}.new") throw PineException("类型字段默认值不能递归创建自身", expr.line)
                // Each constructor may produce many short-lived objects, including inside an imported library.
                // Keep one style per drawing family, never one per historical object.
                if (expr.name in drawingStyleIds && styleCalls.none { drawingStyleIds[it.name] == drawingStyleIds[expr.name] }) {
                    styleCalls += expr
                }
                val hasNumericOptions = (expr.name == "input.int" || expr.name == "input.float") &&
                    (expr.arguments.any { it.name == "options" } ||
                        expr.arguments.getOrNull(2)?.let { it.name == null && it.value is PineExpr.Tuple } == true)
                val signature = if (hasNumericOptions) numericInputOptionsSignature else when (expr.name) {
                    "indicator" -> if (expr.id == indicator.id) indicatorSignature else throw PineException("只能声明一个 indicator", expr.line)
                    in pineLogLevels -> if (expr.arguments.size > 1 || expr.arguments.any { it.name == "formatString" })
                        pineLogFormatSignature else pineFunctionSignatures.getValue(expr.name)
                    else -> visualSignatures[expr.name]?.also {
                        if (scope.parent != null) throw PineException("${expr.name} 必须在脚本顶层调用", expr.line)
                        when (expr.name) {
                            "plot", "hline", "plotcandle", "plotbar" -> styleCalls += expr
                        }
                        if (++visuals > MAX_PINE_VISUAL_CALLS) throw PineException("绘图调用最多 $MAX_PINE_VISUAL_CALLS 个", expr.line)
                    } ?: pineRequestSignatures[expr.name]
                    ?: pineInputSignatures[expr.name] ?: pineFunctionSignatures[expr.name] ?: pineObjectSignatures[expr.name] ?: pineTableSignatures[expr.name]
                    ?: pineChartPointSignatures[expr.name]
                    ?: pineCollectionSignatures[expr.name] ?: pineFootprintSignatures[expr.name]
                    ?: (if (expr.name == "array.get" && expr.arguments.size == 3) pineArrayGetMatrixSignature
                        else if (expr.name == "array.set" && expr.arguments.size == 4) pineArraySetMatrixSignature else null)
                    ?: pineArraySignatures[expr.name]
                    ?: (if (expr.name.startsWith("matrix.new<")) pineGenericMatrixSignature
                        else if (expr.name.startsWith("map.new<")) pineGenericMapSignature else null)
                    ?: (if (expr.name.startsWith("array.new<") &&
                        (enumValues.values.any { it.typeName == expr.name.substringAfter('<').substringBefore('>') } ||
                            expr.name.substringAfter('<').substringBefore('>') in userTypes)) pineGenericArraySignature else null)
                    ?: userTypes[expr.name.substringBeforeLast('.', "")]?.let { type -> when (expr.name.substringAfterLast('.')) {
                        "new" -> PineSignature(0, type.fields.map { it.name })
                        "copy" -> pineSignature(1, "id")
                        else -> null
                    } }
                    ?: throw PineException("不支持的函数 ${expr.name}", expr.line)
                }
                val names = when (expr.name) {
                    "timestamp" -> bindPineOverloads(expr, pineTimestampSignatures)
                    "fill" -> bindPineOverloads(expr, pineFillSignatures)
                    "ticker.kagi" -> bindPineOverloads(expr, pineKagiSignatures)
                    else -> pinePointDrawingSignatures[expr.name]?.let { alternate ->
                    try { bindPineArguments(expr, signature) } catch (numeric: PineException) {
                        try { bindPineArguments(expr, alternate) } catch (_: PineException) { throw numeric }
                    }
                    } ?: bindPineArguments(expr, signature)
                }
                arguments[expr.id] = names
                if (expr.name == "alertcondition") {
                    // Resolve named/positional arguments without running the script or waiting for a tick.
                    fun text(key: String) = expr.arguments.getOrNull(names.indexOf(key))
                        ?.let { staticInput(it.value) as? String }.orEmpty()
                    alertConditions += text("title") to text("message")
                }
                val arrayReader = expr.name in pineArrayReaders && expr.name !in userFunctions
                expr.arguments.forEachIndexed { index, argument ->
                    expression(argument.value, scope, readsArray = arrayReader && names[index] == "id")
                }
                if (expr.name == "timestamp" && expr.arguments.size == 1) {
                    val text = staticInput(expr.arguments.single().value) as? String
                    if (text != null && pineTimestampText(text) == null)
                        throw PineException("timestamp 的日期字符串无效", expr.line)
                }
                if (expr.name == "math.round") {
                    val precision = expr.arguments.getOrNull(names.indexOf("precision"))?.value
                    // Reject invalid literals at compile time. Variables can change before the call runs.
                    if (precision is PineExpr.Literal || precision is PineExpr.Unary && precision.value is PineExpr.Literal) {
                        val value = staticInput(precision)
                        if (value is Double) validateMathRoundPrecision(value, precision.line)
                    }
                }
                if (hasNumericOptions) numericOptions(expr, names.zip(expr.arguments.map { it.value }).toMap())
            }
        }
    }

    private fun constant(expr: PineExpr): Any? = when (expr) {
        is PineExpr.Literal -> expr.value
        is PineExpr.Unary -> when (expr.operator) {
            "-" -> -pineNumber(constant(expr.value), expr.line)
            "+" -> pineNumber(constant(expr.value), expr.line)
            "not" -> !pineTruth(constant(expr.value), expr.line)
            else -> throw PineException("indicator 参数必须是常量", expr.line)
        }
        else -> staticInput(expr).let { if (it === DynamicInput) throw PineException("indicator 参数必须是常量", expr.line) else it }
    }
}

internal val pineArgumentAliases = buildMap {
    put("ta.stoch", mapOf("peak" to "high", "valley" to "low", "period" to "length"))
    put("ta.mfi", mapOf("source" to "series"))
    put("str.split", mapOf("source" to "string"))
    put("array.concat", mapOf("id1" to "id", "id2" to "array_id"))
    for (name in pineMatrixBinary + "array.covariance") put(name, mapOf("id1" to "id"))
    for (name in listOf("array.get", "array.set", "array.remove")) put(name, mapOf("row" to "index", "key" to "index"))
}

internal fun bindPineArguments(call: PineExpr.Call, signature: PineSignature): List<String> {
    signature.positionalVararg?.let { prefix ->
        if (call.arguments.any { it.name != null }) throw PineException("${call.name} 的可变参数只接受位置参数", call.line)
        if (call.arguments.size < signature.required) throw PineException("${call.name} 至少需要 ${signature.required} 个参数", call.line)
        return List(call.arguments.size) { "$prefix$it" }
    }
    val seen = mutableSetOf<String>()
    var named = false
    val names = call.arguments.mapIndexed { index, argument ->
        val name = argument.name?.let { name ->
            named = true
            pineArgumentAliases[call.name]?.get(name) ?: name
        } ?: run {
            if (named) throw PineException("位置参数不能放在命名参数之后", call.line)
            val pivot = call.name in setOf("ta.pivothigh", "ta.pivotlow") && call.arguments.size == 2 &&
                call.arguments.none { it.name == "source" }
            val position = if (pivot) index + 1 else index
            signature.parameters.getOrNull(position) ?: throw PineException("${call.name} 的参数过多", call.line)
        }
        if (name !in signature.parameters || name in signature.unsupported) throw PineException("${call.name} 不支持参数 $name", call.line)
        if (!seen.add(name)) throw PineException("参数 $name 重复", call.line)
        name
    }
    for (name in signature.requiredNames) {
        if (name !in seen && !(call.name in pineExtremeFunctions && name == "source" && "length" in seen)) {
            throw PineException("${call.name} 缺少参数 $name", call.line)
        }
    }
    if (call.name in setOf("ta.pivothigh", "ta.pivotlow")) {
        for (required in listOf("leftbars", "rightbars")) if (required !in seen)
            throw PineException("${call.name} 缺少参数 $required", call.line)
    }
    if (call.name == "ta.vwap" && "stdev_mult" in seen && "anchor" !in seen)
        throw PineException("ta.vwap 使用 stdev_mult 时需要 anchor", call.line)
    return names
}

internal fun bindPineOverloads(call: PineExpr.Call, signatures: List<PineSignature>): List<String> {
    fun priority(error: PineException): Int = when {
        error.detail.contains("重复") || error.detail.contains("位置参数") -> 3
        error.detail.contains("缺少参数") -> 2
        else -> 1
    }
    var failure: PineException? = null
    for (signature in signatures) {
        try {
            return bindPineArguments(call, signature)
        } catch (error: PineException) {
            if (failure == null || priority(error) > priority(failure)) failure = error
        }
    }
    throw checkNotNull(failure)
}

internal class PineArgumentLayout(val names: List<String>) {
    private val slots = if (names.size > 8) names.withIndex().associate { it.value to it.index } else null
    fun indexOf(name: String): Int {
        if (slots != null) return slots[name] ?: -1
        // Most calls have one or two arguments, including every array read inside a loop.
        if (names.isEmpty()) return -1
        if (names[0] == name) return 0
        if (names.size == 1) return -1
        if (names[1] == name) return 1
        for (i in 2 until names.size) if (names[i] == name) return i
        return -1
    }
}

/** The runtime borrows one frame per nested call and releases it as soon as that call returns. */
internal class PineArgs() {
    private object Missing
    private var layout = emptyLayout
    private var values = arrayOfNulls<Any?>(0)
    var line = 1
        private set

    constructor(line: Int, values: Map<String, Any?>) : this() {
        reset(line, PineArgumentLayout(values.keys.toList()))
        values.values.forEachIndexed(::set)
    }

    fun reset(line: Int, layout: PineArgumentLayout) {
        this.line = line
        this.layout = layout
        if (values.size < layout.names.size) values = arrayOfNulls(layout.names.size)
    }

    operator fun set(index: Int, value: Any?) { values[index] = value }

    fun clear() {
        values.fill(null, toIndex = layout.names.size)
        layout = emptyLayout
    }

    private fun value(name: String): Any? {
        val slot = layout.indexOf(name)
        return if (slot >= 0) values[slot] else Missing
    }

    val size: Int get() = layout.names.size
    fun has(name: String) = layout.indexOf(name) >= 0
    operator fun get(name: String): Any? = value(name).let { if (it === Missing) null else it }
    fun valueAt(index: Int): Any? = values[index]
    fun numberAt(index: Int): Double = pineNumber(values[index], line)
    fun number(name: String, default: Double = Double.NaN): Double =
        value(name).let { if (it === Missing) default else pineNumber(it, line) }
    fun bool(name: String, default: Boolean = false): Boolean =
        value(name).let { if (it === Missing) default else pineTruth(it, line) }
    fun text(name: String, default: String = ""): String {
        val value = value(name)
        if (value === Missing) return default
        return if (pineNa(value)) "" else value as? String ?: error("参数 $name 需要文本")
    }
    fun color(name: String, default: Int? = null): Int? {
        val value = value(name)
        if (value === Missing) return default
        return if (pineNa(value)) null else (value as? PineColor ?: error("参数 $name 需要颜色")).argb
    }
    inline fun <reified E : Enum<E>> enum(name: String, default: E): E {
        val value = this[name]
        return when {
            value is E -> value
            value != null || has(name) -> error("参数 $name 的选项无效")
            else -> default
        }
    }
    fun stroke(name: String): PineStroke {
        val value = this[name]
        if (value is String) return PineStroke.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
            ?: error("参数 $name 的线型无效")
        return enum(name, PineStroke.SOLID)
    }

    fun integer(name: String, default: Int, min: Int, max: Int): Int {
        val value = number(name, default.toDouble())
        if (!value.isFinite() || value !in min.toDouble()..max.toDouble() || value != value.toInt().toDouble()) {
            error("参数 $name 必须是 $min–$max 的整数")
        }
        return value.toInt()
    }
    fun error(message: String): Nothing = throw PineException(message, line)

    private companion object {
        val emptyLayout = PineArgumentLayout(emptyList())
    }
}

internal fun pineNa(value: Any?): Boolean = value == null || (value is Double && value.isNaN())
internal fun pineNumber(value: Any?, line: Int): Double = when (value) {
    null -> Double.NaN
    is Double -> value
    else -> throw PineException("需要数值", line)
}
internal fun pineTruth(value: Any?, line: Int): Boolean = when (value) {
    null -> false
    is Boolean -> value
    is Double -> value != 0.0 && !value.isNaN()
    else -> throw PineException("需要布尔值或数值", line)
}
