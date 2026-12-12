package com.unitrading.chart.pine

import com.unitrading.broker.Instrument
import com.unitrading.broker.usesCmeElectronicSession
import com.unitrading.broker.nativeFuturesProduct

private const val TICKER_SEPARATOR = '\u001f'
private const val SESSION_FEED_PREFIX = "\u001e"
internal val pineTickerFunctions = setOf("ticker.new", "ticker.standard", "ticker.inherit", "ticker.modify")

/** These modifiers describe the data requested from a broker, independently of the chart's active session. */
internal data class PineTicker(
    val symbol: String,
    val session: String? = null,
    val adjustment: String? = null,
    val backadjustment: String? = null,
    val settlement: String? = null,
) {
    fun id(): String {
        if (session == null && adjustment == null && backadjustment == null && settlement == null) return symbol
        return listOf(symbol, session.orEmpty(), adjustment.orEmpty(), backadjustment.orEmpty(), settlement.orEmpty())
            .joinToString(TICKER_SEPARATOR.toString())
    }

    fun regular(instrument: Instrument, inherited: Boolean, line: Int): Boolean = when (session) {
        null -> inherited
        "regular" -> false
        "extended" -> if (usesCmeElectronicSession(instrument)) false
            else throw PineException("当前券商无法为 ${instrument.symbol} 提供指定延长时段", line)
        "us_regular" -> if (usesCmeElectronicSession(instrument)) true
            else throw PineException("${instrument.symbol} 没有可用的美国常规时段", line)
        else -> throw PineException("当前券商不支持交易时段 $session", line)
    }

    fun validatePrices(instrument: Instrument, target: PineResolution, line: Int) {
        if (adjustment != null && (adjustment != "none" || !instrument.isFutures))
            throw PineException("当前行情源不提供所请求的分红或拆股调整序列", line)
        if (backadjustment != null && instrument.nativeContinuous == null && (instrument.isContinuous || !instrument.isFutures))
            throw PineException("当前行情源不提供可切换回溯调整的连续合约序列", line)
        if (settlement != null && !target.isIntraday && !(settlement == "off" && instrument.nativeContinuous != null))
            throw PineException("当前行情源不提供独立的结算价与收盘价切换", line)
    }
}

internal fun pineTicker(id: String): PineTicker {
    if (TICKER_SEPARATOR !in id) return PineTicker(id)
    val parts = id.split(TICKER_SEPARATOR)
    if (parts.size != 5) return PineTicker(id)
    return PineTicker(parts[0], parts[1].ifEmpty { null }, parts[2].ifEmpty { null },
        parts[3].ifEmpty { null }, parts[4].ifEmpty { null })
}

internal fun pineTickerCall(name: String, args: PineArgs, chartTicker: String, chartSession: String, standardTicker: String,
    chartAdjustment: Boolean? = null): String {
    fun plain(value: String): String {
        if (TICKER_SEPARATOR in value || value.length > 128) args.error("无效的品种代码")
        return value
    }
    fun context(id: String): PineTicker = pineTicker(id).let { parsed ->
        if (parsed.symbol != chartTicker && (chartAdjustment == null || parsed.symbol != standardTicker)) return@let parsed
        parsed.copy(session = parsed.session ?: chartSession.takeIf { it == "us_regular" },
            backadjustment = parsed.backadjustment ?: chartAdjustment?.let { if (it) "on" else "off" })
    }
    fun option(name: String, supported: Set<String>, previous: String?): String? {
        val value = args.text(name, "inherit")
        if (value == "inherit" || value == "default") return previous
        if (value !in supported) args.error("无效的品种修饰符 $name")
        return value
    }
    return when (name) {
        "ticker.standard" -> {
            val id = args.text("symbol", standardTicker)
            val symbol = pineTicker(id).symbol
            val standard = if (symbol == chartTicker && TICKER_SEPARATOR in id) standardTicker else symbol
            if (chartAdjustment != null && nativeFuturesProduct(standard.substringAfter(':')) != null)
                PineTicker(standard, "regular", backadjustment = "off").id()
            else standard
        }
        "ticker.inherit" -> context(args.text("from_tickerid")).copy(symbol = plain(pineTicker(args.text("symbol")).symbol)).id()
        else -> {
            val base = if (name == "ticker.modify") context(args.text("tickerid"))
            else {
                val prefix = plain(args.text("prefix")).trim()
                val ticker = plain(args.text("ticker")).trim()
                if (ticker.isEmpty() || ':' in ticker || ':' in prefix) args.error("ticker.new 需要交易所前缀和独立的品种代码")
                PineTicker(if (prefix.isEmpty()) ticker else "$prefix:$ticker", session = "regular")
            }
            val session = args.text("session", base.session.orEmpty())
            if (TICKER_SEPARATOR in session || session.length > 64) args.error("无效的交易时段")
            base.copy(session = session.ifEmpty { base.session },
                adjustment = option("adjustment", setOf("none", "splits", "dividends"), base.adjustment),
                backadjustment = option("backadjustment", setOf("on", "off"), base.backadjustment),
                settlement = option("settlement_as_close", setOf("on", "off"), base.settlement)).id()
        }
    }
}

internal data class PineSessionFeed(val symbol: String, val regular: Boolean, val backAdjusted: Boolean? = null)

internal fun pineSessionFeedKey(symbol: String, regular: Boolean, backAdjusted: Boolean? = null): String =
    SESSION_FEED_PREFIX + (if (regular) "r:" else "e:") + when (backAdjusted) {
        true -> "+:$symbol"
        false -> "-:$symbol"
        null -> symbol
    }

internal fun pineSessionFeed(key: String): PineSessionFeed? {
    val regular = when {
        key.startsWith(SESSION_FEED_PREFIX + "r:") -> true
        key.startsWith(SESSION_FEED_PREFIX + "e:") -> false
        else -> return null
    }
    val symbol = key.substring(3)
    return when {
        symbol.startsWith("+:") -> PineSessionFeed(symbol.substring(2), regular, true)
        symbol.startsWith("-:") -> PineSessionFeed(symbol.substring(2), regular, false)
        else -> PineSessionFeed(symbol, regular)
    }
}
