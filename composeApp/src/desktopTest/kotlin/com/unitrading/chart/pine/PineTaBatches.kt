package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal const val TV_TA_BATCH_PREFIX = "UTTA2"
internal val taModes = listOf("daily", "daily-clean", "weekly", "weekly-clean")
internal data class PineTaBatch(val id: String, val offset: Int, val width: Int, val probes: List<PineTaProbe>)

/** Keep every tuple and every overload of a function in one file. */
internal val pineTaBatches: List<PineTaBatch> by lazy {
    val result = mutableListOf<PineTaBatch>()
    var start = 0
    var offset = 0
    while (start < pineTaProbes.size) {
        var end = start
        var width = 0
        while (end < pineTaProbes.size && width + pineTaProbes[end].values.size <= 32) {
            width += pineTaProbes[end++].values.size
        }
        check(end > start)
        val probes = pineTaProbes.subList(start, end)
        val key = probes.joinToString("\n") { it.api + "\n" + it.source() + it.source(includeMissing = false) }
        val id = "B${result.size + 1}-${pineAuditHash(key.encodeToByteArray()).take(12)}"
        result.add(PineTaBatch(id, offset, width, probes))
        offset += width
        start = end
    }
    result
}

internal fun exportTaBatches(destination: File) {
    destination.mkdirs()
    val files = buildJsonArray {
        for (mode in taModes) for (batch in pineTaBatches) {
            val path = "ta69-$mode-${batch.id}.pine"
            val source = pineTaTradingViewProbe(mode.startsWith("weekly"), !mode.endsWith("-clean"), batch)
            File(destination, path).writeText(source)
            add(buildJsonObject {
                put("file", path)
                put("mode", mode)
                put("batch", batch.id)
                put("sha256", pineAuditHash(source.encodeToByteArray()))
                put("offset", batch.offset)
                put("width", batch.width)
                put("apis", JsonArray(batch.probes.map { JsonPrimitive(it.api) }))
            })
        }
    }
    val manifest = buildJsonObject {
        put("log_prefix", TV_TA_BATCH_PREFIX)
        put("reference_status", "awaiting_platform_csv")
        put("confirmed_only", true)
        put("fixed_log_columns", JsonArray(listOf("mode", "batch", "tickerid", "chart_period", "state", "bar_index",
            "time", "time_close", "open", "high", "low", "close", "volume").map(::JsonPrimitive)))
        put("probes", pineTaReferenceManifest())
        put("exporters", files)
    }
    File(destination, "batch-manifest.json").writeText("$manifest\n")
}

internal data class TaLog(val rows: List<TaCapture>, val batch: PineTaBatch?, val ticker: String?, val period: String?) {
    val mode get() = rows.first().kind
}

/** One exporter per file. Preserve physical line numbers, including the Pine Logs header. */
internal fun parseTaLog(lines: Sequence<String>, batchesAllowed: Boolean = true): TaLog {
    var header: List<String>? = null
    var batch: PineTaBatch? = null
    var nextIndex = 0
    var update = 0
    val rows = mutableListOf<TaCapture>()
    lines.forEachIndexed { position, line ->
        val marker = line.indexOf("UTTA")
        if (marker < 0) return@forEachIndexed
        try {
            val raw = line.substring(marker).trim().trimEnd('"').split('|')
            val split = raw[0] == TV_TA_BATCH_PREFIX
            require(split || raw[0] == TV_TA_LOG_PREFIX) { "Unknown UTTA version" }
            require(!split || batchesAllowed) { "Use report to verify UTTA2 batches" }
            val identity = raw.take(if (split) 5 else 2)
            require(identity.size == (if (split) 5 else 2) && identity[1] in taModes) { "Invalid mode or header" }
            if (header == null) {
                header = identity
                if (split) {
                    batch = requireNotNull(pineTaBatches.find { it.id == identity[2] }) { "Unknown batch or changed probe layout" }
                    require(identity[3].isNotBlank() && identity[4].isNotBlank()) { "Missing ticker or chart period" }
                }
            }
            require(identity == header) { "Mixed modes, batches, symbols or chart periods" }
            val cells = if (split) raw.take(2) + raw.drop(5) else raw
            val width = batch?.width ?: outputWidth
            require(cells.size == 11 + width) { "Expected $width outputs, received ${cells.size - 11} at bar $nextIndex" }
            val confirmed = cells[2] == "C"
            require(confirmed || !split && !cells[1].startsWith("weekly") && cells[2] == "U") { "Invalid update state" }
            val index = cells[3].toInt()
            require(index == nextIndex) { "Expected candle $nextIndex, received $index. Export the full log range." }
            val openTime = cells[4].toLong()
            val closeTime = cells[5].toLong()
            require(closeTime > openTime) { "Invalid candle interval at $index" }
            fun price(i: Int) = cells[i].toBigDecimal().movePointRight(CAPTURE_PRICE_DECIMALS)
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
            fun missing(s: String) = s.equals("na", true) || s.equals("NaN", true)
            val volume = if (missing(cells[10])) null else cells[10].toBigDecimal().longValueExact()
            require(volume == null || volume >= 0) { "Expected nonnegative integer volume" }
            val candle = Candle(openTime, price(6), price(7), price(8), price(9), volume)
            require(candle.low <= minOf(candle.open, candle.close) && candle.high >= maxOf(candle.open, candle.close)) {
                "Invalid OHLC at bar $index"
            }
            rows.lastOrNull()?.let {
                require(if (it.confirmed) openTime >= it.closeMs else openTime == it.candle.timeMs && closeTime == it.closeMs) {
                    "Out-of-order or inconsistent interval at bar $index"
                }
            }
            val values = DoubleArray(width) { col ->
                val text = cells[11 + col]
                if (missing(text)) Double.NaN else requireNotNull(text.toDoubleOrNull()?.takeIf(Double::isFinite)) {
                    "Bad value at bar $index output ${col + 1}. Use na or NaN for an explicit missing value."
                }
            }
            rows.add(TaCapture(cells[1], confirmed, index, candle, closeTime, values, position + 1, ++update))
            if (confirmed) {
                nextIndex++
                update = 0
            }
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("line ${position + 1}: ${e.message}", e)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("line ${position + 1}: Price overflow or non-integer volume", e)
        }
    }
    require(rows.isNotEmpty()) { "No UTTA records found in the Pine logs CSV" }
    return TaLog(rows, batch, header?.getOrNull(3), header?.getOrNull(4))
}
