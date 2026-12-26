package com.unitrading.rithmic

import com.unitrading.broker.diagnostics.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** Actual WS handoffs in the last second, minute and hour. No assumed server quota. */
data class RithmicApiUsage(val second: Int = 0, val minute: Int = 0, val total: Int = 0)

/** All four plants and the initial discovery socket of a login share this meter across reconnects. */
internal class RithmicApiMeter(time: TimeSource = TimeSource.Monotonic) {
    private val origin = time.markNow()
    private val lock = Mutex()
    private val published = MutableStateFlow(RithmicApiUsage())
    val usage = published.asStateFlow()
    val group by lazy { ApiRequestLog.newGroup() }
    private val starts = ArrayDeque<Long>()
    private var second = 0
    private var minute = 0

    // Monotonic windows (t - length, t]. Cursors advance at most once per request per window.
    // No network call or wait for a response under this lock.
    suspend fun tick(sent: Boolean = false) = lock.withLock {
        val t = origin.elapsedNow().inWholeMilliseconds
        if (sent) starts.addLast(t)
        while (second < starts.size && starts[second] <= t - 1_000) second++
        while (minute < starts.size && starts[minute] <= t - 60_000) minute++
        while (starts.isNotEmpty() && starts.first() <= t - 3_600_000) {
            starts.removeFirst()
            second--
            minute--
        }
        published.value = RithmicApiUsage(starts.size - second, starts.size - minute, starts.size)
    }
}

/** Only explicit retries of the same read are tagged. Pagination and reconnection are new requests. */
internal class RithmicRead(val source: ApiSource, val retry: Boolean = false) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RithmicRead>
}

internal fun apiPlant(name: String) = when (name) {
    "order" -> ApiPlant.ORDER
    "history" -> ApiPlant.HISTORY
    "ticker" -> ApiPlant.TICKER
    "pnl" -> ApiPlant.PNL
    "probe" -> ApiPlant.PROBE
    else -> ApiPlant.OTHER
}

private fun endpoint(template: Int, message: ProtoMessage?): Pair<String, ApiSource> {
    val unsub = message?.int(Rf.REQUEST) == RithmicEnums.REQUEST_UNSUBSCRIBE
    return when (template) {
        Rt.REQUEST_SYSTEM_INFO -> "systemInfo" to ApiSource.CONNECT
        Rt.REQUEST_LOGIN -> "login" to ApiSource.AUTH
        Rt.REQUEST_LOGOUT -> "logout" to ApiSource.AUTH
        Rt.REQUEST_LOGIN_INFO -> "loginInfo" to ApiSource.ACCOUNT
        Rt.REQUEST_ACCOUNT_LIST -> "accountList" to ApiSource.ACCOUNT
        Rt.REQUEST_TRADE_ROUTES -> "tradeRoutes" to ApiSource.ACCOUNT
        Rt.REQUEST_LIST_EXCHANGE_PERMISSIONS -> "exchangePermissions" to ApiSource.ACCOUNT
        Rt.REQUEST_LIST_UNACCEPTED_AGREEMENTS -> "unacceptedAgreements" to ApiSource.ACCOUNT
        Rt.REQUEST_ACCOUNT_RMS_INFO -> "accountRmsInfo" to ApiSource.RISK_CONFIG
        Rt.REQUEST_PRODUCT_RMS_INFO -> "productRmsInfo" to ApiSource.RISK_CONFIG
        Rt.REQUEST_ACCOUNT_RMS_UPDATES -> "accountRmsUpdates" to ApiSource.RISK
        Rt.REQUEST_SUBSCRIBE_ORDER_UPDATES -> "subscribeOrders" to ApiSource.ACCOUNT
        Rt.REQUEST_SUBSCRIBE_BRACKET_UPDATES -> "subscribeBrackets" to ApiSource.ACCOUNT
        Rt.REQUEST_SHOW_ORDERS -> "showOrders" to ApiSource.ACCOUNT
        Rt.REQUEST_SHOW_BRACKETS -> "showBrackets" to ApiSource.ACCOUNT
        Rt.REQUEST_SHOW_BRACKET_STOPS -> "showBracketStops" to ApiSource.ACCOUNT
        Rt.REQUEST_SHOW_FILL_HISTORY -> "fillHistory" to ApiSource.TRADE_HISTORY
        Rt.REQUEST_PNL_UPDATES -> "pnlUpdates" to ApiSource.ACCOUNT
        Rt.REQUEST_PNL_SNAPSHOT -> "pnlSnapshot" to ApiSource.ACCOUNT
        Rt.REQUEST_REFERENCE_DATA -> "referenceData" to ApiSource.MATCH
        Rt.REQUEST_SEARCH_SYMBOLS -> "searchSymbols" to ApiSource.MATCH
        Rt.REQUEST_PRODUCT_CODES -> "productCodes" to ApiSource.MATCH
        Rt.REQUEST_FRONT_MONTH -> "frontMonth" to ApiSource.MATCH
        Rt.REQUEST_MARKET_DATA_UPDATE -> {
            val depth = ((message?.int(Rf.UPDATE_BITS) ?: 0) and RithmicEnums.UPDATE_ORDER_BOOK) != 0
            (if (unsub) "unsubscribe" else "subscribe") + (if (depth) "Depth" else "Quote") to ApiSource.MARKET
        }
        Rt.REQUEST_TIME_BAR_UPDATE -> (if (unsub) "unsubscribeTimeBar" else "subscribeTimeBar") to ApiSource.MARKET
        Rt.REQUEST_TICK_BAR_UPDATE -> (if (unsub) "unsubscribeTickBar" else "subscribeTickBar") to ApiSource.MARKET
        Rt.REQUEST_TIME_BAR_REPLAY -> "timeBarReplay" to ApiSource.HISTORY
        Rt.REQUEST_TICK_BAR_REPLAY -> "tickBarReplay" to ApiSource.HISTORY
        Rt.REQUEST_NEW_ORDER -> "newOrder" to ApiSource.USER
        Rt.REQUEST_MODIFY_ORDER -> "modifyOrder" to ApiSource.USER
        Rt.REQUEST_CANCEL_ORDER -> "cancelOrder" to ApiSource.USER
        Rt.REQUEST_OCO_ORDER -> "ocoOrder" to ApiSource.USER
        Rt.REQUEST_BRACKET_ORDER -> "bracketOrder" to ApiSource.USER
        Rt.REQUEST_UPDATE_TARGET_LEVEL -> "updateTargetLevel" to ApiSource.USER
        Rt.REQUEST_UPDATE_STOP_LEVEL -> "updateStopLevel" to ApiSource.USER
        Rt.REQUEST_EXIT_POSITION -> "exitPosition" to ApiSource.USER
        else -> "other" to ApiSource.OTHER
    }
}

private fun frameLabel(template: Int, message: ProtoMessage): String =
    if (template == Rt.REQUEST_TICK_BAR_REPLAY || template == Rt.REQUEST_TICK_BAR_UPDATE)
        when (message.int(Rf.BAR_TYPE)) {
            RangeBarFields.RANGE -> "RANGE"
            1 -> "TICK"
            else -> "UNKNOWN"
        }
    else when (message.int(Rf.BAR_TYPE)) {
        RithmicEnums.BAR_SECOND -> "SECONDS"
        RithmicEnums.BAR_MINUTE -> if (message.int(Rf.BAR_PERIOD) == 1) "M1" else "OTHER_MINUTES"
        RithmicEnums.BAR_DAILY -> "DAILY"
        else -> "UNKNOWN"
    }

/** Never inspect login or trading payloads. Only the types of market requests disambiguate
 * shared template IDs. Raw frames, gateway, account, symbol and server text never reach the log. */
internal fun RequestJournal.rithmicStart(group: Long?, plant: ApiPlant, template: Int, payload: ByteArray,
                                        read: RithmicRead?): (Int, String) -> Unit {
    val live = template == Rt.REQUEST_TIME_BAR_UPDATE || template == Rt.REQUEST_TICK_BAR_UPDATE
    val replay = template == Rt.REQUEST_TIME_BAR_REPLAY || template == Rt.REQUEST_TICK_BAR_REPLAY
    val header = if (live || replay || template == Rt.REQUEST_MARKET_DATA_UPDATE) decodeProto(payload) else null
    val (route, default) = endpoint(template, header)
    val source = if (replay) read?.source ?: default else default
    val chart = if (live || replay) {
        val purpose = when {
            live -> "LIVE"
            source == ApiSource.PRELOAD -> "PRELOAD"
            source == ApiSource.GAP -> "GAP"
            else -> "HISTORY"
        }
        frameLabel(template, checkNotNull(header)) + "/" + purpose
    } else ""
    return start(ApiBroker.RITHMIC, group, "WS", route, source, chart, replay && read?.retry == true, plant, template)
}

internal fun ((Int, String) -> Unit).reply(template: Int, parts: List<ProtoMessage>) {
    val code = parts.lastOrNull()?.rpCode()?.firstOrNull()
    val outcome = when {
        code == "0" -> "RESPONSE"
        code == "7" && template != Rt.REQUEST_LOGIN -> "NO_DATA"
        else -> "REMOTE_REJECT"
    }
    invoke(code?.toIntOrNull() ?: -1, outcome)
}

internal fun ((Int, String) -> Unit).failed(error: Throwable) {
    val remote = error as? RithmicRemoteException
    val outcome = when {
        error is TimeoutCancellationException || remote?.code == "timeout" -> "TIMEOUT"
        error is CancellationException -> "CANCELLED"
        remote == null || remote.code == "closed" -> "NETWORK"
        else -> "REMOTE_REJECT"
    }
    invoke(remote?.code?.toIntOrNull() ?: -1, outcome)
}
