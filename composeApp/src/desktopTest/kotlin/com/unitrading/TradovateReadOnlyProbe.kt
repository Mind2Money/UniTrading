package com.unitrading

import com.unitrading.broker.FuturesReferencePriceType
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.Timeframe
import com.unitrading.broker.defaultNativeWatchSymbols
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant

/** Explicit diagnostics only. Trading writes are always refused, including when dryrun is enabled. */
internal class ReadOnlyProbeWire(private val allowCapacityChecks: Boolean = false, private val captureDailyEvidence: Boolean = false, private val logChartPages: Boolean = false) : TradovateWire {
    private val delegate = KtorTradovateWire()
    /** Bars seen per chart id since its last end-of-history, as count and oldest/newest timestamp. */
    private val chartPages = ConcurrentHashMap<String, Triple<Int, String, String>>()
    private val shapedCharts: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private fun logChartPackets(text: String) {
        val frames = runCatching { Json.parseToJsonElement(text.drop(1)).jsonArray }.getOrNull() ?: return
        for (value in frames) {
            val frame = value as? JsonObject ?: continue
            val data = frame["d"] as? JsonObject
            if ((frame["e"] as? JsonPrimitive)?.content != "chart") {
                if (data != null && ("historicalId" in data || "errorText" in data || "p-time" in data))
                    println("CHART_REPLY " + JsonObject(data.filterKeys { it in setOf("historicalId", "realtimeId", "mode", "errorText", "p-time", "p-message") }))
                continue
            }
            for (item in (data?.get("charts") as? JsonArray).orEmpty()) {
                val chart = item as? JsonObject ?: continue
                val id = (chart["id"] as? JsonPrimitive)?.content ?: continue
                // The first packet of each chart shows what the server sends for that request: bars, ticks, or something else.
                if (shapedCharts.add(id)) println("CHART_SHAPE id=$id keys=${chart.keys} sample=${chart.toString().take(360)}")
                val times = (chart["bars"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("timestamp") as? JsonPrimitive)?.content }
                if (times.isNotEmpty()) chartPages.merge(id, Triple(times.size, times.min(), times.max())) { old, new ->
                    Triple(old.first + new.first, minOf(old.second, new.second), maxOf(old.third, new.third))
                }
                if ((chart["eoh"] as? JsonPrimitive)?.booleanOrNull == true) {
                    val page = chartPages.remove(id)
                    println("CHART_PAGE id=$id bars=${page?.first ?: 0} oldest=${page?.second ?: "-"} newest=${page?.third ?: "-"}")
                }
            }
        }
    }
    private fun evidence(event: String, data: JsonElement) {
        if (captureDailyEvidence) println("DAILY_DIAGNOSTIC_EVIDENCE " + asciiJson(buildJsonObject {
            put("event", event); put("data", data)
        }))
    }
    var refusedWrites = 0
        private set
    var chartMessages = 0
        private set
    var rawBarCount = 0
        private set
    var capacityChecks = 0
        private set
    var implicitSuccessResponses = 0
        private set
    val dailyVolumeRequests = AtomicInteger()
    val chartKeys = mutableSetOf<String>()
    val timestampKinds = mutableSetOf<String>()
    val timestampShapes = mutableSetOf<String>()
    val chartIdKinds = mutableSetOf<String>()
    var parseableBarTimes = 0
        private set
    private fun inspectShape(text: String?) {
        if (text == null || !text.startsWith("a")) return
        val frames = runCatching { Json.parseToJsonElement(text.drop(1)).jsonArray }.getOrNull() ?: return
        for (value in frames) {
            val frame = value as? JsonObject ?: continue
            if ((frame["e"] as? JsonPrimitive)?.content != "chart") continue
            val charts = ((frame["d"] as? JsonObject)?.get("charts") as? JsonArray) ?: continue
            for (item in charts) {
                val chart = item as? JsonObject ?: continue
                chartMessages++
                chartKeys.addAll(chart.keys)
                val chartId = chart["id"] as? JsonPrimitive
                chartIdKinds.add(if (chartId == null) "missing" else if (chartId.longOrNull != null) "integer" else if (chartId.isString) "string" else "number")
                val bars = chart["bars"] as? JsonArray ?: continue
                rawBarCount += bars.size
                parseableBarTimes += bars.count { value ->
                    val stamp = ((value as? JsonObject)?.get("timestamp") as? JsonPrimitive)?.content
                    stamp != null && (stamp.toLongOrNull() != null || runCatching { kotlin.time.Instant.parse(stamp) }.isSuccess)
                }
                for (bar in bars.take(1)) {
                    val timestamp = (bar as? JsonObject)?.get("timestamp") as? JsonPrimitive
                    timestampKinds.add(if (timestamp == null) "missing" else if (timestamp.isString) "string" else "number")
                    timestamp?.content?.takeIf { it.length <= 80 }?.let { timestampShapes.add(it.map { char -> if (char.isDigit()) '#' else char }.joinToString("")) }
                }
            }
        }
    }
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        check(hosts == TradovateEnvironment.DEMO.defaultHosts)
        val endpoint = path.substringBefore('?')
        val allowed = method == "GET" && endpoint in setOf("auth/me", "auth/renewaccesstoken", "account/list", "contract/item", "contract/find", "contract/suggest", "contract/finds", "contract/deps", "contract/ldeps", "contractMaturity/item", "contractMaturity/items", "contractMaturity/deps", "tradingSession/ldeps", "tradingSession/deps", "product/item", "product/find", "product/list", "product/suggest", "exchange/list", "exchange/item", "currency/item", "fillPair/list", "fill/items", "order/items", "fillFee/deps") ||
            method == "POST" && endpoint == "cashBalance/getcashbalancesnapshot" ||
            allowCapacityChecks && (method == "POST" && endpoint == "order/dryrun" || method == "GET" && endpoint == "order/list")
        if (!allowed) { refusedWrites++; error("Read-only diagnostic rejected a non-read request") }
        return delegate.request(hosts, token, method, path, body).also { response ->
            if (captureDailyEvidence && method == "GET" && endpoint in setOf("contract/suggest", "contract/ldeps", "contractMaturity/deps", "tradingSession/ldeps")) {
                evidence("public-metadata", buildJsonObject { put("path", path); put("response", response) })
            }
            if (endpoint == "order/dryrun") {
                capacityChecks++
                val data = response as? JsonObject
                if (data != null && "rejectReason" !in data && "details" in data) implicitSuccessResponses++
            }
        }
    }
    override suspend fun socket(url: String): TradovateWireSocket {
        check(url in setOf(TradovateEnvironment.DEMO.socketUrl, TradovateEnvironment.DEMO.marketUrl))
        val socket = delegate.socket(url)
        val dailyRequests = ConcurrentHashMap<String, JsonObject>()
        return object : TradovateWireSocket by socket {
            override suspend fun send(text: String) {
                val route = text.substringBefore('\n')
                if (route !in setOf("[]", "authorize", "user/syncrequest", "md/subscribequote", "md/unsubscribequote", "md/getChart", "md/cancelChart")) {
                    refusedWrites++; error("Read-only diagnostic rejected a non-read socket request")
                }
                if (route == "md/getChart") {
                    val body = Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject
                    val description = body["chartDescription"] as? JsonObject
                    if (logChartPages) println("CHART_REQUEST " + JsonObject(body.filterKeys { it in setOf("symbol", "timeRange") }) + " " + description?.get("underlyingType") + "/" + description?.get("elementSize"))
                    if (description?.get("underlyingType")?.jsonPrimitive?.content == "DailyBar" && description["elementSize"]?.jsonPrimitive?.intOrNull == 1) {
                        dailyVolumeRequests.incrementAndGet()
                        if (captureDailyEvidence) {
                            val requestId = text.substringAfter('\n').substringBefore('\n')
                            val safe = JsonObject(body.filterKeys { it in setOf("symbol", "chartDescription", "timeRange") })
                            dailyRequests[requestId] = safe
                            evidence("daily-request", buildJsonObject { put("requestId", requestId); put("body", safe) })
                        }
                    }
                }
                if (route == "md/cancelChart" && logChartPages) println("CHART_CANCEL " + text.substringAfter("\n\n"))
                socket.send(text)
            }
            override suspend fun receive() = socket.receive().also { text ->
                inspectShape(text)
                if (logChartPages && text?.startsWith("a") == true) logChartPackets(text)
                if (captureDailyEvidence && text?.startsWith("a") == true) {
                    val frames = runCatching { Json.parseToJsonElement(text.drop(1)).jsonArray }.getOrNull()
                    for (item in frames.orEmpty()) {
                        val frame = item as? JsonObject ?: continue
                        val requestId = (frame["i"] as? JsonPrimitive)?.content
                        val request = requestId?.let(dailyRequests::remove)
                        if (request != null) evidence("daily-response", buildJsonObject {
                            put("requestId", requestId); put("request", request)
                            put("status", frame["s"] ?: JsonNull)
                            put("response", JsonObject((frame["d"] as? JsonObject).orEmpty().filterKeys { it in setOf("mode", "historicalId", "realtimeId", "errorText", "p-time", "p-message") }))
                        })
                        if ((frame["e"] as? JsonPrimitive)?.content == "chart") {
                            for (chart in ((frame["d"] as? JsonObject)?.get("charts") as? JsonArray).orEmpty()) {
                                val packet = chart as? JsonObject ?: continue
                                evidence("daily-packet", buildJsonObject {
                                    packet.filterKeys { it in setOf("id", "s", "eoh", "td") }.forEach { (key, value) -> put(key, value) }
                                    (packet["bars"] as? JsonArray)?.let { bars -> put("bars", JsonArray(bars.map { bar ->
                                        (bar as? JsonObject)?.let { JsonObject(it.filterKeys { key -> key in setOf("timestamp", "td", "upVolume", "downVolume") }) } ?: JsonNull
                                    })) }
                                })
                            }
                        }
                    }
                }
            }
            override suspend fun close() = socket.close()
        }
    }
    override fun close() = delegate.close()
}

private fun phaseCode(message: String): String = when {
    message.contains("保存") -> "PASSWORD_SAVE_GRACE"
    message.contains("已同步") || message.contains("已返回") -> "ACCOUNTS_DISCOVERED"
    message.contains("完整账户") -> "ACCOUNT_SNAPSHOT"
    message.contains("访问令牌") -> "ACCOUNT_AUTHORIZATION"
    message.contains("授权账户列表") -> "ACCOUNT_DISCOVERY"
    message.contains("资金") -> "FUNDS_READ"
    message.contains("合约") -> "CONTRACT_METADATA"
    message.contains("行情") -> "MARKET_AUTHORIZATION"
    message.contains("已连接") -> "CONNECTED"
    message.contains("已成功") || message.contains("已取得") || message.contains("交接") -> "SESSION_CAPTURED"
    else -> "WAITING_BROWSER"
}
private fun asciiJson(value: JsonObject): String = buildString {
    for (char in value.toString()) {
        if (char.code > 127) append("\\u").append(char.code.toString(16).padStart(4, '0')) else append(char)
    }
}

private suspend fun dailyDiagnostic(): Boolean {
    val wire = ReadOnlyProbeWire(captureDailyEvidence = true)
    var broker: TradovateBroker? = null
    var phase = "opening-browser"
    var resolved = false
    try {
        withTimeout(300_000) {
            println("DAILY_DIAGNOSTIC: Interactive Demo login; all order endpoints including dryrun are blocked.")
            val session = DesktopTradovateLogin().signIn(TradovateEnvironment.DEMO) { status ->
                phase = phaseCode(status); println("STATUS $phase")
            }
            val connected = TradovateBroker(session, wire)
            broker = connected
            phase = "connect"
            connected.connect { status -> phase = phaseCode(status); println("STATUS $phase") }
            phase = "discover-MGC"
            connected.searchInstruments("MGC")
            phase = "rank-MGC-fixed-date"
            connected.refreshContinuous("@MGC", force = true)
            val instrument = connected.instruments.singleOrNull { it.symbol == "@MGC" }
            resolved = instrument?.executionSymbol != null
            println("DAILY_DIAGNOSTIC_RESULT " + asciiJson(buildJsonObject {
                put("variant", "fixed-date"); put("symbol", "@MGC"); put("resolved", resolved)
                put("tradeSymbol", instrument?.executionSymbol); put("status", instrument?.tradeSymbolStatus)
                put("dailyRequests", wire.dailyVolumeRequests.get()); put("refusedWriteRequests", wire.refusedWrites)
                put("sentOrderRequests", 0)
            }))
        }
    } catch (error: Exception) {
        println("DAILY_DIAGNOSTIC_ERROR " + asciiJson(buildJsonObject {
            put("phase", phase); put("errorType", error.javaClass.simpleName); put("sentOrderRequests", 0)
        }))
    } finally {
        broker?.disconnect()
        if (broker == null) wire.close()
        delay(200)
    }
    return resolved && wire.refusedWrites == 0
}

private suspend fun savedDemoSession(): TradovateSession {
    val saved = requireNotNull(DesktopCredentialStore().read()) { "No saved login" }
    val json = Json { ignoreUnknownKeys = true }
    return requireNotNull(json.parseToJsonElement(saved).jsonObject["sessions"]?.jsonArray?.map {
        json.decodeFromJsonElement(TradovateSession.serializer(), it)
    }?.firstOrNull { it.environment == TradovateEnvironment.DEMO }) { "No saved Demo login" }
}

private val DEPTH_SERIES = listOf("@YM" to 240, "@YM" to 60, "@MES" to 15, "@MES" to 1440, "YMZ6" to 60).map { (symbol, minutes) -> symbol to Timeframe.ofMinutes(minutes) }
/** Second intervals go out as the tick series grouped by seconds, which the public request reference does not list. */
private val SECOND_SERIES = listOf(30, 5, 1).map { "@MES" to Timeframe.ofSeconds(it) }

/** Prints each history page of a few charts with the saved Demo session: how deep a chart gets, and in how many requests. */
private suspend fun chartHistoryDepth(series: List<Pair<String, Timeframe>> = DEPTH_SERIES): Boolean {
    val wire = ReadOnlyProbeWire(logChartPages = true)
    var broker: TradovateBroker? = null
    var verified = true
    try {
        println("CHART_HISTORY: saved Demo session; all order endpoints including dryrun are blocked.")
        val connected = TradovateBroker(savedDemoSession(), wire)
        broker = connected
        withTimeout(90_000) { connected.connect { } }
        for ((symbol, timeframe) in series) {
            val started = System.nanoTime()
            withTimeout(60_000) { connected.searchInstruments(symbol) }
            connected.watch(symbol, timeframe)
            var last = -1
            var stable = 0
            withTimeoutOrNull(90_000) {
                while (stable < 10) {
                    delay(500)
                    val bars = connected.history(symbol, timeframe).size
                    if (bars == last && bars > 0) stable++ else stable = 0
                    last = bars
                }
            }
            val bars = connected.history(symbol, timeframe)
            verified = verified && bars.isNotEmpty() && wire.refusedWrites == 0
            println("CHART_HISTORY_RESULT " + asciiJson(buildJsonObject {
                put("symbol", symbol); put("interval", timeframe.id); put("bars", bars.size)
                put("onGrid", bars.all { it.timeMs % timeframe.millis == 0L })
                put("gapsInIntervals", JsonArray(bars.zipWithNext { a, b -> (b.timeMs - a.timeMs) / timeframe.millis }.groupingBy { it }.eachCount()
                    .entries.sortedByDescending { it.value }.take(5).map { JsonPrimitive("${it.key}x${it.value}") }))
                put("withVolume", bars.count { it.volume != null })
                put("oldest", bars.firstOrNull()?.let { kotlin.time.Instant.fromEpochMilliseconds(it.timeMs).toString() })
                put("newest", bars.lastOrNull()?.let { kotlin.time.Instant.fromEpochMilliseconds(it.timeMs).toString() })
                put("seconds", (System.nanoTime() - started) / 1_000_000_000); put("status", connected.market.value.statusMessage)
                put("refusedWriteRequests", wire.refusedWrites); put("sentOrderRequests", 0)
            }))
        }
    } catch (error: Exception) {
        verified = false
        println("CHART_HISTORY_ERROR " + asciiJson(buildJsonObject {
            put("errorType", error.javaClass.simpleName); put("message", (error.message ?: "").take(200)); put("sentOrderRequests", 0)
        }))
    } finally {
        broker?.disconnect()
        if (broker == null) wire.close()
        delay(200)
    }
    return verified
}

/**
 * Reads a few series in the background beside a live chart with the saved Demo session, then opens one of them:
 * the requests, pages and cancellations of the background reader against the real server, and how long they take.
 */
private suspend fun historyPreload(): Boolean {
    val wire = ReadOnlyProbeWire(logChartPages = true)
    val store = object : CandleCacheStore {
        val values = ConcurrentHashMap<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }
    var broker: TradovateBroker? = null
    var verified = true
    fun stamp(time: Long?) = time?.let { kotlin.time.Instant.fromEpochMilliseconds(it).toString() }
    try {
        println("HISTORY_PRELOAD: saved Demo session; all order endpoints including dryrun are blocked.")
        val connected = TradovateBroker(savedDemoSession(), wire, candleCacheStore = store)
        broker = connected
        withTimeout(90_000) { connected.connect { } }
        val chart = "@MES" to Timeframe.M5
        withTimeout(60_000) { connected.searchInstruments("MES") }
        connected.watch(chart.first, chart.second)
        withTimeoutOrNull(60_000) { while (connected.history(chart.first, chart.second).size < CHART_BARS) delay(250) }
        println("HISTORY_PRELOAD_CHART bars=${connected.history(chart.first, chart.second).size}")
        val series = listOf("@ES" to Timeframe.ofMinutes(240), "@ES" to Timeframe.M1, "@NQ" to Timeframe.H1, "@GC" to Timeframe.ofMinutes(1440))
        val started = System.nanoTime()
        connected.preloadHistory(listOf(chart) + series)
        for ((symbol, timeframe) in series) {
            val read = withTimeoutOrNull(240_000) { while (connected.history(symbol, timeframe).isEmpty()) delay(250); true } == true
            val bars = connected.history(symbol, timeframe)
            verified = verified && read && wire.refusedWrites == 0
            println("HISTORY_PRELOAD_RESULT " + asciiJson(buildJsonObject {
                put("symbol", symbol); put("interval", timeframe.id); put("bars", bars.size)
                put("oldest", stamp(bars.firstOrNull()?.timeMs)); put("newest", stamp(bars.lastOrNull()?.timeMs))
                put("ordered", bars.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
                put("secondsSinceStart", (System.nanoTime() - started) / 1_000_000_000); put("status", connected.market.value.statusMessage)
            }))
        }
        // The chart must still be live after the reader retired its own subscriptions.
        val before = connected.history(chart.first, chart.second).lastOrNull()
        delay(20_000)
        val after = connected.history(chart.first, chart.second).lastOrNull()
        println("HISTORY_PRELOAD_LIVE " + asciiJson(buildJsonObject {
            put("lastBar", stamp(after?.timeMs)); put("changed", before != after); put("status", connected.market.value.statusMessage)
        }))
        println("HISTORY_PRELOAD_OPEN @ES/240")
        val shown = connected.history("@ES", Timeframe.ofMinutes(240)).size
        connected.watch("@ES", Timeframe.ofMinutes(240))
        delay(8_000)
        val opened = connected.history("@ES", Timeframe.ofMinutes(240))
        println("HISTORY_PRELOAD_OPENED " + asciiJson(buildJsonObject {
            put("barsAtOnce", shown); put("bars", opened.size); put("newest", stamp(opened.lastOrNull()?.timeMs))
            put("cachedSeries", store.values.size); put("refusedWriteRequests", wire.refusedWrites); put("sentOrderRequests", 0)
        }))
    } catch (error: Exception) {
        verified = false
        println("HISTORY_PRELOAD_ERROR " + asciiJson(buildJsonObject {
            put("errorType", error.javaClass.simpleName); put("message", (error.message ?: "").take(200)); put("sentOrderRequests", 0)
        }))
    } finally {
        broker?.disconnect()
        if (broker == null) wire.close()
        delay(200)
    }
    return verified
}

private suspend fun nativeV2History(): Boolean {
    val wire = ReadOnlyProbeWire()
    var connected: TradovateBroker? = null
    try {
        val store = object : CandleCacheStore {
            private val snapshots = ConcurrentHashMap<String, String>()
            override suspend fun read(key: String) = snapshots[key]
            override suspend fun write(key: String, value: String) { snapshots[key] = value }
        }
        val broker = TradovateBroker(savedDemoSession(), wire, candleCacheStore = store)
        connected = broker
        withTimeout(90_000) { broker.connect() }
        broker.configureNativeFutures(NativeFuturesMode.UNADJUSTED, false)
        val aliases = defaultNativeWatchSymbols + listOf("MES1!", "MNQ1!")
        broker.watchQuotes(aliases.toSet())
        val connections = withTimeoutOrNull(240_000) {
            while (aliases.any { broker.nativeStatus(it)?.active == null }) delay(500)
            true
        } ?: false
        val start = Instant.parse("2026-12-01T00:00:00Z").toEpochMilliseconds()
        val september = Instant.parse("2026-09-01T00:00:00Z").toEpochMilliseconds()
        val septemberBefore = Instant.parse("2026-09-10T00:00:00+08:00").toEpochMilliseconds()
        val until = minOf(Clock.System.now().toEpochMilliseconds(), Instant.parse("2026-12-21T00:00:00Z").toEpochMilliseconds())
        val before = Instant.parse("2026-12-08T00:00:00Z").toEpochMilliseconds()
        val frame = Timeframe.H1
        var verified = connections
        fun time(epochMs: Long?) = epochMs?.let { Instant.fromEpochMilliseconds(it).toString() }
        for (symbol in listOf("ESZ6", "@ES", "MESZ6", "MESU6", "MESM6", "@MES")) {
            val from = if (symbol == "MESM6") Instant.parse("2026-06-01T00:00:00Z").toEpochMilliseconds()
                else if ("MES" in symbol) september else start
            val series = withTimeoutOrNull(180_000) { broker.historicalRange(symbol, frame, from, until) }
            val first = series?.candles?.firstOrNull()?.timeMs
            val target = if (symbol in setOf("MESU6", "MESM6")) septemberBefore else before
            verified = verified && first != null && first < target
            println("NATIVE_CALENDAR_COMPARISON " + asciiJson(buildJsonObject {
                put("symbol", symbol); put("period", frame.id)
                put("fromUtc", time(from)); put("throughUtc", time(until))
                put("firstBarUtc", time(first)); put("lastBarUtc", time(series?.candles?.lastOrNull()?.timeMs))
                put("bars", series?.candles?.size); put("status", series?.status?.name)
                put("requests", series?.requestStatistics?.requests)
                put("sentOrderRequests", 0)
            }))
        }
        for (symbol in aliases) {
            val from = if (symbol == "MES1!") september else start
            val target = if (symbol == "MES1!") septemberBefore else before
            val page = withTimeoutOrNull(180_000) { broker.nativeHistory(symbol, frame, from, until) }
            val projection = page?.project(frame, NativeFuturesMode.BACK_ADJUSTED, Clock.System.now().toEpochMilliseconds())
            val original = page?.project(frame, NativeFuturesMode.UNADJUSTED, Clock.System.now().toEpochMilliseconds())
            val status = broker.nativeStatus(symbol)
            val paging = withTimeoutOrNull(60_000) { broker.historicalRange(symbol, frame, from, until).status.name }
            verified = verified && status?.active != null && original?.candles?.any { it.timeMs < target } == true &&
                projection?.candles?.any { it.timeMs < target } == true &&
                page?.missing?.isEmpty() == true && projection?.adjustmentComplete == true
            println("NATIVE_V2_HISTORY " + asciiJson(buildJsonObject {
                put("symbol", symbol)
                put("period", frame.id)
                put("activeContractId", status?.active?.contractId)
                put("from", start)
                put("until", until)
                put("firstBar", original?.candles?.firstOrNull()?.timeMs)
                put("firstAdjustedBar", projection?.candles?.firstOrNull()?.timeMs)
                put("lastBar", original?.candles?.lastOrNull()?.timeMs)
                put("rawBars", original?.candles?.size)
                put("adjustedBars", projection?.candles?.size)
                put("cachedBars", page?.statistics?.cachedBars)
                put("downloadedBars", page?.statistics?.downloadedBars)
                put("requests", page?.statistics?.requests)
                put("calendarFrom", broker.nativeCalendar(symbol)?.sessions?.firstOrNull()?.opensAt)
                put("calendarThrough", broker.nativeCalendar(symbol)?.sessions?.lastOrNull()?.closesAt)
                put("rolls", page?.timeline?.boundaries?.size)
                put("dailyCloseEvents", page?.records?.count { it.evidence.old.type == FuturesReferencePriceType.DAILY_CLOSE })
                put("missingSpans", page?.missing?.size)
                put("adjustmentComplete", projection?.adjustmentComplete)
                put("pagingState", paging)
                put("refusedWriteRequests", wire.refusedWrites)
                put("sentOrderRequests", 0)
            }))
        }
        for (symbol in listOf("MES1!", "ES1!")) {
            var through = september + Timeframe.D1.millis
            for (date in listOf("2026-08-01", "2026-06-01", "2026-03-01", "2025-12-01")) {
                val from = Instant.parse("${date}T00:00:00Z").toEpochMilliseconds()
                val page = withTimeoutOrNull(180_000) { broker.nativeHistory(symbol, frame, from, through) }
                val raw = page?.project(frame, NativeFuturesMode.UNADJUSTED, Clock.System.now().toEpochMilliseconds())
                val adjusted = page?.project(frame, NativeFuturesMode.BACK_ADJUSTED, Clock.System.now().toEpochMilliseconds())
                val first = raw?.candles?.firstOrNull()?.timeMs
                verified = verified && first != null && page?.missing?.isEmpty() == true && adjusted?.adjustmentComplete == true
                println("NATIVE_V2_DEEP_PAGE " + asciiJson(buildJsonObject {
                    put("symbol", symbol); put("period", frame.id); put("fromUtc", time(from)); put("throughUtc", time(through))
                    put("firstBarUtc", time(first)); put("firstAdjustedBarUtc", time(adjusted?.candles?.firstOrNull()?.timeMs))
                    put("lastBarUtc", time(raw?.candles?.lastOrNull()?.timeMs))
                    put("rawBars", raw?.candles?.size); put("adjustedBars", adjusted?.candles?.size)
                    put("missingSpans", page?.missing?.size); put("adjustmentComplete", adjusted?.adjustmentComplete)
                    put("status", if (page == null) "ROUTE_UNAVAILABLE_OR_TIMEOUT" else page.warning)
                }))
                through = from + Timeframe.D1.millis
            }
        }
        return verified && wire.refusedWrites == 0
    } catch (error: Exception) {
        println("NATIVE_V2_HISTORY_ERROR type=${error.javaClass.simpleName} refusedWriteRequests=${wire.refusedWrites}")
        return false
    } finally {
        connected?.disconnect() ?: wire.close()
    }
}

/** Run explicitly on a machine with a saved Demo session. The transport rejects order writes. */
private suspend fun hybridHistoryProbe(): Boolean {
    val session = try { savedDemoSession() } catch (_: Exception) {
        println("HYBRID_READ_ONLY status=BLOCKED phase=saved-demo-session reason=NO_USABLE_DEMO_SESSION sentOrderRequests=0")
        return false
    }
    val wire = ReadOnlyProbeWire()
    val store = object : CandleCacheStore {
        private val values = ConcurrentHashMap<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }
    val broker = TradovateBroker(session, wire, candleCacheStore = store)
    var verified = true
    try {
        withTimeout(90_000) { broker.connect() }
        broker.configureNativeFutures(NativeFuturesMode.UNADJUSTED, false)
        val end = Clock.System.now().toEpochMilliseconds()
        for (root in listOf("ES", "MES", "NQ", "MNQ", "GC", "CL")) {
            val native = "${root}1!"
            val official = "@$root"
            broker.watch(native, Timeframe.H1)
            val active = withTimeoutOrNull(120_000) {
                while (broker.nativeStatus(native)?.active == null) delay(500)
                broker.nativeStatus(native)?.active
            }
            for (frame in listOf(Timeframe.M1, Timeframe.H1, Timeframe.D1)) {
                val width = if (frame == Timeframe.M1) 2 else if (frame == Timeframe.D1) 90 else 14
                val stop = end - 120L * Timeframe.D1.millis
                for (page in 0..1) {
                    val until = stop - page * width * Timeframe.D1.millis
                    val from = until - width * Timeframe.D1.millis
                    val reply = withTimeoutOrNull(120_000) { broker.historicalRange(official, frame, from, until) }
                    val bars = reply?.candles.orEmpty()
                    println("HYBRID_READ_ONLY " + asciiJson(buildJsonObject {
                        put("symbol", official); put("frameSeconds", frame.seconds); put("page", page)
                        put("fromUTC", Instant.fromEpochMilliseconds(from).toString()); put("untilUTC", Instant.fromEpochMilliseconds(until).toString())
                        put("bars", bars.size); put("earliestUTC", bars.firstOrNull()?.let { Instant.fromEpochMilliseconds(it.timeMs).toString() })
                        put("status", reply?.status?.name ?: "TIMEOUT"); put("activeDatedContractId", active?.contractId)
                    }))
                    if (bars.isEmpty()) verified = false
                }
            }
            val from = end - 180L * Timeframe.D1.millis
            val hybrid = withTimeoutOrNull(120_000) { broker.historicalRange(native, Timeframe.H1, from, from + 5L * Timeframe.D1.millis) }
            val source = broker.nativeDisplayedHistory(native)?.officialSymbol
            println("HYBRID_DATED_ROUTE root=$root active=${active?.symbol} officialSource=$source hybridBars=${hybrid?.candles?.size}")
            if (active == null || source != official || hybrid?.candles.isNullOrEmpty()) verified = false
        }
        return verified && wire.refusedWrites == 0
    } catch (error: Exception) {
        println("HYBRID_READ_ONLY status=BLOCKED phase=broker reason=${error.javaClass.simpleName} sentOrderRequests=0")
        return false
    } finally {
        broker.disconnect()
    }
}

fun main(args: Array<String>) = runBlocking {
    if (args.contentEquals(arrayOf("--demo-hybrid-history-read-only"))) {
        if (!hybridHistoryProbe()) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    if (args.contentEquals(arrayOf("--demo-native-v2-history-read-only"))) {
        if (!nativeV2History()) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    if (args.contentEquals(arrayOf("--demo-history-preload-read-only"))) {
        if (!historyPreload()) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    if (args.contentEquals(arrayOf("--demo-daily-diagnostic-read-only"))) {
        if (!dailyDiagnostic()) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    if (args.contentEquals(arrayOf("--demo-second-bars-read-only"))) {
        if (!chartHistoryDepth(SECOND_SERIES)) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    if (args.contentEquals(arrayOf("--demo-chart-history-read-only"))) {
        if (!chartHistoryDepth()) kotlin.system.exitProcess(2)
        return@runBlocking
    }
    val continuous = args.contentEquals(arrayOf("--demo-continuous-read-only"))
    require(continuous || args.contentEquals(arrayOf("--demo-read-only")))
    val wire = ReadOnlyProbeWire()
    var broker: TradovateBroker? = null
    var phase = "opening-browser"
    var verified = false
    try {
        println("READ_ONLY_PROBE: Demo only; no order endpoints; credentials remain in memory.")
        val session = if (continuous) {
            phase = "saved-demo-session"
            savedDemoSession()
        } else withTimeout(180_000) {
            DesktopTradovateLogin().signIn(TradovateEnvironment.DEMO) { status -> phase = phaseCode(status); println("STATUS $phase") }
        }
        println("LOGIN_HANDOFF_OK: environment=demo, userIdPresent=true, separateMarketTokenPresent=${session.mdAccessToken != null}")
        broker = TradovateBroker(session, wire)
        withTimeout(90_000) { broker.connect { status -> phase = phaseCode(status); println("STATUS $phase") } }
        if (continuous) {
            verified = true
            for (root in listOf("MES", "MNQ", "MGC")) {
                phase = "continuous-$root"
                val initialStarted = System.nanoTime()
                withTimeout(210_000) { broker.searchInstruments(root) }
                val discoveryMs = (System.nanoTime() - initialStarted) / 1_000_000
                val resolutionStarted = System.nanoTime()
                withTimeout(210_000) { broker.refreshContinuous("@$root") }
                val resolutionMs = (System.nanoTime() - resolutionStarted) / 1_000_000
                val initialMs = (System.nanoTime() - initialStarted) / 1_000_000
                val alias = "@$root"
                broker.watch(alias, Timeframe.M5)
                withTimeoutOrNull(25_000) {
                    while (broker.instruments.singleOrNull { it.symbol == alias }?.executionSymbol?.let {
                        broker.market.value.quotes[it]
                    } == null || broker.history(alias, Timeframe.M5).isEmpty()) delay(250)
                }
                // Repeat while the continuous chart is subscribed: exercise daily-volume
                // channel cleanup/registration without ever calling an order endpoint.
                val refreshMs = mutableListOf<Long>()
                val initialTarget = broker.instruments.singleOrNull { it.symbol == alias }?.executionSymbol
                val initialRequests = wire.dailyVolumeRequests.get()
                val cacheMs = (1..10).map {
                    val started = System.nanoTime()
                    broker.refreshContinuous(alias)
                    (System.nanoTime() - started) / 1_000_000
                }
                val cachedRequests = wire.dailyVolumeRequests.get() - initialRequests
                val repeatedTargets = (1..5).map {
                    val started = System.nanoTime()
                    withTimeout(210_000) { broker.refreshContinuous(alias, force = true) }
                    refreshMs.add((System.nanoTime() - started) / 1_000_000)
                    broker.instruments.singleOrNull { it.symbol == alias }?.executionSymbol
                }
                val instrument = broker.instruments.singleOrNull { it.symbol == "@$root" }
                val resolved = instrument?.executionSymbol != null
                val quoteAvailable = instrument?.executionSymbol?.let { broker.market.value.quotes[it] } != null
                val historyBars = broker.history(alias, Timeframe.M5).size
                val repeatedResolution = resolved && initialTarget == instrument?.executionSymbol && repeatedTargets.all { it == initialTarget }
                verified = verified && repeatedResolution && cachedRequests == 0 && quoteAvailable && historyBars > 0 && wire.refusedWrites == 0
                println("CONTINUOUS_READ_ONLY_RESULT " + asciiJson(buildJsonObject {
                    put("symbol", "@$root")
                    put("resolved", resolved)
                    put("tradeSymbol", instrument?.executionSymbol)
                    put("status", instrument?.tradeSymbolStatus)
                    put("repeatedResolution", repeatedResolution)
                    put("quoteAvailable", quoteAvailable)
                    put("historyBars", historyBars)
                    put("initialResolutionMs", initialMs)
                    put("discoveryMs", discoveryMs)
                    put("resolutionMs", resolutionMs)
                    putJsonArray("refreshMs") { refreshMs.forEach { add(it) } }
                    putJsonArray("cachedResolutionMs") { cacheMs.forEach { add(it) } }
                    put("cachedDailyRequests", cachedRequests)
                    put("refreshDailyRequests", wire.dailyVolumeRequests.get() - initialRequests)
                    put("refusedWriteRequests", wire.refusedWrites)
                    put("sentOrderRequests", 0)
                }))
            }
        } else {
        val symbol = broker.accounts.firstOrNull()?.let { broker.openSession(it.id).state.value.positions.firstOrNull()?.symbol }
            ?: broker.instruments.firstOrNull()?.symbol
        if (symbol != null) {
            broker.watch(symbol, Timeframe.M5)
            withTimeoutOrNull(25_000) {
                while (broker.market.value.quotes[symbol] == null || broker.history(symbol, Timeframe.M5).isEmpty()) delay(250)
            }
        }
        verified = broker.market.value.connected && broker.accounts.isNotEmpty() && symbol != null &&
            broker.market.value.quotes[symbol] != null && broker.history(symbol, Timeframe.M5).isNotEmpty() && wire.refusedWrites == 0
        println("READ_ONLY_RESULT " + asciiJson(buildJsonObject {
            put("verified", verified)
            put("environment", "demo")
            put("connected", broker.market.value.connected)
            put("accountCount", broker.accounts.size)
            put("instrumentCount", broker.instruments.size)
            put("quoteAvailable", symbol != null && broker.market.value.quotes[symbol] != null)
            put("historyBars", symbol?.let { broker.history(it, Timeframe.M5).size } ?: 0)
            put("chartMessages", wire.chartMessages)
            put("rawBarCount", wire.rawBarCount)
            putJsonArray("chartKeys") { wire.chartKeys.forEach { add(it) } }
            putJsonArray("barTimestampKinds") { wire.timestampKinds.forEach { add(it) } }
            putJsonArray("barTimestampShapes") { wire.timestampShapes.forEach { add(it) } }
            putJsonArray("chartIdKinds") { wire.chartIdKinds.forEach { add(it) } }
            put("parseableBarTimes", wire.parseableBarTimes)
            put("marketStatus", broker.market.value.statusMessage)
            put("refusedWriteRequests", wire.refusedWrites)
            put("sentOrderRequests", 0)
        }))
        }
    } catch (error: Exception) {
        println("READ_ONLY_RESULT " + asciiJson(buildJsonObject {
            put("connected", false)
            put("phase", phase)
            put("errorType", error.javaClass.simpleName)
            if (error is TradovateRemoteException) put("httpStatus", error.status)
            put("sentOrderRequests", 0)
        }))
    } finally {
        broker?.disconnect()
        if (broker == null) wire.close()
        delay(200)
    }
    if (!verified) kotlin.system.exitProcess(2)
}
