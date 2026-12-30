package com.unitrading.rithmic

import com.unitrading.broker.Candle
import kotlinx.coroutines.channels.Channel

internal const val FAKE_GATEWAY = "wss://rituz00100.rithmic.com:443"
internal const val FAKE_TIME = 1_762_300_000_000L

/** In-memory R | Protocol server: every plant is a socket; replies follow the real template ids and part/terminal rules. */
internal class FakeRithmicServer(private val gateway: String = FAKE_GATEWAY) : RithmicWire {
    val sockets = mutableListOf<FakeSocket>()
    val requests = mutableListOf<ProtoMessage>()
    var systemNames = listOf("Rithmic Test", "Rithmic Paper Trading")
    var accounts = listOf("ACC1")
    var loginRejection: String? = null
    var afterPlantLogin: ((Int) -> Unit)? = null
    enum class OrderReply { ACCEPT, ACCEPT_WITHOUT_BASKET, REJECT, SILENT }
    var orderReply = OrderReply.ACCEPT
    var rejectQuantityEdit = false
    var beforeEntryReceipt: (String) -> Unit = {}
    var maxOrderQuantity: Long? = 10
    var accountBuyLimit: Int? = null
    var accountSellLimit: Int? = null
    var productSides = emptyMap<String, Pair<Int?, Int?>>()
    var rejectProductRms = false
    var rejectAccountRms = false
    var rejectQuoteSubscription = false
    var rejectTimeBarSubscription = false
    var rejectTimeReplay: ((ProtoMessage) -> Boolean)? = null
    var rejectTimeReplayCode = "13"
    var quote: Pair<Double, Double>? = 5500.0 to 5500.25
    var bars = 3
    var filterHistoryRange = false
    var maxHistoryReplyBars = Int.MAX_VALUE
    var historyNow: () -> Long = { FAKE_TIME }
    var silentSecondReplay = false
    var silentTimeReplay: ((ProtoMessage) -> Boolean)? = null
    var malformedTimeReplay: ((ProtoMessage) -> Boolean)? = null
    var silentReferenceData: ((ProtoMessage) -> Boolean)? = null
    // Optional history for one-trade bars. Kept separate from range chart data.
    var tickRows: (ProtoMessage) -> List<ProtoWriter.() -> Unit> = { emptyList() }
    var tickResponseCode = "0"
    var rangeReplayRows: List<Pair<Int, String>>? = null
    var silentRangeReplay: ((ProtoMessage) -> Boolean)? = null
    private val heldReplays = mutableListOf<Pair<FakeSocket, ProtoMessage>>()
    fun finishHeldReplays() {
        val waiting = heldReplays.toList()
        heldReplays.clear()
        waiting.forEach { (socket, request) -> handle(socket, request, record = false) }
    }
    /** Optional exact replay rows, or null to use the normal simulated response. */
    var replayOverride: ((ProtoMessage) -> List<Candle>?)? = null
    var closed = false
    private var baskets = 0
    /** Snapshot order notifications pushed after a show-orders request; each lambda fills one 352 frame. */
    val openOrders = mutableListOf<ProtoWriter.() -> Unit>()
    /** Instrument PnL snapshots pushed after a PnL snapshot request. */
    val positions = mutableListOf<ProtoWriter.() -> Unit>()
    val bracketTargets = mutableMapOf<String, Pair<Long, Long>>()   // basket → (ticks, quantity)
    val bracketStops = mutableMapOf<String, Pair<Long, Long>>()
    val knownSymbols = mutableMapOf("MESZ6" to "CME", "MESH7" to "CME")
    /** Rithmic Test answers the front-month request with rp_code 7 "no data". */
    var frontMonthNoData = false
    var frontMonthSuffix = "Z6"
    /** Listings a product search returns ahead of [knownSymbols], as symbol to exchange. */
    var foreignListings = emptyMap<String, String>()
    /** Exchanges this login has no entitlement for. */
    var deniedExchanges = emptySet<String>()
    /** Rithmic Paper Trading lists a bare product row as a front-month alias, and replays it across rolls. */
    var frontMonthAlias = false
    var aliasBars = 5
    var tradeRoutesListed = true
    var fillHistoryListed = true
    var fillHistoryOverride: List<ProtoWriter.() -> Unit>? = null
    /** Products answering the product-code request, by exchange. */
    var productCodes = emptyMap<String, List<String>>()
    /** Per-product order limits answering the product RMS request. */
    var productMaxOrder = emptyMap<String, Int>()
    var productCommission = emptyMap<String, Double>()
    /** Auto-liquidation settings answering the account RMS request, as doubles the way template 305 carries them. */
    var autoLiqCriteria: String? = null
    var autoLiqThreshold: Double? = null
    var autoLiqMaxMin: Double? = null
    var rmsLossLimit: Double? = null
    var rmsMinBalance: Double? = null
    /** The current line the account list carries, by account. */
    val autoLiqLines = mutableMapOf<String, String>()
    enum class RmsUpdates { ACCEPT, REJECT, SILENT }
    var rmsUpdatesReply = RmsUpdates.ACCEPT
    var pnlMinBalance: String? = null
    var pnlLossPercent: String? = null
    /** Account P&L snapshot figures; empty text is what the server sends for a figure it does not have. */
    var snapshotBalance = "25000"
    var snapshotDayClosed = "12.5"
    var denyDepth = false
    var silentDepth = false
    var tapeRows: List<ProtoWriter.() -> Unit> = emptyList()
    var denyTapeHistory = false
    /** Runs after a cancel is acknowledged, with the basket id: the order notifications the server would send next. */
    var onCancel: (String) -> Unit = {}

    override suspend fun socket(url: String): RithmicWireSocket {
        require(url == gateway) { "unexpected gateway $url" }
        return FakeSocket().also { sockets += it }
    }
    override fun close() { closed = true }

    fun plant(infra: Int): FakeSocket = sockets.last { it.infra == infra }
    fun requests(template: Int) = requests.filter { it.templateId == template }
    fun pushRms(account: String, line: String?, peak: String?) = plant(RithmicEnums.INFRA_ORDER).push {
        int32(Rf.TEMPLATE_ID, Rt.ACCOUNT_RMS_UPDATES); string(Rf.ACCOUNT_ID, account); int32(Rf.UPDATE_BITS, RithmicEnums.RMS_UPDATE_AUTO_LIQ_CURRENT_VALUE)
        line?.let { string(Rf.AUTO_LIQ_THRESHOLD_CURRENT_VALUE, it) }; peak?.let { string(Rf.AUTO_LIQ_PEAK_BALANCE, it) }
    }

    inner class FakeSocket : RithmicWireSocket {
        private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
        var infra = 0
        var closedByClient = false
        var failHeartbeatSend = false
        val sent = mutableListOf<ProtoMessage>()
        override suspend fun send(bytes: ByteArray) { for (message in unframeMessages(bytes)) {
            if (failHeartbeatSend && message.templateId == Rt.REQUEST_HEARTBEAT) error("heartbeat send failed")
            sent += message; handle(this, message)
        } }
        override suspend fun receive(): ByteArray? = inbound.receiveCatching().getOrNull()
        override suspend fun close() { closedByClient = true; inbound.close() }
        fun push(build: ProtoWriter.() -> Unit) { inbound.trySend(frameMessage(ProtoWriter().apply(build).toByteArray())) }
        /** Simulates the server dropping the connection. */
        fun drop() { inbound.close() }
    }

    private fun productOf(symbol: String) = if (symbol == "MES" || symbol == "MES2") "MES" else symbol.dropLast(2)

    private fun handle(socket: FakeSocket, m: ProtoMessage, record: Boolean = true) {
        if (record) requests += m
        val id = m.userMsg()
        fun reply(template: Int, terminal: Boolean = true, codes: List<String> = listOf("0"), build: ProtoWriter.() -> Unit = {}) = socket.push {
            int32(Rf.TEMPLATE_ID, template)
            if (id != null) string(Rf.USER_MSG, id)
            if (terminal) strings(Rf.RP_CODE, codes) else string(Rf.RQ_HANDLER_RP_CODE, "0")
            build()
        }
        fun parts(template: Int, rows: List<ProtoWriter.() -> Unit>) {
            rows.forEach { row -> reply(template, terminal = false, build = row) }
            reply(template)
        }
        when (m.templateId) {
            Rt.REQUEST_SYSTEM_INFO -> reply(Rt.RESPONSE_SYSTEM_INFO) { strings(Rf.SYSTEM_NAME, systemNames) }
            Rt.REQUEST_LOGIN -> {
                socket.infra = m.int(Rf.INFRA_TYPE) ?: 0
                val rejection = loginRejection
                if (rejection != null) reply(Rt.RESPONSE_LOGIN, codes = listOf("7", rejection))
                else reply(Rt.RESPONSE_LOGIN) { double(Rf.HEARTBEAT_INTERVAL, 30.0); string(Rf.FCM_ID, "FCM1"); string(Rf.IB_ID, "IB1") }
                afterPlantLogin?.invoke(socket.infra)
            }
            Rt.REQUEST_HEARTBEAT -> socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_HEARTBEAT); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt()) }
            Rt.REQUEST_LOGOUT -> reply(Rt.RESPONSE_LOGOUT)
            Rt.REQUEST_LOGIN_INFO -> reply(Rt.RESPONSE_LOGIN_INFO) { string(Rf.FCM_ID, "FCM1"); string(Rf.IB_ID, "IB1"); int32(Rf.USER_TYPE, RithmicEnums.USER_TYPE_TRADER) }
            Rt.REQUEST_ACCOUNT_LIST -> accounts.forEachIndexed { index, account ->
                reply(Rt.RESPONSE_ACCOUNT_LIST, terminal = index == accounts.lastIndex) { string(Rf.ACCOUNT_ID, account); string(Rf.ACCOUNT_NAME, "Account $account"); string(Rf.ACCOUNT_CURRENCY, "USD"); autoLiqLines[account]?.let { string(Rf.AUTO_LIQ_THRESHOLD_CURRENT_VALUE, it) } }
            }
            Rt.REQUEST_TRADE_ROUTES -> reply(Rt.RESPONSE_TRADE_ROUTES) { if (tradeRoutesListed) { string(Rf.EXCHANGE, "CME"); string(Rf.TRADE_ROUTE, "simulator"); string(Rf.ROUTE_STATUS, "UP"); bool(Rf.IS_DEFAULT_ROUTE, true) } }
            Rt.REQUEST_SUBSCRIBE_ORDER_UPDATES -> reply(Rt.RESPONSE_SUBSCRIBE_ORDER_UPDATES)
            Rt.REQUEST_SUBSCRIBE_BRACKET_UPDATES -> reply(Rt.RESPONSE_SUBSCRIBE_BRACKET_UPDATES)
            Rt.REQUEST_SHOW_ORDERS -> {
                openOrders.forEach { order -> socket.push { int32(Rf.TEMPLATE_ID, Rt.EXCHANGE_ORDER_NOTIFICATION); bool(Rf.IS_SNAPSHOT, true); string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); order() } }
                reply(Rt.RESPONSE_SHOW_ORDERS)
            }
            Rt.REQUEST_SHOW_BRACKETS -> parts(Rt.RESPONSE_SHOW_BRACKETS, bracketTargets.map { (basket, level) -> { string(Rf.BASKET_ID, basket); string(Rf.TARGET_TICKS, level.first.toString()); string(Rf.TARGET_QUANTITY, level.second.toString()) } })
            Rt.REQUEST_SHOW_BRACKET_STOPS -> parts(Rt.RESPONSE_SHOW_BRACKET_STOPS, bracketStops.map { (basket, level) -> { string(Rf.BASKET_ID, basket); string(Rf.STOP_TICKS, level.first.toString()); string(Rf.STOP_QUANTITY, level.second.toString()) } })
            Rt.REQUEST_ACCOUNT_RMS_INFO -> if (rejectAccountRms) reply(Rt.RESPONSE_ACCOUNT_RMS_INFO, codes = listOf("13", "denied"))
            else reply(Rt.RESPONSE_ACCOUNT_RMS_INFO) {
                accountBuyLimit?.let { int32(Rf.BUY_LIMIT, it) }
                accountSellLimit?.let { int32(Rf.SELL_LIMIT, it) }
                string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); maxOrderQuantity?.let { int32(Rf.MAX_ORDER_QUANTITY, it.toInt()) }
                autoLiqCriteria?.let { string(Rf.AUTO_LIQUIDATE_CRITERIA, it) }; autoLiqThreshold?.let { double(Rf.AUTO_LIQUIDATE_THRESHOLD, it) }; autoLiqMaxMin?.let { double(Rf.AUTO_LIQUIDATE_MAX_MIN_BALANCE, it) }
                rmsLossLimit?.let { double(Rf.LOSS_LIMIT, it) }; rmsMinBalance?.let { double(Rf.MIN_ACCOUNT_BALANCE, it) }
            }
            Rt.REQUEST_ACCOUNT_RMS_UPDATES -> when (rmsUpdatesReply) {
                RmsUpdates.ACCEPT -> reply(Rt.RESPONSE_ACCOUNT_RMS_UPDATES)
                RmsUpdates.REJECT -> reply(Rt.RESPONSE_ACCOUNT_RMS_UPDATES, codes = listOf("9", "not supported"))
                RmsUpdates.SILENT -> {}
            }
            Rt.REQUEST_SHOW_FILL_HISTORY -> parts(Rt.RESPONSE_SHOW_FILL_HISTORY, fillHistoryOverride ?: if (!fillHistoryListed) emptyList() else listOf {
                string(Rf.FILL_ID, "H1"); string(Rf.BASKET_ID, "H-B1"); string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME")
                string(Rf.TRANSACTION_TYPE, "B"); int64(Rf.FILL_SIZE, 1); double(Rf.FILL_PRICE, 5480.0); int32(Rf.SSBOE, (FAKE_TIME / 1_000 - 3_600).toInt())
            })
            Rt.REQUEST_PNL_SNAPSHOT -> {
                positions.forEach { position -> socket.push { int32(Rf.TEMPLATE_ID, Rt.INSTRUMENT_PNL_UPDATE); bool(Rf.IS_SNAPSHOT, true); string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); position() } }
                socket.push {
                    int32(Rf.TEMPLATE_ID, Rt.ACCOUNT_PNL_UPDATE); bool(Rf.IS_SNAPSHOT, true); string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: "")
                    string(Rf.ACCOUNT_BALANCE, snapshotBalance); string(Rf.CASH_ON_HAND, snapshotBalance); string(Rf.OPEN_POSITION_PNL, "0"); string(Rf.DAY_PNL, "12.5"); string(Rf.DAY_CLOSED_PNL, snapshotDayClosed)
                    pnlMinBalance?.let { string(Rf.MIN_ACCOUNT_BALANCE, it) }; pnlLossPercent?.let { string(Rf.PERCENT_MAX_ALLOWABLE_LOSS, it) }
                    int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
                }
                reply(Rt.RESPONSE_PNL_SNAPSHOT)
            }
            Rt.REQUEST_PNL_UPDATES -> reply(Rt.RESPONSE_PNL_UPDATES)
            Rt.REQUEST_REFERENCE_DATA -> {
                if (silentReferenceData?.invoke(m) == true) return
                val symbol = m.str(Rf.SYMBOL) ?: ""
                val exchange = knownSymbols[symbol]
                if (m.str(Rf.EXCHANGE) in deniedExchanges) reply(Rt.RESPONSE_REFERENCE_DATA, codes = listOf("13", "permission denied"))
                else if (exchange == null || exchange != m.str(Rf.EXCHANGE)) reply(Rt.RESPONSE_REFERENCE_DATA, codes = listOf("7", "no data"))
                else reply(Rt.RESPONSE_REFERENCE_DATA) {
                    val product = symbol.dropLast(2)
                    string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange); string(Rf.SYMBOL_NAME, if (product == "MES") "Micro E-mini S&P 500" else "$product future"); string(Rf.PRODUCT_CODE, product)
                    string(Rf.INSTRUMENT_TYPE, "Future"); string(Rf.CURRENCY, "USD")
                    double(Rf.MIN_QPRICE_CHANGE, 0.25); double(Rf.MIN_FPRICE_CHANGE, 25.0); double(Rf.FTOQ_PRICE, 0.01); double(Rf.SINGLE_POINT_VALUE, 5.0)
                    string(Rf.EXPIRATION_DATE, if (symbol == "MESZ6") "20261218" else "20270319"); string(Rf.IS_TRADABLE, "true")
                }
            }
            Rt.REQUEST_SEARCH_SYMBOLS -> {
                val alias = if (frontMonthAlias) mapOf("MES" to "CME") else emptyMap()
                val wanted = m.str(Rf.EXCHANGE)
                val product = m.str(Rf.PRODUCT_CODE)
                val rows = (foreignListings + alias + knownSymbols).filter { (symbol, exchange) -> (wanted == null || exchange == wanted) && (product == null || productOf(symbol) == product) }
                parts(Rt.RESPONSE_SEARCH_SYMBOLS, rows.map { (symbol, exchange) -> {
                    string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange); string(Rf.PRODUCT_CODE, productOf(symbol)); string(Rf.INSTRUMENT_TYPE, "Future")
                    string(Rf.EXPIRATION_DATE, if (symbol == "MESZ6" || symbol == "MES") "20261218" else "20270319")
                } })
            }
            Rt.REQUEST_FRONT_MONTH -> when {
                m.str(Rf.EXCHANGE) in deniedExchanges -> reply(Rt.RESPONSE_FRONT_MONTH, codes = listOf("13", "permission denied"))
                frontMonthNoData -> reply(Rt.RESPONSE_FRONT_MONTH, codes = listOf("7", "no data"))
                else -> reply(Rt.RESPONSE_FRONT_MONTH) { string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, "CME"); string(Rf.TRADING_SYMBOL, "${m.str(Rf.SYMBOL)}$frontMonthSuffix"); string(Rf.TRADING_EXCHANGE, "CME"); bool(Rf.IS_FRONT_MONTH, true) }
            }
            Rt.REQUEST_PRODUCT_CODES -> parts(Rt.RESPONSE_PRODUCT_CODES, productCodes[m.str(Rf.EXCHANGE)].orEmpty().map { code -> { string(Rf.EXCHANGE, m.str(Rf.EXCHANGE) ?: ""); string(Rf.PRODUCT_CODE, code) } })
            Rt.REQUEST_PRODUCT_RMS_INFO -> if (rejectProductRms) reply(Rt.RESPONSE_PRODUCT_RMS_INFO, codes = listOf("13", "denied"))
            else parts(Rt.RESPONSE_PRODUCT_RMS_INFO, (productMaxOrder.keys + productSides.keys).map { code -> {
                string(Rf.PRODUCT_CODE, code)
                productMaxOrder[code]?.let { int32(Rf.MAX_ORDER_QUANTITY, it) }
                productSides[code]?.first?.let { int32(Rf.BUY_LIMIT, it) }
                productSides[code]?.second?.let { int32(Rf.SELL_LIMIT, it) }
                productCommission[code]?.let { double(Rf.COMMISSION_FILL_RATE, it) }
            } })
            Rt.REQUEST_MARKET_DATA_UPDATE -> {
                if (rejectQuoteSubscription && m.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE &&
                    (m.long(Rf.UPDATE_BITS) ?: 0L) and RithmicEnums.UPDATE_BBO.toLong() != 0L) {
                    reply(Rt.RESPONSE_MARKET_DATA_UPDATE, codes = listOf("13", "quote permission denied")); return
                }
                if (silentDepth && m.long(Rf.UPDATE_BITS) == RithmicEnums.UPDATE_ORDER_BOOK.toLong() && m.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE) return
                if (denyDepth && m.long(Rf.UPDATE_BITS) == RithmicEnums.UPDATE_ORDER_BOOK.toLong() && m.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE) {
                    reply(Rt.RESPONSE_MARKET_DATA_UPDATE, codes = listOf("13", "level 2 permission denied")); return
                }
                reply(Rt.RESPONSE_MARKET_DATA_UPDATE)
                val (bid, ask) = quote ?: return
                if (m.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE && (m.long(Rf.UPDATE_BITS) ?: 0L) and RithmicEnums.UPDATE_BBO.toLong() != 0L) socket.push {
                    int32(Rf.TEMPLATE_ID, Rt.BEST_BID_OFFER); string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, "CME")
                    uint32(Rf.PRESENCE_BITS, 3); double(Rf.BID_PRICE, bid); int32(Rf.BID_SIZE, 10); double(Rf.ASK_PRICE, ask); int32(Rf.ASK_SIZE, 12)
                    int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt()); int32(Rf.USECS, 250_000)
                }
            }
            Rt.REQUEST_TIME_BAR_UPDATE -> if (rejectTimeBarSubscription && m.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE)
                reply(Rt.RESPONSE_TIME_BAR_UPDATE, codes = listOf("13", "bar subscription denied"))
            else reply(Rt.RESPONSE_TIME_BAR_UPDATE)
            Rt.REQUEST_TICK_BAR_UPDATE -> reply(Rt.RESPONSE_TICK_BAR_UPDATE)
            Rt.REQUEST_TICK_BAR_REPLAY -> {
                if (m.int(Rf.BAR_TYPE) == 1 && m.has(Rf.USER_MAX_COUNT)) {
                    for (row in tickRows(m)) reply(Rt.RESPONSE_TICK_BAR_REPLAY, terminal = false, build = row)
                    reply(Rt.RESPONSE_TICK_BAR_REPLAY, codes = listOf(tickResponseCode))
                    return
                }
                if (m.int(Rf.BAR_TYPE) == 1) {
                    if (denyTapeHistory) reply(Rt.RESPONSE_TICK_BAR_REPLAY, codes = listOf("13", "history denied"))
                    else {
                        for (row in tapeRows) reply(Rt.RESPONSE_TICK_BAR_REPLAY, terminal = false) { row() }
                        reply(Rt.RESPONSE_TICK_BAR_REPLAY)
                    }
                    return
                }
                if (silentRangeReplay?.invoke(m) == true) { heldReplays.add(socket to m); return }
                val symbol = m.str(Rf.SYMBOL) ?: ""
                val width = m.str(RangeBarFields.SPECIFIER) ?: ""
                val provided = rangeReplayRows
                if (provided == null) {
                    // Two bars open within the same millisecond but have separate first-trade sequences.
                    for (index in 0..1) reply(Rt.RESPONSE_TICK_BAR_REPLAY, terminal = false) {
                        rangeTestBar(symbol, width, (FAKE_TIME / 1_000).toInt() - 65, index, "history$index", 5500.75)
                    }
                } else {
                    val start = m.int(Rf.START_INDEX) ?: 0
                    val end = m.int(Rf.FINISH_INDEX) ?: Int.MAX_VALUE
                    val max = m.int(Rf.USER_MAX_COUNT) ?: Int.MAX_VALUE
                    provided.filter { it.first in start..end }.takeLast(max).forEach { (seconds, sequence) ->
                        reply(Rt.RESPONSE_TICK_BAR_REPLAY, terminal = false) { rangeTestBar(symbol, width, seconds, 0, sequence, 5500.75) }
                    }
                }
                reply(Rt.RESPONSE_TICK_BAR_REPLAY)
            }
            Rt.REQUEST_TIME_BAR_REPLAY -> {
                if (rejectTimeReplay?.invoke(m) == true) {
                    val reason = if (rejectTimeReplayCode == "14") "unknown request" else "history permission denied"
                    reply(Rt.RESPONSE_TIME_BAR_REPLAY, codes = listOf(rejectTimeReplayCode, reason)); return
                }
                if (silentTimeReplay?.invoke(m) == true) { heldReplays.add(socket to m); return }
                val symbol = m.str(Rf.SYMBOL) ?: ""
                val alias = frontMonthAlias && symbol == "MES"
                // The answer the real server gives for an expired month, and on a system without an alias.
                if (!alias && symbol !in knownSymbols) { reply(Rt.RESPONSE_TIME_BAR_REPLAY, codes = listOf("7", "reference data not available")); return }
                // Second bars count their period in seconds, minute bars in minutes.
                val seconds = m.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND
                if (seconds && silentSecondReplay) return
                val period = (m.int(Rf.BAR_PERIOD) ?: 1) * if (seconds) 1L else 60L
                if (malformedTimeReplay?.invoke(m) == true) {
                    val lastClose = historyNow() / 1_000 / period * period
                    parts(Rt.RESPONSE_TIME_BAR_REPLAY, listOf(
                        { int32(Rf.BAR_MARKER, (lastClose - period).toInt()); double(Rf.OPEN_PRICE, 5499.0)
                          double(Rf.HIGH_PRICE, 5501.0); double(Rf.CLOSE_PRICE, 5500.0) },
                        { int32(Rf.BAR_MARKER, lastClose.toInt()); double(Rf.OPEN_PRICE, 5499.0)
                          double(Rf.HIGH_PRICE, 5501.0); double(Rf.LOW_PRICE, 5498.5); double(Rf.CLOSE_PRICE, 5500.0) }
                    ))
                    return
                }
                val override = replayOverride?.invoke(m)
                if (override != null) {
                    parts(Rt.RESPONSE_TIME_BAR_REPLAY, override.map { bar -> {
                        string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
                        int32(Rf.BAR_TYPE, m.int(Rf.BAR_TYPE) ?: RithmicEnums.BAR_MINUTE)
                        string(Rf.BAR_PERIOD, (m.int(Rf.BAR_PERIOD) ?: 1).toString())
                        int32(Rf.BAR_MARKER, if (m.int(Rf.BAR_TYPE) == RithmicEnums.BAR_DAILY)
                            yyyymmdd(bar.timeMs) else (bar.timeMs / 1_000 + period).toInt())
                        double(Rf.OPEN_PRICE, bar.open / 100.0); double(Rf.HIGH_PRICE, bar.high / 100.0)
                        double(Rf.LOW_PRICE, bar.low / 100.0); double(Rf.CLOSE_PRICE, bar.close / 100.0)
                        bar.volume?.let { int64(Rf.BAR_VOLUME, it) }
                    } })
                    return
                }
                val lastClose = historyNow() / 1_000 / period * period
                val wanted = ((if (alias) aliasBars else bars) downTo 1).filter { back ->
                    val marker = lastClose - (back - 1) * period
                    !filterHistoryRange || marker in (m.int(Rf.START_INDEX) ?: 0).toLong()..(m.int(Rf.FINISH_INDEX) ?: Int.MAX_VALUE).toLong()
                }.take(maxHistoryReplyBars)
                parts(Rt.RESPONSE_TIME_BAR_REPLAY, wanted.map { back -> {
                    string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, "CME"); int32(Rf.BAR_TYPE, if (seconds) RithmicEnums.BAR_SECOND else RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, (if (seconds) period else period / 60).toString())
                    int32(Rf.BAR_MARKER, (lastClose - (back - 1) * period).toInt()); int64(Rf.BAR_VOLUME, 100L * back)
                    double(Rf.OPEN_PRICE, 5499.0); double(Rf.HIGH_PRICE, 5501.0); double(Rf.LOW_PRICE, 5498.5); double(Rf.CLOSE_PRICE, 5500.0)
                } })
            }
            Rt.REQUEST_NEW_ORDER, Rt.REQUEST_BRACKET_ORDER -> {
                val response = if (m.templateId == Rt.REQUEST_NEW_ORDER) Rt.RESPONSE_NEW_ORDER else Rt.RESPONSE_BRACKET_ORDER
                when (orderReply) {
                    OrderReply.SILENT -> {}
                    OrderReply.ACCEPT_WITHOUT_BASKET -> {
                        socket.push {
                            int32(Rf.TEMPLATE_ID, Rt.RITHMIC_ORDER_NOTIFICATION); string(Rf.BASKET_ID, "B${++baskets}"); string(Rf.USER_TAG, m.str(Rf.USER_TAG) ?: "")
                            string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, m.str(Rf.EXCHANGE) ?: "")
                            string(Rf.STATUS, "open"); int32(Rf.TRANSACTION_TYPE, m.int(Rf.TRANSACTION_TYPE) ?: 0); int32(Rf.QUANTITY, m.int(Rf.QUANTITY) ?: 0); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
                        }
                        reply(response)
                    }
                    OrderReply.REJECT -> reply(response, codes = listOf("9", "RMS: quantity exceeds limit"))
                    OrderReply.ACCEPT -> {
                        // As on the real server: the basket id on a part of its own, then a terminal part without it.
                        val basket = "B${++baskets}"
                        beforeEntryReceipt(basket)
                        reply(response, terminal = false) { string(Rf.BASKET_ID, basket); string(Rf.USER_TAG, m.str(Rf.USER_TAG) ?: "") }
                        reply(response)
                        socket.push {
                            int32(Rf.TEMPLATE_ID, Rt.RITHMIC_ORDER_NOTIFICATION); string(Rf.BASKET_ID, basket); string(Rf.USER_TAG, m.str(Rf.USER_TAG) ?: "")
                            string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, m.str(Rf.EXCHANGE) ?: "")
                            string(Rf.STATUS, "open"); int32(Rf.NOTIFY_TYPE, 13); int32(Rf.TRANSACTION_TYPE, m.int(Rf.TRANSACTION_TYPE) ?: 0); int32(Rf.QUANTITY, m.int(Rf.QUANTITY) ?: 0)
                            int32(Rf.PRICE_TYPE, m.int(Rf.PRICE_TYPE) ?: 0); m.double(Rf.PRICE)?.let { double(Rf.PRICE, it) }; m.double(Rf.TRIGGER_PRICE)?.let { double(Rf.TRIGGER_PRICE, it) }
                            int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
                        }
                    }
                }
            }
            Rt.REQUEST_OCO_ORDER -> {
                if (orderReply == OrderReply.REJECT) { reply(Rt.RESPONSE_OCO_ORDER, codes = listOf("9", "OCO rejected")); return }
                fun ints(field: Int) = m.values(field).map { (it as ProtoValue.Varint).value.toInt() }
                fun doubles(field: Int) = m.values(field).map { Double.fromBits((it as ProtoValue.Fixed64).value) }
                val ids = m.strings(Rf.SYMBOL).map { "B${++baskets}" }
                reply(Rt.RESPONSE_OCO_ORDER, terminal = false) { strings(Rf.BASKET_ID, ids) }
                reply(Rt.RESPONSE_OCO_ORDER)
                ids.forEachIndexed { leg, basket ->
                    socket.push {
                        int32(Rf.TEMPLATE_ID, Rt.RITHMIC_ORDER_NOTIFICATION); string(Rf.BASKET_ID, basket); string(Rf.USER_TAG, m.strings(Rf.USER_TAG)[leg])
                        string(Rf.ACCOUNT_ID, m.str(Rf.ACCOUNT_ID) ?: ""); string(Rf.SYMBOL, m.strings(Rf.SYMBOL)[leg]); string(Rf.EXCHANGE, m.strings(Rf.EXCHANGE)[leg])
                        string(Rf.STATUS, "open"); int32(Rf.TRANSACTION_TYPE, ints(Rf.TRANSACTION_TYPE)[leg]); int32(Rf.QUANTITY, ints(Rf.QUANTITY)[leg])
                        int32(Rf.PRICE_TYPE, ints(Rf.PRICE_TYPE)[leg]); double(Rf.PRICE, doubles(Rf.PRICE)[leg]); double(Rf.TRIGGER_PRICE, doubles(Rf.TRIGGER_PRICE)[leg])
                        string(Rf.LINKED_BASKET_IDS, ids[1 - leg]); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
                    }
                }
            }
            Rt.REQUEST_MODIFY_ORDER -> if (rejectQuantityEdit) reply(Rt.RESPONSE_MODIFY_ORDER, codes = listOf("9", "quantity rejected"))
                else reply(Rt.RESPONSE_MODIFY_ORDER) { string(Rf.BASKET_ID, m.str(Rf.BASKET_ID) ?: "") }
            Rt.REQUEST_CANCEL_ORDER -> { reply(Rt.RESPONSE_CANCEL_ORDER) { string(Rf.BASKET_ID, m.str(Rf.BASKET_ID) ?: "") }; onCancel(m.str(Rf.BASKET_ID) ?: "") }
            Rt.REQUEST_UPDATE_STOP_LEVEL -> reply(Rt.RESPONSE_UPDATE_STOP_LEVEL)
            Rt.REQUEST_UPDATE_TARGET_LEVEL -> reply(Rt.RESPONSE_UPDATE_TARGET_LEVEL)
            Rt.REQUEST_EXIT_POSITION -> reply(Rt.RESPONSE_EXIT_POSITION) { string(Rf.SYMBOL, m.str(Rf.SYMBOL) ?: ""); string(Rf.EXCHANGE, m.str(Rf.EXCHANGE) ?: "") }
            else -> reply(Rt.REJECT, codes = listOf("5", "unsupported template ${m.templateId}"))
        }
    }

    /** Pushes an order notification on the order plant, as the server does after a modify, cancel or fill. */
    fun notifyOrder(basket: String, status: String, build: ProtoWriter.() -> Unit = {}) = plant(RithmicEnums.INFRA_ORDER).push {
        int32(Rf.TEMPLATE_ID, Rt.RITHMIC_ORDER_NOTIFICATION); string(Rf.BASKET_ID, basket); string(Rf.STATUS, status); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt()); build()
    }

    fun fill(basket: String, fillId: String, side: Int, size: Int, price: Double, originalBasket: String? = null, priceType: Int = RithmicEnums.PRICE_MARKET, origPriceType: Int = 0) = plant(RithmicEnums.INFRA_ORDER).push {
        int32(Rf.TEMPLATE_ID, Rt.EXCHANGE_ORDER_NOTIFICATION); int32(Rf.NOTIFY_TYPE, RithmicEnums.NOTIFY_FILL); string(Rf.BASKET_ID, basket); string(Rf.ACCOUNT_ID, "ACC1")
        string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME"); string(Rf.STATUS, "complete"); string(Rf.COMPLETION_REASON, "F")
        int32(Rf.TRANSACTION_TYPE, side); int32(Rf.QUANTITY, size); int32(Rf.PRICE_TYPE, priceType); originalBasket?.let { string(Rf.ORIGINAL_BASKET_ID, it) }
        if (origPriceType != 0) int32(Rf.ORIG_PRICE_TYPE, origPriceType)
        string(Rf.FILL_ID, fillId); int32(Rf.FILL_SIZE, size); double(Rf.FILL_PRICE, price); int32(Rf.TOTAL_FILL_SIZE, size); double(Rf.AVG_FILL_PRICE, price)
        int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
    }

    fun position(net: Int, avg: Double, pnl: String = "0") = plant(RithmicEnums.INFRA_PNL).push {
        int32(Rf.TEMPLATE_ID, Rt.INSTRUMENT_PNL_UPDATE); string(Rf.ACCOUNT_ID, "ACC1"); string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME")
        int32(Rf.NET_QUANTITY, net); if (net == 0) { int32(Rf.FILL_BUY_QTY, 1); int32(Rf.FILL_SELL_QTY, 1) }
        double(Rf.AVG_OPEN_FILL_PRICE, avg); string(Rf.OPEN_POSITION_PNL, pnl); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
    }
}

internal fun ProtoWriter.rangeTestBar(symbol: String, specifier: String, seconds: Int, micros: Int, sequence: String, close: Double) {
    rangeBarIdentity(symbol, "CME", specifier)
    int32(RangeBarFields.BAR_SECONDS, seconds); int32(RangeBarFields.BAR_USECS, micros)
    int32(RangeBarFields.BAR_SECONDS, seconds + 1); int32(RangeBarFields.BAR_USECS, micros)
    string(RangeBarFields.SEQUENCE, sequence)
    double(Rf.OPEN_PRICE, 5500.0); double(Rf.HIGH_PRICE, 5503.0)
    double(Rf.LOW_PRICE, 5499.0); double(Rf.CLOSE_PRICE, close)
    int64(RangeBarFields.VOLUME, 120)
}

/** Open limit entry snapshot row for [FakeRithmicServer.openOrders]. */
internal fun limitEntry(basket: String, side: Int, quantity: Int, price: Double, originalBasket: String? = null, priceType: Int = RithmicEnums.PRICE_LIMIT): ProtoWriter.() -> Unit = {
    string(Rf.BASKET_ID, basket); string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME"); string(Rf.STATUS, "open")
    int32(Rf.TRANSACTION_TYPE, side); int32(Rf.QUANTITY, quantity); int32(Rf.PRICE_TYPE, priceType)
    if (priceType == RithmicEnums.PRICE_LIMIT) double(Rf.PRICE, price) else double(Rf.TRIGGER_PRICE, price)
    originalBasket?.let { string(Rf.ORIGINAL_BASKET_ID, it) }
    int32(Rf.SSBOE, (FAKE_TIME / 1_000 - 600).toInt())
}

internal fun positionRow(net: Int, avg: Double, pnl: String = "0"): ProtoWriter.() -> Unit = {
    string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME"); int32(Rf.NET_QUANTITY, net); double(Rf.AVG_OPEN_FILL_PRICE, avg); string(Rf.OPEN_POSITION_PNL, pnl)
    int32(Rf.SSBOE, (FAKE_TIME / 1_000 - 900).toInt())
}
