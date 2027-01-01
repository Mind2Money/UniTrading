package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Account-scoped snapshots. Implementations keep IO off the broker and UI threads. */
interface RithmicPfStore {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String)
}

// Only the selected, authenticated system and the server's FCM/IB fields identify a firm.
// Do not infer a plan, evaluation size, active stage or the firm from the account name.
private val firms = listOf(
    "LucidTrading", "Apex", "BluSky", "Bulenox", "BoxcarTrading", "DayTraders.com",
    "Leeloo Trading", "MES Capital", "FundedFuturesNetwork", "TheTradingPit",
    "Neurostreet Funding", "PropShopTrader", "4PropTrader", "10XFutures",
    "ThriveTrading", "LegendsTrading", "Earn2Trade", "Profit Trade",
    "TakeProfitTrader", "FundedNext", "Topstep", "MyFundedFutures", "TradeDay",
).associateBy { it.lowercase().replace(" ", "") } + mapOf("apextraderfunding" to "Apex")

internal fun rithmicFirm(credentials: RithmicCredentials, fcm: String, ib: String): String? {
    if (credentials.environment == RithmicEnvironment.TEST) return null
    val names = listOf(credentials.systemName, fcm, ib).mapNotNull {
        firms[it.trim().lowercase().replace(" ", "")]
    }.distinct()
    return names.singleOrNull()
}

internal fun pfStorageKey(credentials: RithmicCredentials, firm: String, fcm: String, ib: String,
    account: AccountInfo): String = listOf(credentials.environment.wire, firm, credentials.systemName.trim(),
    credentials.user.trim(), fcm, ib, account.id, account.name, account.currency).joinToString("") { "${it.length}:$it" }

private val rootPattern = Regex("[A-Z0-9]{1,10}")
private val indexPairs = mapOf("MNQ" to "NQ", "MES" to "ES", "M2K" to "RTY", "MYM" to "YM")

/** A subset of the RMS tables. Never persist the result of an exposure calculation, a
 * manual ratio, fees, price, balance, orders, or a position. Zero directional limits matter. */
internal data class PfBaseline(val account: RmsLimits, val products: Map<String, RmsLimits>) {
    private fun RmsLimits.array() = buildJsonArray {
        for (n in listOf(single, buy, sell)) add(n?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun encode(key: String) = buildJsonObject {
        put("version", 1)
        put("owner", key.hashCode())
        put("account", account.array())
        putJsonObject("products") { products.forEach { (root, row) -> put(root, row.array()) } }
    }.toString()

    fun book() = RmsBook(account, products.mapValues { ProductRms(it.value) })

    companion object {
        fun from(book: RmsBook): PfBaseline? {
            if (book.incomplete || book.products.size > 2048) return null
            val rows = book.products.filterKeys { rootPattern.matches(it) }.mapValues { it.value.limits }
            if (book.account.buy == null && book.account.sell == null &&
                rows.values.none { it.buy != null || it.sell != null }) return null
            return PfBaseline(book.account, rows)
        }

        fun decode(text: String, key: String): PfBaseline? = runCatching {
            require(text.length in 1..131072)
            val obj = Json.parseToJsonElement(text).jsonObject
            require(obj["version"] == JsonPrimitive(1) && obj["owner"] == JsonPrimitive(key.hashCode()))
            fun limits(row: JsonElement): RmsLimits {
                val fields = row.jsonArray
                require(fields.size == 3)
                fun value(i: Int): Long? {
                    val v = fields[i].jsonPrimitive
                    if (v == JsonNull) return null
                    require(!v.isString && v.long in 0..Int.MAX_VALUE.toLong())
                    if (i == 0) require(v.long > 0)
                    return v.long
                }
                return RmsLimits(value(0), value(1), value(2))
            }
            val products = obj.getValue("products").jsonObject
            require(products.size <= 2048)
            PfBaseline(limits(obj.getValue("account")), products.mapValues { (code, data) ->
                require(rootPattern.matches(code))
                limits(data)
            })
        }.getOrNull()
    }
}

/**
 * In Lucid's simulated equity indices, permit a sibling reference only when a complete
 * Mini/Micro pair in this side's table verifies the 1:10 pool. A conflicting pair, a
 * product cap or a single-order ceiling always wins. Never project this onto Live, a
 * different firm, commodities or a manual conversion. No derived row enters rmsBooks.
 */
internal fun RmsBook.pfProjection(firm: String, environment: RithmicEnvironment): RmsBook {
    if (incomplete || manual != null || firm != "LucidTrading" || environment != RithmicEnvironment.PAPER)
        return this
    fun group(side: Side): Long? {
        val base = account.side(side)?.takeIf { it in 1..Int.MAX_VALUE / 10L } ?: return null
        var pair = false
        for ((small, large) in indexPairs) {
            val mini = products[large]?.limits?.side(side)
            val micro = products[small]?.limits?.side(side)
            if (mini != null && mini != base || micro != null && micro != base * 10) return null
            if (mini == base && micro == base * 10) pair = true
        }
        return (base * 10).takeIf { pair }
    }
    val buy = group(Side.BUY)
    val sell = group(Side.SELL)
    if (buy == null && sell == null) return this
    val projected = products.toMutableMap()
    for (root in indexPairs.keys) {
        val prior = products[root]?.limits ?: RmsLimits()
        projected[root] = ProductRms(prior.copy(buy = prior.buy ?: buy, sell = prior.sell ?: sell))
    }
    return copy(products = projected)
}

internal class RithmicPfLimits(
    private val scope: CoroutineScope, private val lock: Mutex, private val store: RithmicPfStore,
) {
    class Account(val firm: String, val key: String, val environment: RithmicEnvironment) {
        var version = 0L
        var riskEpoch = 0L
        var reviewedDay: Long? = null
        var live: RmsBook? = null
        var history: PfBaseline? = null
        var historicalBook: RmsBook? = null
        var invalid = false
        var writeFailed = false
        var loaded = false
        var unsaved: PfBaseline? = null
        // Execution and P&L travel on different plants. Neither half releases capacity.
        val unmatched = mutableMapOf<String, Long>()
        var uncertain = false
        val settled get() = unmatched.isEmpty() && !uncertain
        fun match(symbol: String, delta: Long) {
            if (delta == 0L || uncertain) return
            if (unmatched.size >= 512 || delta !in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE) {
                uncertain = true
                return
            }
            val next = (unmatched[symbol] ?: 0L) + delta
            if (next == 0L) unmatched.remove(symbol) else unmatched[symbol] = next
        }
    }
    data class Stamp(val slot: Account, val version: Long, val riskEpoch: Long)
    private val accounts = mutableMapOf<String, Account>()
    private data class Save(val slot: Account, val baseline: PfBaseline?)
    private val writes = Channel<Save>(Channel.UNLIMITED)
    private var writer: Job? = null
    private var closed = false
    val changes = MutableStateFlow(0L)
    fun changed() { changes.value++ }
    fun get(id: String) = accounts[id]
    fun stamp(id: String) = accounts[id]?.let { Stamp(it, it.version, it.riskEpoch) }
    private var nextDayCheck = 0L

    // Lucid can change an account's scale at a session boundary. Downgrade the
    // display on rollover without scheduling a refresh on the order connection.
    fun checkSession(time: Long) {
        if (time < nextDayCheck || accounts.isEmpty()) return
        nextDayCheck = time + 30_000
        val day = tradingDateMarker("@ES",time) ?: return
        for (slot in accounts.values) if (slot.live != null && slot.reviewedDay != day) {
            slot.live = null
            slot.unsaved = null
            changed()
        }
    }

    /** Called only after the authenticated account list. Loading, encoding and disk writes
     * are background work, with no read or write awaited by a trading command. */
    fun bind(credentials: RithmicCredentials, fcm: String, ib: String, rows: List<AccountInfo>) {
        accounts.clear()
        changed()
        val firm = rithmicFirm(credentials, fcm, ib) ?: return
        for (row in rows) {
            val slot = Account(firm, pfStorageKey(credentials, firm, fcm, ib, row), credentials.environment)
            accounts[row.id] = slot
            scope.launch {
                val restored = try {
                    withTimeoutOrNull(4_000) { store.read(slot.key)?.let { PfBaseline.decode(it, slot.key) } }
                } catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
                val history = restored?.book()?.pfProjection(slot.firm, slot.environment)
                lock.withLock {
                    if (closed || accounts[row.id] !== slot || slot.invalid || slot.loaded) return@withLock
                    slot.loaded = true
                    slot.history = restored
                    slot.historicalBook = history
                    slot.unsaved?.let { persist(slot, it) }
                    changed()
                }
            }
        }
    }

    fun touch(id: String) {
        val slot = accounts[id] ?: return
        slot.version++
        // A delayed restore must not commit a candidate after new exposure appeared.
        slot.unsaved = null
        changed()
    }

    fun invalidate(id: String) {
        val slot = accounts[id] ?: return
        touch(id)
        slot.riskEpoch++
        if (slot.invalid) return
        slot.invalid = true
        slot.live = null
        slot.loaded = true
        slot.history = null
        slot.historicalBook = null
        enqueue(slot, null)
    }

    /** Caller checks both raw and published exposure at both ends of every refresh. */
    fun accept(id: String, book: RmsBook, before: Stamp, flatAtEnd: Boolean, time: Long) {
        val slot = accounts[id] ?: return
        if (before.slot !== slot || before.riskEpoch != slot.riskEpoch) return
        slot.unsaved = null
        val baseline = PfBaseline.from(book)
        if (baseline != null) slot.invalid = false
        slot.reviewedDay = tradingDateMarker("@ES",time)
        // A disk projection can be reused for the current session only after exact
        // agreement with this login's account and product limits, including both sides.
        slot.live = when {
            baseline == null -> null
            book.manual == null && slot.history == baseline && slot.historicalBook != null -> slot.historicalBook
            else -> book.pfProjection(slot.firm, slot.environment)
        }
        if (baseline != null && flatAtEnd && slot.settled && before.version == slot.version) {
            if (slot.loaded) persist(slot, baseline) else slot.unsaved = baseline
        }
        changed()
    }

    private fun persist(slot: Account, baseline: PfBaseline) {
        slot.unsaved = null
        if (slot.history == baseline && !slot.writeFailed) return
        slot.history = baseline
        slot.historicalBook = baseline.book().pfProjection(slot.firm, slot.environment)
        enqueue(slot, baseline)
    }

    private fun enqueue(slot: Account, baseline: PfBaseline?) {
        if (closed) return
        if (writer == null) writer = scope.launch {
            for ((record, data) in writes) {
                val failed = try {
                    val text = data?.encode(record.key) ?: "{}"
                    withTimeoutOrNull(5_000) { store.write(record.key, text); true } != true
                } catch (_: Exception) { currentCoroutineContext().ensureActive(); true }
                lock.withLock {
                    if (record.history === data && record.writeFailed != failed) {
                        record.writeFailed = failed
                        changed()
                    }
                }
            }
        }
        writes.trySend(Save(slot,baseline))
    }

    fun close() { closed = true; writes.close() }
    suspend fun drain() { writer?.join() }
}

/** Immutable inputs captured together under the adapter mutex. Perform the portfolio
 * arithmetic afterwards, only while there is a reader, never in the execution queue. */
internal class PfReferenceInput(
    private val firm: String, private val symbol: String, private val side: Side,
    private val snapshot: AccountSnapshot, private val current: RmsBook, private val live: RmsBook?,
    private val history: RmsBook?, private val writeFailed: Boolean,
) {
    fun project(): CapacityReference? {
        val root = rmsRoot(null, symbol)
        if (root == symbol || root in setOf("NNQ", "NES", "NDOW", "N2K")) return null
        val request = OrderRequest(symbol, side, OrderKind.MARKET, 100)
        val suffix = if (writeFailed) " · 本次会话有效" else ""
        if (live == null) {
            // An unsuccessful account/product refresh must never promote disk data
            // to an active ceiling. A changed observed limit invalidates even this hint.
            val prior = history ?: return null
            val old = prior.info(root, side)
            val fresh = current.info(root, side)
            if (fresh.accountSide != null && fresh.accountSide != old.accountSide ||
                fresh.productSide != null && fresh.productSide != old.productSide ||
                fresh.maxOrder != null && old.maxOrder != null && fresh.maxOrder < old.maxOrder) return null
            if (old.accountSide == null && old.productSide == null ||
                old.micro && old.detected == null && old.productSide == null) return null
            val quantity = prior.capacity(AccountSnapshot(snapshot.accountId,0),request,{ rmsRoot(null,it) })
                .maximumLotsHundredths?.div(100) ?: return null
            return CapacityReference("RITHMIC_PF_HISTORY", "$firm · 历史空仓上限 ${quantity} 张，仅供参考$suffix")
        }
        if (root !in live.products && root !in indexPairs.values) return null
        val rule = live.info(root, side)
        if (rule.accountSide == null && rule.productSide == null ||
            rule.micro && rule.applied == null && rule.productSide == null ||
            snapshot.positions.any { it.symbol == symbol && it.side != side } ||
            snapshot.orders.any { it.role == OrderRole.UNRESOLVED }) return null
        // Do not guess a risk weight for a micro in a different product family.
        fun unknown(other: String): Boolean {
            val code = rmsRoot(null,other)
            val peer = live.info(code,side)
            return code !in live.products && code !in indexPairs.values ||
                peer.micro && peer.applied == null && code != root
        }
        if (snapshot.positions.any { unknown(it.symbol) } ||
            snapshot.orders.any { !it.isProtection && !it.reduceOnly && unknown(it.request.symbol) }) return null
        val qty = live.capacity(snapshot,request,{ rmsRoot(null,it) }).maximumLotsHundredths?.div(100) ?: return null
        // If a sibling estimate differs from the existing per-ticket limit, distinguish
        // the pool estimate. Never imply the larger quantity can be submitted.
        val differs = live !== current && current.capacity(snapshot,request,{ rmsRoot(null,it) })
            .maximumLotsHundredths?.div(100) != qty
        val label = if (differs) "本地估算 ${qty} 张，仅供参考" else "本地估算可开 ${qty} 张"
        return CapacityReference("RITHMIC_PF_LOCAL", "$firm · $label$suffix", qty)
    }
}
