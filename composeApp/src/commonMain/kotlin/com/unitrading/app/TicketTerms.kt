package com.unitrading.app

import com.unitrading.broker.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

internal enum class TicketUnit(val label: String) { PRICE("价格"), TICKS("Ticks"), CASH("金额"), R("盈亏比 R") }

/** The price controls live in OrderDraft. Relative instructions belong to the reviewed order only. */
@kotlinx.serialization.Serializable
internal data class TicketTerms(
    val risk: String? = null, val ceiling: String = "",
    val sl: TicketUnit = TicketUnit.PRICE, val stop: String = "",
    val tp: TicketUnit = TicketUnit.PRICE, val target: String = "",
) {
    val active get() = risk != null || sl != TicketUnit.PRICE || tp != TicketUnit.PRICE
    fun brackets(saved: AccountBrackets, spec: Instrument): AccountBrackets {
        if (saved.enabled || risk == null) return saved
        // Keep a partially typed risk order in sizing mode. Never fall through to manual size.
        return AccountBrackets(sizingRisk = riskAmount(risk) ?: 0L,
            sizingMaxLots = spec.parseQuantity(ceiling)?.takeIf { it in spec.minLotsHundredths..spec.maxLotsHundredths &&
                spec.lotStepHundredths > 0 && it % spec.lotStepHundredths == 0L })
    }

    fun price(input: OrderRequest, spec: Instrument, currency: String, quote: Quote?, rule: AccountRiskRule,
        snapshot: AccountSnapshot, hedging: Boolean, capacity: Long?): OrderRequest {
        val saved = rule.brackets
        require(!saved.enabled || risk == null) { "子账户已有保护规则，请重新检查" }
        require(!(saved.controls(true) && sl != TicketUnit.PRICE || saved.controls(false) && tp != TicketUnit.PRICE)) { "子账户已接管保护价格" }
        val settings = brackets(saved, spec)
        val effective = rule.copy(brackets = settings)
        if (newOrderExposure(snapshot, hedging, input).reduces) {
            effective.reductionRefusal(snapshot, hedging, input)?.let { throw IllegalArgumentException(it) }
            return input.copy(stopLoss = null, takeProfit = null)
        }
        if (risk != null) {
            require(riskAmount(risk) != null) { "请填写有效风险金额" }
            require(settings.sizingMaxLots != null && settings.valid()) { "请填写符合步长的单笔上限" }
        }
        require(settings.sizingRisk == null || sl != TicketUnit.CASH) { "按风险计算手数需要止损跳数或价格" }
        val entry = input.entryPrice ?: (if (input.side == Side.BUY) quote?.ask else quote?.bid)
        require(entry != null && entry > 0 && spec.tickSize > 0 && entry % spec.tickSize == 0L) { "等待有效入场价" }
        fun level(ticks: Long, loss: Boolean): Long {
            require(ticks >= maxOf(1L, spec.minStopTicks)) { "保护距离不足最小跳数" }
            val distance = checkedMultiply(ticks, spec.tickSize)
            return checkedAdd(entry, if ((input.side == Side.BUY) == loss) -distance else distance)
                .also { require(it > 0) { "保护价格无效" } }
        }
        fun cash(text: String) = requireNotNull(riskAmount(text)) { "请填写有效的保护金额" }
        fun ticks(text: String) = requireNotNull(text.toLongOrNull()) { "请输入整数跳数" }
        // An empty optional amount or distance means no stop. A non-empty invalid value
        // must fail validation. Relative legs never inherit a hidden absolute stop.
        val stopped = if (sl != TicketUnit.PRICE && stop.isBlank()) {
            require(settings.sizingRisk == null) { "按风险计算手数需要填写止损" }
            require(tp != TicketUnit.R) { "按盈亏比止盈需要填写止损" }
            input.copy(stopLoss = null)
        } else when (sl) {
            TicketUnit.PRICE -> input
            TicketUnit.TICKS -> input.copy(stopLoss = level(ticks(stop), true))
            TicketUnit.CASH -> AccountBrackets(loss = cash(stop)).prices(input, spec, currency, quote)
            TicketUnit.R -> throw IllegalArgumentException("止损不能选择盈亏比")
        }
        val sized = effective.bracketed(stopped, spec, currency, quote, snapshot, hedging, capacity)
        return when (tp) {
            TicketUnit.PRICE -> sized
            TicketUnit.TICKS -> sized.copy(takeProfit = level(ticks(target), false))
            TicketUnit.CASH -> AccountBrackets(profit = cash(target)).prices(sized, spec, currency, quote)
            TicketUnit.R -> {
                val price = requireNotNull(sized.stopLoss) { "按盈亏比止盈需要填写止损" }
                val diff = if (input.side == Side.BUY) entry - price else price - entry
                require(price > 0 && diff > 0 && diff % spec.tickSize == 0L) { "请检查止损价" }
                val ratio = requireNotNull(parseFixed(target, 2)?.takeIf { it > 0 }) { "请填写有效盈亏比" }
                val scaled = checkedMultiply(diff / spec.tickSize, ratio)
                sized.copy(takeProfit = level(checkedAdd(scaled, 99) / 100, false))
            }
        }
    }
}

/** Recheck after waiting for the account command lock. Reject a changed ticket, never increase size. */
internal class TicketReview(val input: OrderRequest, val terms: TicketTerms, val spec: Instrument,
    val saved: AccountBrackets, val reducing: Boolean, val accountId: String, val login: BrokerPlugin, private val reviewed: OrderRequest,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TicketReview>
    fun checked(order: OrderRequest, broker: BrokerPlugin, account: AccountInfo, rule: AccountRiskRule,
        snapshot: AccountSnapshot, quote: Quote?): OrderRequest {
        require(order == reviewed) { "订单内容已变化，请重新检查" }
        require(broker === login && account.id == accountId && snapshot.accountId == accountId && rule.brackets == saved &&
            snapshot.holdingsComplete && order.symbol == input.symbol &&
            newOrderExposure(snapshot, broker.capabilities.hedging, input).reduces == reducing) { "账户、持仓或保护规则已变化，请重新检查" }
        val fresh = terms.price(input, spec, account.currency, quote, rule, snapshot, broker.capabilities.hedging, order.lotsHundredths)
        require(fresh == order) { "报价或可下单量已变化，请重新检查保护价格" }
        return order
    }
}

internal class RiskPresets(private val store: SnapshotStore) {
    val defaults = TicketDefaults(store)
    val named = NamedTickets(store)
    private val lock = Mutex()
    private val key = "ticket-risk-presets-v1"
    private fun load(): Map<String,List<String>> = store.read(key)?.let { Json.decodeFromString<Map<String,List<String>>>(it) }.orEmpty()
    private val data = MutableStateFlow(runCatching { load() }.getOrDefault(emptyMap()))
    val state = data.asStateFlow()
    fun id(broker: String, account: String, currency: String) = Json.encodeToString(listOf(broker,account,currency))
    suspend fun save(id: String, values: List<String>): Boolean = lock.withLock {
        if (values.size != 4 || values.mapNotNull(::riskAmount).distinct().size != 4) return false
        try {
            withContext(NonCancellable + Dispatchers.Default) {
                val next = load() + (id to values.map { it.trim() })
                store.write(key, Json.encodeToString(next))
                data.value = next
            }
            true
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }
}

/** This format deliberately has no place for a symbol, price, direction, quantity or order ID. */
internal fun TicketTerms.relativeDefaults(): TicketTerms? {
    // A template may specify only the input method. Never turn an unfinished value into a price.
    fun leg(unit: TicketUnit, text: String) = text.isEmpty() || when (unit) {
        TicketUnit.PRICE -> true
        TicketUnit.CASH -> riskAmount(text) != null
        TicketUnit.TICKS -> (text.toLongOrNull() ?: 0L) > 0
        TicketUnit.R -> (parseFixed(text, 2) ?: 0L) > 0
    }
    if (sl == TicketUnit.R || !leg(sl, stop) || !leg(tp, target)) return null
    if (risk != null && (sl == TicketUnit.CASH || riskAmount(risk) == null ||
            (parseFixed(ceiling, 2) ?: 0L) <= 0L)) return null
    return copy(ceiling = if (risk == null) "" else ceiling,
        stop = if (sl == TicketUnit.PRICE) "" else stop,
        target = if (tp == TicketUnit.PRICE) "" else target)
}

internal class TicketDefaults(private val store: SnapshotStore) {
    private val key = "ticket-relative-settings-v1"
    private val lock = Mutex()
    private fun read() = store.read(key)?.let { Json.decodeFromString<Map<String, List<String>>>(it) }.orEmpty()
    private fun decode(v: List<String>): TicketTerms? = runCatching {
        require(v.size == 6)
        TicketTerms(v[0].ifEmpty { null }, v[1], TicketUnit.valueOf(v[2]), v[3], TicketUnit.valueOf(v[4]), v[5]).relativeDefaults()
    }.getOrNull()
    private fun values(raw: Map<String, List<String>>) = raw.mapNotNull { (id, v) ->
        decode(v)?.let { id to it }
    }.toMap()
    private val current = MutableStateFlow(runCatching { values(read()) }.getOrDefault(emptyMap()))
    val state = current.asStateFlow()

    // PRICE / PRICE is a real preference, independent of whether this order has protection.
    suspend fun save(id: String, terms: TicketTerms): Boolean {
        val value = terms.relativeDefaults() ?: return false
        return persist(id, value)
    }

    suspend fun clear(id: String): Boolean = persist(id, null)

    private suspend fun persist(id: String, v: TicketTerms?): Boolean = lock.withLock {
        try {
            withContext(NonCancellable + Dispatchers.Default) {
                val next = if (v == null) read() - id else read() +
                    (id to listOf(v.risk.orEmpty(), v.ceiling, v.sl.name, v.stop, v.tp.name, v.target))
                store.write(key, Json.encodeToString(next))
                current.value = values(next)
            }
            true
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }
}

/** A favourite stores relative inputs only. Never persist a side, entry or absolute exit. */
@kotlinx.serialization.Serializable
internal data class NamedTicket(val name: String, val kind: OrderKind, val size: String?, val terms: TicketTerms) {
    fun valid(spec: Instrument): Boolean {
        fun sizeOk(s: String?) = s?.let(spec::parseQuantity)?.let {
            it in spec.minLotsHundredths..spec.maxLotsHundredths && spec.lotStepHundredths > 0 && it % spec.lotStepHundredths == 0L
        } == true
        return name.isNotBlank() && name.length <= 24 && terms == terms.relativeDefaults() &&
            if (terms.risk == null) sizeOk(size) else size == null && sizeOk(terms.ceiling)
    }
}

internal class NamedTickets(private val store: SnapshotStore) {
    private val file = "ticket-named-v1"
    private val mutex = Mutex()
    private fun read() = store.read(file)?.let { Json.decodeFromString<Map<String, List<NamedTicket>>>(it) }.orEmpty()
    private val saved = MutableStateFlow(runCatching { read() }.getOrDefault(emptyMap()))
    val state = saved.asStateFlow()
    fun key(owner: String, spec: Instrument) = Json.encodeToString(listOf(owner, spec.futures?.exchange.orEmpty(),
        spec.futures?.productCode?.takeIf(String::isNotBlank) ?: spec.symbol))

    suspend fun edit(owner: String, spec: Instrument, before: NamedTicket?, after: NamedTicket?): Boolean = mutex.withLock {
        if (after != null && !after.valid(spec)) return false
        val key = key(owner, spec)
        try {
            withContext(NonCancellable + Dispatchers.Default) {
                val all = read()
                val list = all[key].orEmpty().toMutableList()
                if (before != null && before !in list) return@withContext false
                if (after != null && list.any { it != before && it.name == after.name }) return@withContext false
                when {
                    before != null && after == null -> list.remove(before)
                    before != null -> list[list.indexOf(before)] = requireNotNull(after)
                    after != null -> list.add(after)
                    else -> return@withContext false
                }
                val next = if (list.isEmpty()) all - key else all + (key to list.toList())
                store.write(file, Json.encodeToString(next))
                saved.value = next
                true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
}
