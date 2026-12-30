package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.tradovate.FlattenExecution
import com.unitrading.tradovate.FlattenIssue
import com.unitrading.tradovate.TradovateBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

@Serializable
internal enum class RiskAction { LOCK, FLATTEN }

@Serializable
internal enum class RiskFreeze { DAY, WEEK }

/** Where the automatic flatten of a triggered rule stands. Saved by name; the views hold the text shown for it. */
@Serializable
internal enum class FlattenStatus {
    WAITING, IN_PROGRESS, FAILED, FLAT,
    /** The trigger could not be saved: the account stays locked in this process, and nothing is sent automatically. */
    UNSAVED,
}

@Serializable
internal data class RiskLimits(
    val loss: Long? = null,
    val profit: Long? = null,
    val action: RiskAction = RiskAction.LOCK,
) {
    fun valid() = (loss != null || profit != null) && (loss == null || loss > 0) && (profit == null || profit > 0)
}

@Serializable
internal data class RiskTrigger(val day: LocalDate, val pnl: Long, val flattenStatus: FlattenStatus? = null)

/** The sentences the contributed build saved as a flatten's state, before states were saved by name. */
private val flattenSentences = mapOf(
    "等待执行撤单和平仓" to FlattenStatus.WAITING,
    "平仓结果待核对，请检查券商持仓和挂单" to FlattenStatus.IN_PROGRESS,
    "未确认全部撤单和平仓，请检查券商持仓和挂单" to FlattenStatus.FAILED,
    "券商已确认无持仓、无挂单" to FlattenStatus.FLAT,
    "锁定未能保存，请检查存储并手动核对持仓" to FlattenStatus.UNSAVED,
)

/**
 * Reads a trigger the way the contributed build saved it too, so that its rule file still loads. That build kept the
 * rule's `action` in the trigger, which is dropped, and the flatten's state as the sentence it showed, which is read as
 * the state it named; a sentence it did not write reads as [FlattenStatus.FAILED], which sends nothing by itself.
 * Anything else this build does not know still makes the file unreadable.
 */
private object SavedTrigger : JsonTransformingSerializer<RiskTrigger>(RiskTrigger.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val status = (element["flattenStatus"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { text -> FlattenStatus.entries.none { it.name == text } }
            ?.let { (flattenSentences[it] ?: FlattenStatus.FAILED).name }
        return JsonObject(element - "action" + listOfNotNull(status?.let { "flattenStatus" to JsonPrimitive(it) }))
    }
}

/** A local timer per login and child, latched when a post-close balance drop is confirmed. */
@Serializable
internal data class LossCooldown(
    val minutes: Int,
    val hard: Boolean,
    val enabledAtMs: Long,
    val lossAtMs: Long? = null,
    // Read prior cooldown files without invalidating an active hard freeze. New timers need no trade ids.
    val lossId: String? = null,
    val lastCloseMs: Long? = null,
    val simulatedLedger: Boolean = false,
    val alreadyClosed: Set<String> = emptySet(),
    /** Zero accepts any strictly negative change in confirmed balance following a reduction. */
    val minLossMicros: Long = 0L,
) {
    init {
        require(minutes in 1..10_080)
        require(validLossThreshold(minLossMicros))
    }

    fun remainingMs(now: Long): Long = lossAtMs?.let {
        (minutes * 60_000L - (now - it).coerceAtLeast(0L)).coerceAtLeast(0L)
    } ?: 0L
}

/** Only position quantities and confirmed cash are relevant. Quote, equity, order and history changes are ignored. */
private data class BalanceReading(
    val lots: Map<Pair<String, Side>, Long>,
    val cash: Long?,
)

private fun AccountSnapshot.balanceReading(): BalanceReading? {
    if (!holdingsComplete) return null
    val lots = mutableMapOf<Pair<String, Side>, Long>()
    for (position in positions) {
        val key = position.symbol to position.side
        lots[key] = (lots[key] ?: 0L) + position.lotsHundredths
    }
    return BalanceReading(lots, balanceMicros.takeIf { balanceKnown && balanceConfirmed })
}

private fun dropped(before: Long, after: Long, threshold: Long): Boolean =
    after < before && after <= Long.MAX_VALUE - threshold && before >= after + threshold

/** Per connected child, in memory only. Never compare balances across disconnected sessions. */
private data class BalanceWatch(
    val broker: BrokerPlugin,
    val reading: BalanceReading,
    val baseline: Long? = reading.cash,
    val pendingSince: Long? = null,
    val earlyDebitAt: Long? = null,
) {
    fun advance(next: BalanceReading, now: Long, threshold: Long): Pair<BalanceWatch, Boolean> {
        if (next == reading) return this to false
        val before = baseline ?: return BalanceWatch(broker, next) to false
        val after = next.cash
        val reduced = reading.lots.any { (key, qty) -> (next.lots[key] ?: 0L) < qty }
        val sameSize = reading.lots == next.lots
        // TDV may invalidate the cash snapshot first. Keep its last confirmed value until the existing
        // event refresh arrives. A new entry or an unrelated, much later cash movement cannot settle it.
        val pending = when {
            reduced -> now
            sameSize -> pendingSince?.takeIf { now - it in 0L..30_000L }
            else -> null
        }
        val settled = after != null && (after != before || reading.cash == null)
        val loss = after != null && dropped(before, after, threshold)
        // Rithmic publishes account and instrument updates independently. Pair a cash-first notification
        // only with the immediately following size reduction in the same short delivery window.
        val early = sameSize && pending == null && loss && reading.lots.isNotEmpty() &&
            broker.descriptor.id.startsWith("rithmic-")
        val pairedEarly = reduced && after == before && earlyDebitAt?.let { now - it in 0L..2_000L } == true
        val triggered = (pending != null && loss) || pairedEarly
        return BalanceWatch(broker, next, after ?: before,
            pendingSince = pending.takeUnless { settled || triggered },
            earlyDebitAt = now.takeIf { early }) to triggered
    }
}

private fun validLossThreshold(value: Long) = value in 0L..999_999_999_990_000L && value % 10_000L == 0L

internal fun cooldownAmount(text: String): Long? =
    parseFixed(text, 2)?.takeIf { it in 0..99_999_999_999L && !text.trim().startsWith('-') }?.times(10_000L)

internal fun cooldownClock(ms: Long): String {
    val seconds = (ms + 999L) / 1_000L
    val hours = seconds / 3_600
    fun two(n: Long) = n.toString().padStart(2, '0')
    return (if (hours > 0) "$hours:" else "") + two(seconds / 60 % 60) + ":" + two(seconds % 60)
}

@Serializable
internal data class AccountRiskRule(
    val limits: RiskLimits? = null,
    /**
     * The first broker trading day on which frozen [limits] may change again; null when they are not frozen. Cleared
     * once a fresh broker day has reached it, so that the freeze stays over when the broker's snapshot goes stale.
     */
    val frozenUntil: LocalDate? = null,
    @Serializable(with = SavedTrigger::class) val trigger: RiskTrigger? = null,
    val orderLimits: AccountOrderLimits = AccountOrderLimits(),
    val brackets: AccountBrackets = AccountBrackets(),
    val cooldown: LossCooldown? = null,
    /** Only freezes orderLimits.maxLots. Expiry keeps the cap, making it editable again. */
    val lotFrozenUntil: LocalDate? = null,
) {
    init {
        require(lotFrozenUntil == null || orderLimits.maxLots != null && orderLimits.valid())
    }

    /**
     * Whether the P&L limits are frozen on the broker's [tradingDay]. A freeze follows the trading day the lock itself
     * uses and never the device clock: without a fresh broker day (null) the rule stays frozen until one has reached
     * [frozenUntil].
     */
    fun frozen(tradingDay: LocalDate?): Boolean = frozenUntil != null && (tradingDay == null || tradingDay < frozenUntil)

    /**
     * Whether the cash brackets or the sizing apply to a new [order]. One that only reduces the position held, against it
     * and for no more than it, needs neither: it gets no stop loss or take profit of its own and keeps the quantity it
     * was given ([ExposureEffect.reduces]); whether it may go beside what else works against the position is for
     * [reductionRefusal]. The order form and the guard both ask here, so they cannot disagree on it.
     */
    fun bracketsApply(snapshot: AccountSnapshot, hedging: Boolean, order: OrderRequest): Boolean =
        brackets.enabled && !newOrderExposure(snapshot, hedging, order).reduces

    /**
     * Why the brackets refuse a new [order] that [bracketsApply] leaves without a stop, or null. Beside the orders
     * working against the position that no broker bracket groups it could fill after them and open the other side with no
     * stop, so it has to fit beside them; a protective stop may go all the same, as it only adds protection, and a
     * scale-out beside the position's own bracket is the usual way out. Without brackets nothing is refused here. The
     * order form and the guard both ask here.
     */
    fun reductionRefusal(snapshot: AccountSnapshot, hedging: Boolean, order: OrderRequest): String? =
        newOrderExposure(snapshot, hedging, order)
            .takeIf { brackets.enabled && !hedging && it.reduces && !it.protective && !fitsBesideUngrouped(snapshot, order) }
            ?.let { EXITS_COVER_POSITION }

    /** The lots the lot cap still leaves a new order like [order], for a quantity sized from a loss amount; null without a cap. */
    fun lotRoom(snapshot: AccountSnapshot, hedging: Boolean, order: OrderRequest): Long? =
        orderLimits.maxLots?.let { lotsUnderCap(snapshot, hedging, order, it) }

    /**
     * [order] as the brackets make it at [quote], when they apply: with their stop loss and take profit, or with the
     * quantity the loss amount buys under its own ceiling, the lot cap and [capacity], the server's order limit when
     * the caller knows it. Throws [IllegalArgumentException] with the reason when that cannot be worked out.
     */
    fun bracketed(
        order: OrderRequest, spec: Instrument, currency: String, quote: Quote?, snapshot: AccountSnapshot, hedging: Boolean,
        capacity: Long? = null,
    ): OrderRequest = if (!bracketsApply(snapshot, hedging, order)) order
        else brackets.prices(order, spec, currency, quote, lotRoom(snapshot, hedging, order), capacity)
}

/**
 * The first trading day after a freeze taken on [tradingDay]: the next weekday, so a Friday's ends on the Monday, or
 * the Monday after it for a week.
 */
internal fun riskFreezeEnd(tradingDay: LocalDate, period: RiskFreeze): LocalDate {
    val weekday = tradingDay.dayOfWeek.ordinal // Monday is 0
    return tradingDay.plus(if (period == RiskFreeze.DAY && weekday < 4) 1 else 7 - weekday, DateTimeUnit.DAY)
}

/** A positive amount typed with at most two decimals, in micros; null for anything else. */
internal fun riskAmount(text: String): Long? = parseFixed(text, 2)?.takeIf { it in 1..99_999_999_999L }?.times(10_000)

private const val STORE_KEY = "account-risk-v1"

/** What a paused account can still do. A hedging account has no order that reduces a position: each one opens its own. */
private fun stillAllowed(hedging: Boolean) = if (hedging) "；仍可平仓、撤单或收紧止损。" else "；仍可平仓、撤单、收紧止损或挂减仓单。"

/** Shown wherever the P&L lock is offered on a broker without [BrokerCapabilities.tradingDayPnl]. */
internal const val PNL_LOCK_UNSUPPORTED = "当前交易商不提供当日盈亏和交易日，无法使用盈亏锁定"

/**
 * A trade command as the risk rules see it. Closing a position and cancelling an order are not among them: they can
 * only reduce exposure, so no rule stops them.
 */
internal sealed interface RiskCheck {
    data class Place(val request: OrderRequest) : RiskCheck
    /** A working order moved to [price], with [lotsHundredths] in total when its quantity changes as well. */
    data class Change(val orderId: String, val price: Long, val lotsHundredths: Long? = null) : RiskCheck
    /**
     * The protection of a position set to [stopLoss] and [takeProfit]. Only the stop matters to a lock; the cash
     * amounts of the account hold both.
     */
    data class PositionStop(val positionId: String, val stopLoss: Long?, val takeProfit: Long?) : RiskCheck
    /** The protection a pending entry carries set to [stopLoss] and [takeProfit], judged as for [PositionStop]. */
    data class OrderStop(val orderId: String, val stopLoss: Long?, val takeProfit: Long?) : RiskCheck
}

internal data class FlattenTarget(val broker: BrokerPlugin, val account: AccountInfo) {
    val key get() = broker.descriptor.id to account.id
}

/** A receipt for one reviewed target. Only state confirmation can set [confirmed]. */
internal data class FlattenOutcome(val target: FlattenTarget, val confirmed: Boolean, val note: String? = null,
    val cancellation: String? = null, val checkProtection: Boolean = false)

internal const val PROTECTION_WARNING = "警告：平仓尚未确认。部分止损或止盈订单可能已被撤销。请立即核对券商端持仓、挂单及保护单状态。"

private class FlattenProgress(val raw: AccountSession, val execution: FlattenExecution) {
    private val before = raw.state.value
    var cancelling = false
    var cancelled = false
    var waiting = false
    var rejected = false
    var unknown = false

    fun result(target: FlattenTarget, done: Boolean, authorized: Boolean): FlattenOutcome {
        val market = target.broker.market.value
        val last = raw.state.value
        val complete = done && authorized && market.connected && market.tradingReady && last.holdingsComplete &&
            last.positions.isEmpty() && last.orders.isEmpty()
        val partial = market.connected && last.holdingsComplete && before.positions.any { old ->
            last.positions.none { it.id == old.id && it.side == old.side && it.lotsHundredths >= old.lotsHundredths }
        }
        val reason = when {
            complete -> null
            execution.issue == FlattenIssue.HTTP_429 -> "券商返回 HTTP 429，请暂停请求并通过券商官方渠道核对。若适用合作方用户限流规则，请停止请求一小时。"
            !market.connected -> "账户断开，结果待核对"
            !authorized -> "账户授权已变化，操作停止"
            execution.issue == FlattenIssue.HTTP_423 -> "券商返回 HTTP 423，请核对账户状态"
            execution.issue == FlattenIssue.PENALTY -> "券商接口时间惩罚，指令未处理"
            execution.issue == FlattenIssue.STATE_CHANGED -> "账户或持仓已变化，未发送指令"
            execution.issue == FlattenIssue.HTTP_ERROR -> "券商 HTTP 错误，请核对指令状态"
            unknown || execution.issue == FlattenIssue.UNKNOWN -> "交易结果未知，未自动重试"
            execution.issue == FlattenIssue.REJECTED -> "券商拒绝指令"
            rejected -> "指令未受理，请核对账户状态"
            cancelling -> "撤单未确认"
            waiting && execution.acknowledged -> "已受理，等待持仓确认"
            else -> "结果未知，请通过券商官方渠道核对"
        }
        val cancelState = when {
            cancelling -> "撤单未确认"
            cancelled -> "已确认撤单"
            last.orders.isNotEmpty() -> "仍有挂单"
            else -> "未发出撤单"
        }
        return FlattenOutcome(target, complete, if (!complete && partial) "部分完成 · $reason" else reason,
            cancelState, !complete)
    }
}

/**
 * An automatic flatten of [account], on the login whose broker id is [login], that ended without the broker confirming it
 * flat; or, when [interrupted], one that the monitor's end cut off (the screen built again or closed), so that what it
 * sent is not known. Its state stays [FlattenStatus.IN_PROGRESS] then, which sends nothing again.
 */
internal data class FlattenFailure(val login: String, val account: AccountInfo, val interrupted: Boolean = false, val manual: Boolean = false)

/** Why a flatten of every sub-account leaves one out. Nothing can be sent for it, so it is not a failure either. */
internal enum class FlattenSkip { DISCONNECTED, READ_ONLY }

/** The accounts of every login a bulk flatten can act on, and the ones it cannot with the reason. */
internal fun bulkFlattenTargets(plugins: List<BrokerPlugin>): Pair<List<FlattenTarget>, List<Pair<FlattenTarget, FlattenSkip>>> {
    val targets = mutableListOf<FlattenTarget>()
    val skipped = mutableListOf<Pair<FlattenTarget, FlattenSkip>>()
    for (broker in plugins) {
        val ready = broker.market.value.let { it.connected && it.tradingReady }
        for (account in broker.catalog.value.accounts) {
            val target = FlattenTarget(broker, account)
            when {
                !ready -> skipped += target to FlattenSkip.DISCONNECTED
                account.readOnly -> skipped += target to FlattenSkip.READ_ONLY
                else -> targets += target
            }
        }
    }
    return targets to skipped
}

/** Revalidate reviewed shortcuts after taking the same per-account lock as ordinary orders. */
internal interface GuardedAccountSession : AccountSession {
    suspend fun placeReviewedOrder(requestId: String, request: OrderRequest, reversing: Position?, exit: KeyboardExit? = null): TradeResult
    suspend fun closeReviewedPosition(requestId: String, reviewed: Position): TradeResult
    suspend fun reduceDemoPosition(requestId: String, reviewed: Position, lots: Long): TradeResult
    suspend fun cancelReviewedOrder(requestId: String, reviewed: PendingOrder): TradeResult
}

internal class AccountRiskController(
    private val store: SnapshotStore,
    private val clock: Clock = Clock.System,
    /** Where the store is written. Tests pass their own dispatcher, so that saving runs in virtual time. */
    private val io: CoroutineContext = Dispatchers.Default,
) {
    private val storageMutex = Mutex()
    val copyPolicy = MutableStateFlow<CopyRiskPolicy?>(null)
    private val bindingChanges = MutableStateFlow(0L)
    val copyBindingRevision = bindingChanges.asStateFlow()
    fun copyBindingChanged() = bindingChanges.update { it + 1L }

    /** Serialize membership publication with saving risk settings. No network waits while bound. */
    suspend fun <T> withCopyBinding(block: () -> T): T = storageMutex.withLock {
        block().also { copyBindingChanged() }
    }

    private val manualWrites = MutableStateFlow<Set<Pair<String, String>>>(emptySet())

    /** Local admission check, repeated at save/start/resume, including for a former master. */
    fun copyConflict(broker: BrokerPlugin, session: AccountSession, follower: Boolean): String? {
        val id = session.account.id
        val key = broker.descriptor.id to id
        val rule = rule(broker, id)
        return when {
            session.account.readOnly -> "只读账户无法加入复制组"
            session.state.value.accountId != id -> "账户已变化，请重新核对"
            key in manualWrites.value || key in bulkTargets.value -> "账户指令尚未处理完毕"
            frozen(broker, id) || lotFrozen(broker, id) -> "风控冻结期间无法加入复制组或恢复复制"
            else -> restriction(broker, session) ?: when {
                follower && (rule.cooldown != null || rule.brackets.enabled || rule.orderLimits.maxLots != null ||
                    rule.orderLimits.blockedSymbols.isNotEmpty() || pnlRule(broker, id)?.limits != null) ->
                    "跟随账户已设置交易风控，请先在设置中关闭"
                else -> null
            }
        }
    }

    private fun follows(broker: BrokerPlugin, id: String) = copyPolicy.value?.isFollower(broker, id) == true

    /** Read-only ticket check. The final decision is always repeated under the account command lock. */
    fun copyRefusal(broker: BrokerPlugin, session: AccountSession, check: RiskCheck): String? {
        val policy = copyPolicy.value ?: return null
        if (policy.isFollower(broker, session.account.id)) return followerOrderRefusal(broker, session, check)
        policy.entryRefusal(broker, session, check)?.let { return it }
        if (check is RiskCheck.Place) {
            val room = policy.room(broker, session, check.request) ?: return null
            if (check.request.lotsHundredths > room && !newOrderExposure(session.state.value, broker.capabilities.hedging, check.request).reduces)
                return "超过复制组剩余可开额度，请减少手数。"
        }
        return null
    }

    /** Writers serialize under [storageMutex]. Panels can inspect a consistent, read-only snapshot. */
    private val bulkTargets = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    private val commandMutexes = mutableMapOf<Pair<String, String>, Mutex>()
    private val initial = runCatching {
        // Strip only the retired per-child ticket settings. Verify all remaining rules
        // before committing, and fail closed on unreadable data or a failed migration.
        val raw = store.read(STORE_KEY)
        if (raw == null) emptyMap<String, Map<String, AccountRiskRule>>() else {
            val original = Json.parseToJsonElement(raw) as JsonObject
            var changed = false
            val clean = JsonObject(original.mapValues { (_, children) ->
                JsonObject((children as JsonObject).mapValues { (_, value) ->
                    val child = value as JsonObject
                    if ("brackets" in child) {
                        changed = true
                        JsonObject(child - "brackets")
                    } else child
                })
            })
            val result = Json.decodeFromString<Map<String, Map<String, AccountRiskRule>>>(clean.toString())
            if (changed) store.write(STORE_KEY, clean.toString())
            result
        }
    }
    private val balanceWatches = MutableStateFlow<Map<Pair<String, String>, BalanceWatch>>(emptyMap())
    // Each successful write saves the complete rule map, including any earlier in-memory loss latches.
    private val unsavedCooldowns = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    private val mutableRules = MutableStateFlow(initial.getOrDefault(emptyMap()))
    val rules = mutableRules.asStateFlow()
    private val unreadable = MutableStateFlow(initial.isFailure)
    /**
     * The saved rules could not be read. Until [resetUnreadable] no account may add exposure, because a rule that
     * cannot be read might have forbidden it.
     */
    val storageUnreadable = unreadable.asStateFlow()
    private val unread = MutableStateFlow<List<FlattenFailure>>(emptyList())
    /**
     * The automatic flattens of this run that ended unconfirmed or were cut off, in the order they ended, each until
     * [acknowledge] takes it off. They are kept here and not on the screen, so a screen built again, as Android does for
     * a change of dark mode, font size or language, still shows the ones not read. A previous run's show only in
     * [RiskTrigger.flattenStatus].
     */
    val unreadFailures: StateFlow<List<FlattenFailure>> = unread.asStateFlow()

    /** Takes [failure], once the user has dismissed it, off [unreadFailures]. */
    fun acknowledge(failure: FlattenFailure) = unread.update { it - failure }

    fun rule(broker: BrokerPlugin, accountId: String): AccountRiskRule {
        val saved = rules.value[broker.descriptor.id]?.get(accountId) ?: return AccountRiskRule()
        // A previous installation may even have persisted a pending automatic close.
        // Never activate those fields. Keep independent order limits and protective brackets.
        return if (broker.capabilities.allowLocalPnlRules) saved
        else saved.copy(limits = null, frozenUntil = null, trigger = null)
    }

    /**
     * The rule whose P&L part counts. That part needs the broker's day P&L and trading day: on a broker without them
     * it could never trigger or end, so a rule saved there anyway is inert and never pauses trading.
     */
    private fun pnlRule(broker: BrokerPlugin, accountId: String): AccountRiskRule? =
        rule(broker, accountId).takeIf { broker.capabilities.allowLocalPnlRules && broker.capabilities.tradingDayPnl && (it.limits != null || it.trigger != null) }

    /** Whether the P&L limits of this account are frozen right now; see [AccountRiskRule.frozen]. */
    fun frozen(broker: BrokerPlugin, accountId: String): Boolean = broker.capabilities.allowLocalPnlRules && broker.capabilities.tradingDayPnl &&
        rule(broker, accountId).let { it.frozenUntil != null && it.frozen(freshDay(broker, accountId)) }

    suspend fun configure(broker: BrokerPlugin, id: String, limits: RiskLimits?, freeze: RiskFreeze? = null): String? {
        if (follows(broker, id)) return COPY_RISK_LOCK
        if (!broker.capabilities.allowLocalPnlRules) return "该登录不支持本地日盈亏规则。"
        // A freeze needs the broker's trading day, and an account without a rule yet may have no fresh snapshot of it:
        // ask once, as the monitor does, before saying there is none. Not under the storage lock every command waits for.
        if (freeze != null && broker.capabilities.tradingDayPnl && freshDay(broker, id) == null) refreshPnl(broker, id)
        return storageMutex.withLock {
            val previous = rule(broker, id)
            val supported = broker.capabilities.tradingDayPnl
            val day = if (supported) freshDay(broker, id) else null
            val next = if (supported) previous.copy(limits = limits, frozenUntil = freeze?.let { period -> day?.let { riskFreezeEnd(it, period) } })
                // Nothing ever enforced a rule here, so all that can happen is clearing it: limits, freeze and any trigger.
                else previous.copy(limits = null, frozenUntil = null, trigger = null)
            when {
                unreadable.value -> "无法读取风控设置，请检查本机存储。"
                follows(broker, id) -> COPY_RISK_LOCK
                !supported && limits != null -> "$PNL_LOCK_UNSUPPORTED。"
                supported && previous.frozen(day) -> "风控设置已冻结，暂不能修改。"
                limits?.valid() == false -> "请至少输入一项有效的盈亏额度。"
                freeze != null && limits?.loss == null -> "冻结设置前请先输入有效的亏损额度。"
                freeze != null && day == null -> "等待券商交易日数据，暂不能冻结设置。"
                !persist(broker, id, next) -> "风控设置保存失败，请重试。"
                else -> null
            }
        }
    }

    /** Asks the broker for an account's day P&L now, waiting at most 12 seconds; a failure leaves the snapshot as it was. */
    private suspend fun refreshPnl(broker: BrokerPlugin, accountId: String) {
        if (!broker.market.value.let { it.connected && it.tradingReady }) return
        try {
            withTimeoutOrNull(12_000) { broker.refreshDailyPnl(accountId) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // No fresh snapshot then, which the caller reads as such.
        }
    }

    /** The visible countdown reads only the latched time, never a session or a remote endpoint. */
    fun savedRemainingMs(saved: LossCooldown): Long = saved.remainingMs(clock.now().toEpochMilliseconds())

    fun cooldownRemainingMs(broker: BrokerPlugin, id: String): Long =
        rules.value[broker.descriptor.id]?.get(id)?.cooldown?.let(::savedRemainingMs) ?: 0L

    private fun nextBalance(
        broker: BrokerPlugin, id: String, reading: BalanceReading, now: Long, rule: LossCooldown,
    ): Pair<BalanceWatch, Boolean> {
        val prior = balanceWatches.value[broker.descriptor.id to id]
        if (prior == null || prior.broker !== broker) return BalanceWatch(broker, reading) to false
        return prior.advance(reading, now, rule.minLossMicros)
    }

    /** Under storageMutex. Recheck the current local snapshot when an edit or submit beats the observer. */
    private suspend fun latchLoss(broker: BrokerPlugin, id: String, snapshot: AccountSnapshot): LossCooldown? {
        val login = broker.descriptor.id
        val saved = rules.value[login]?.get(id) ?: return null
        val current = saved.cooldown ?: return null
        val key = login to id
        if (!broker.market.value.connected) {
            balanceWatches.value = balanceWatches.value - key
            return current
        }
        if (snapshot.accountId != id) return current
        val reading = snapshot.balanceReading() ?: return current
        val now = clock.now().toEpochMilliseconds()
        val (watch, triggered) = nextBalance(broker, id, reading, now, current)
        if (balanceWatches.value[key] !== watch) balanceWatches.value = balanceWatches.value + (key to watch)
        val observed = if (triggered) current.copy(lossAtMs = now) else current
        if (observed != current || (login to id) in unsavedCooldowns.value) {
            val updated = saved.copy(cooldown = observed)
            if (!persist(broker, id, updated)) {
                // Keep enforcing the freeze in memory even when the local store has failed.
                unsavedCooldowns.value = unsavedCooldowns.value + (login to id)
                mutableRules.value = rules.value + (login to (rules.value[login].orEmpty() + (id to updated)))
            }
        }
        return observed
    }

    suspend fun configureCooldown(
        broker: BrokerPlugin, id: String, minutes: Int?, hard: Boolean, minLossMicros: Long = 0L,
    ): String? =
        commands(broker, id).withLock {
            storageMutex.withLock save@{
                if (unreadable.value) return@save "无法读取风控设置，请检查本机存储。"
                if (follows(broker, id)) return@save COPY_RISK_LOCK
                if (minutes != null && !validLossThreshold(minLossMicros)) return@save "请输入有效的余额降幅。"
                if (minutes != null && minutes !in 1..10_080) return@save "请输入有效的冷静时长。"
                val snapshot = runCatching { broker.openSession(id).state.value }.getOrNull()
                if (snapshot == null || snapshot.accountId != id) return@save "账户已更新，请重新选择。"
                val current = latchLoss(broker, id, snapshot)
                val now = clock.now().toEpochMilliseconds()
                val active = current?.takeIf { it.remainingMs(now) > 0 }
                if (active?.hard == true) return@save "硬冻结期间无法修改或停用冷静期。"
                val cooldown = minutes?.let {
                    LossCooldown(it, hard, now, lossAtMs = active?.lossAtMs, minLossMicros = minLossMicros)
                }
                // Preserve dormant daily settings too. A cooldown never opts a broker into those rules.
                val saved = rules.value[broker.descriptor.id]?.get(id) ?: AccountRiskRule()
                if (!persist(broker, id, saved.copy(cooldown = cooldown))) return@save "风控设置保存失败，请重试。"
                val key = broker.descriptor.id to id
                val reading = snapshot.balanceReading()
                balanceWatches.value = when {
                    cooldown == null || !broker.market.value.connected -> balanceWatches.value - key
                    current != null && current.minLossMicros == minLossMicros -> balanceWatches.value
                    reading == null -> balanceWatches.value - key
                    else -> balanceWatches.value + (key to BalanceWatch(broker, reading))
                }
                null
            }
        }

    fun supportsLotFreeze(broker: BrokerPlugin) = broker.capabilities.tradingDayPnl || broker is BrokerExchangeClock

    /** Tradovate supplies the trade date but disables local P&L rules. Rithmic supplies a wire
     * timestamp instead. Never infer a new trading day from receipt time or a chart/replay. */
    private fun lotDay(broker: BrokerPlugin, id: String): LocalDate? {
        if (!broker.market.value.let { it.connected && it.tradingReady }) return null
        val session = runCatching { broker.openSession(id) }.getOrNull() ?: return null
        if (session.account.id != id || session.state.value.accountId != id) return null
        if (broker.capabilities.tradingDayPnl) return freshPnl(broker, session)?.first
        val time = (broker as? BrokerExchangeClock)?.exchangeTimeMs?.value ?: return null
        if (clock.now().toEpochMilliseconds() - time !in 0..120_000L) return null
        val schedule = CmeTradingCalendars.snapshots.value.schedule("@ES")
        if (schedule != null && schedule.covers(time)) return schedule.dayAtOrBefore(time)?.date
        val sessionEnd = cmeElectronicSessionAt(time)?.closeMs ?: return null
        return LocalDate.fromEpochDays((sessionEnd - 1).floorDiv(Timeframe.D1.millis))
    }

    fun lotFrozen(broker: BrokerPlugin, id: String): Boolean {
        val until = rule(broker, id).lotFrozenUntil ?: return false
        return lotDay(broker, id)?.let { it < until } ?: true
    }

    /** A visit to a stale editor can request a refresh. The monitor uses existing broker notifications. */
    suspend fun checkLotFreeze(broker: BrokerPlugin, id: String, refresh: Boolean = false) {
        if (rules.value[broker.descriptor.id]?.get(id)?.lotFrozenUntil == null) return
        if (refresh && broker.capabilities.tradingDayPnl && lotDay(broker, id) == null) refreshPnl(broker, id)
        if (!lotFrozen(broker, id)) storageMutex.withLock { expireLotFreeze(broker, id) }
    }

    /** Under storageMutex. Clearing the deadline must not change any other account rule. */
    private suspend fun expireLotFreeze(broker: BrokerPlugin, id: String) {
        val saved = rules.value[broker.descriptor.id]?.get(id) ?: return
        val until = saved.lotFrozenUntil ?: return
        val day = lotDay(broker, id) ?: return
        if (day >= until && !unreadable.value) persist(broker, id, saved.copy(lotFrozenUntil = null))
    }

    suspend fun configureOrders(broker: BrokerPlugin, id: String, limits: AccountOrderLimits, freeze: RiskFreeze? = null): String? {
        if (unreadable.value) return "无法读取风控设置，请检查本机存储。"
        if (follows(broker, id)) return COPY_RISK_LOCK
        if (!limits.valid()) return "手数或品种代码不合法。"
        if (freeze != null && limits.maxLots == null) return "硬冻结前请先设置最大持仓。"
        if (freeze != null && !supportsLotFreeze(broker)) return "该登录无法核实交易日，暂不能冻结最大持仓。"
        if (freeze != null && broker.capabilities.tradingDayPnl && lotDay(broker, id) == null) refreshPnl(broker, id)
        return commands(broker, id).withLock {
            storageMutex.withLock save@{
                if (unreadable.value) return@save "无法读取风控设置，请检查本机存储。"
                if (follows(broker, id)) return@save COPY_RISK_LOCK
                val saved = rule(broker, id)
                val day = if (freeze != null || saved.lotFrozenUntil != null) lotDay(broker, id) else null
                val active = saved.lotFrozenUntil?.takeIf { day == null || day < it }
                if (active != null && (limits.maxLots != saved.orderLimits.maxLots || freeze != null))
                    return@save "最大持仓已硬冻结，到期前无法修改或停用。"
                if (freeze != null && day == null) return@save "等待券商交易日数据，暂不能冻结设置。"
                val until = if (freeze != null) riskFreezeEnd(checkNotNull(day), freeze) else active
                if (persist(broker, id, saved.copy(orderLimits = limits, lotFrozenUntil = until))) null
                else "交易限制保存失败，请重试。"
            }
        }
    }

    suspend fun configureBrackets(broker: BrokerPlugin, id: String, brackets: AccountBrackets): String? =
        commands(broker, id).withLock {
            storageMutex.withLock {
                when {
                    unreadable.value -> "无法读取风控设置，请检查本机存储。"
                    follows(broker, id) -> COPY_RISK_LOCK
                    !brackets.valid() -> "请输入有效的金额；按风险计算手数还需要单笔最大数量。"
                    !persist(broker, id, rule(broker, id).copy(brackets = brackets)) -> "金额止损止盈保存失败，请重试。"
                    else -> null
                }
            }
        }

    /**
     * The way out of an unreadable rule file: keeps its text under `account-risk-v1-unreadable` when that still works,
     * then starts over with no rules. Every lock, limit and bracket rule on this device is gone afterwards.
     */
    suspend fun resetUnreadable(): Boolean = storageMutex.withLock {
        if (!unreadable.value) return@withLock true
        withContext(NonCancellable) {
            try {
                withContext(io) {
                    runCatching { store.read(STORE_KEY)?.let { store.write("$STORE_KEY-unreadable", it) } }
                    store.write(STORE_KEY, Json.encodeToString(emptyMap<String, Map<String, AccountRiskRule>>()))
                }
                mutableRules.value = emptyMap()
                unreadable.value = false
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private suspend fun persist(broker: BrokerPlugin, id: String, value: AccountRiskRule): Boolean {
        val brokerId = broker.descriptor.id
        val updated = rules.value + (brokerId to (rules.value[brokerId].orEmpty() + (id to value)))
        return withContext(NonCancellable) {
            try {
                withContext(io) { store.write(STORE_KEY, Json.encodeToString(updated)) }
                unsavedCooldowns.value = emptySet()
                mutableRules.value = updated
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun freshPnl(broker: BrokerPlugin, session: AccountSession): Pair<LocalDate, Long>? {
        val market = broker.market.value
        if (!market.connected || !market.tradingReady) return null
        val pnl = session.state.value.dailyPnl ?: return null
        val age = clock.now().toEpochMilliseconds() - pnl.updatedAtMs
        if (age !in 0..120_000L) return null
        val day = pnl.tradingDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
        return day to pnl.totalMicros
    }

    /** The broker's current trading day for an account, when its P&L snapshot is fresh. */
    private fun freshDay(broker: BrokerPlugin, accountId: String): LocalDate? =
        runCatching { broker.openSession(accountId) }.getOrNull()?.let { freshPnl(broker, it)?.first }

    /** The trigger that locks the account now: it holds until the broker reports a later trading day. */
    fun lockingTrigger(broker: BrokerPlugin, session: AccountSession): RiskTrigger? {
        val trigger = pnlRule(broker, session.account.id)?.trigger ?: return null
        val pnl = freshPnl(broker, session)
        return trigger.takeIf { pnl == null || pnl.first <= it.day }
    }

    /** Why this account may not add exposure right now, or null. What only reduces it stays possible: see [refusal]. */
    fun restriction(broker: BrokerPlugin, session: AccountSession): String? =
        dailyRestriction(broker, session) ?: cooldownRestriction(broker, session)

    private fun cooldownRestriction(broker: BrokerPlugin, session: AccountSession): String? {
        val current = rules.value[broker.descriptor.id]?.get(session.account.id)?.cooldown ?: return null
        val now = clock.now().toEpochMilliseconds()
        val snapshot = session.state.value
        val reading = snapshot.takeIf { broker.market.value.connected && it.accountId == session.account.id }?.balanceReading()
        val triggered = reading != null && nextBalance(broker, session.account.id, reading, now, current).second
        return cooldownMessage(broker, session, if (triggered) current.minutes * 60_000L else current.remainingMs(now))
    }

    fun displayRestriction(broker: BrokerPlugin, session: AccountSession, remaining: Long): String? =
        dailyRestriction(broker, session) ?: cooldownMessage(broker, session, remaining)

    private fun cooldownMessage(broker: BrokerPlugin, session: AccountSession, remaining: Long): String? {
        if (remaining <= 0) return null
        val warning = if ((broker.descriptor.id to session.account.id) in unsavedCooldowns.value)
            " · 冷静期未能保存，请检查本机存储" else ""
        return "亏损后冷静期 · 剩余 ${cooldownClock(remaining)} · 已暂停开仓和加仓$warning"
    }

    private fun dailyRestriction(broker: BrokerPlugin, session: AccountSession): String? {
        if (unreadable.value) return "本机风控记录无法读取，已暂停开仓和改单。"
        lockingTrigger(broker, session)?.let {
            return "${it.day} 交易日已锁定 · ${if (it.pnl < 0) "达到亏损额度" else "达到盈利额度"}"
        }
        val waiting = pnlRule(broker, session.account.id)?.limits != null && freshPnl(broker, session) == null
        return if (waiting) "等待券商当日盈亏数据，已暂停开仓和改单。" else null
    }

    /**
     * Why [action] would be refused on this account, or null: the P&L lock, the pause while broker P&L is missing, an
     * unreadable rule file, the lot cap, the blocked symbols and the brackets (a new order that would go without a stop
     * beside the exits already working, and for an edit the cash amounts and the lots raised against the position), all
     * read from the account as it is now. The screen asks before it opens a confirmation; [guard] decides again when
     * the command is sent, where it also prices or checks a new order against the brackets.
     */
    fun refusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): String? =
        copyRefusal(broker, session, action) ?: refusal(broker, session, action, restriction(broker, session))

    /** [pause] is the reason exposure may not grow right now. It only stops what could add exposure or loosen a stop. */
    private fun refusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck, pause: String?): String? {
        val snapshot = session.state.value
        val hedging = broker.capabilities.hedging
        val rule = rule(broker, session.account.id)
        val limits = rule.orderLimits
        val unit = LotCapUnit.of(broker.instruments)
        /** [covered]: what is refused would reduce the position, but the exits already working could take all of it. */
        fun paused(harmless: Boolean, covered: Boolean = false) = pause?.takeUnless { harmless }?.let {
            if (covered) EXITS_COVER_POSITION else it.trimEnd('。') + stillAllowed(hedging)
        }
        /** The cash amounts, for a pending entry or a position that an edit turns from [before] into [after]. */
        fun amounts(before: OrderRequest, after: OrderRequest): String? {
            if (!rule.brackets.enabled) return null
            val spec = broker.instruments.firstOrNull { it.symbol == before.symbol } ?: return "合约规格尚未加载"
            return rule.brackets.editRefusal(before, after, spec, session.account.currency)
        }
        /**
         * With the brackets on, what an edit that raises [order] would open without a stop: lots past the position, of an
         * order against it whoever placed it, or of a stop or target whose position has gone. Raised, the order has to stay
         * an exit, or a protective stop (a stop that reduces). The refusal names what is in the way: the order itself, or
         * the other orders working against the position beside it.
         */
        fun raisedPast(order: PendingOrder, effect: ExposureEffect, lots: Long): String? = when {
            !rule.brackets.enabled || !effect.grows || effect.exit || !(effect.against || order.isProtection) -> null
            order.request.kind == OrderKind.STOP && effect.reduces &&
                stopsFit(snapshot, order.request.symbol, order.request.side, lots, edited = order.id) -> null
            effect.reduces -> "保护单加上其他已挂的减仓单会超过持仓：超出的部分是不带止损的开仓。请先撤销或减少其他减仓单。"
            else -> "保护单数量不能超过持仓：超出的部分是不带止损的开仓。"
        }
        return when (action) {
            is RiskCheck.Place -> newOrderExposure(snapshot, hedging, action.request).let { effect ->
                (if (action.request.fromPositionDrawing && unreadable.value) "无法读取订单风控设置，不能从仓位绘图创建挂单。"
                    else if (action.request.fromPositionDrawing && rule.brackets.enabled) "当前子账户已启用订单风控，不能从多头或空头仓位绘图创建挂单。" else null)
                    ?: paused(effect.harmless, covered = effect.reduces) ?: limits.refusal(action.request, effect, unit)
                    ?: rule.reductionRefusal(snapshot, hedging, action.request)
            }
            is RiskCheck.Change -> {
                val order = snapshot.orders.firstOrNull { it.id == action.orderId } ?: return "挂单已更新，请重新选择。"
                val changed = order.request.copy(lotsHundredths = action.lotsHundredths ?: order.request.lotsHundredths)
                val effect = editedOrderExposure(snapshot, hedging, order, changed.lotsHundredths)
                // Any order against the position may move or shrink, whatever its size, and grow as an exit; an entry can
                // only be cancelled, and a stop may not move away from the market.
                val loosened = order.stopLoosenedAt(action.price)
                paused(effect.harmless && !loosened, covered = effect.reduces && !loosened) ?: limits.refusal(changed, effect, unit)
                    ?: raisedPast(order, effect, changed.lotsHundredths - order.filledLotsHundredths)
                    ?: when (order.role) {
                        // An entry keeps the stop and target it was placed with: moved or enlarged, it still has to meet the
                        // amounts. They stay at their prices, unless the broker keeps them at their distance from the entry.
                        OrderRole.ENTRY -> {
                            val shift = if (!broker.capabilities.bracketsFollowEntry) 0L else action.price - (order.request.entryPrice ?: action.price)
                            amounts(order.request, changed.copy(entryPrice = action.price,
                                stopLoss = changed.stopLoss?.plus(shift), takeProfit = changed.takeProfit?.plus(shift)))
                        }
                        // Price-only edits to a submitted protection leg are not capped by the initial amounts.
                        // Increasing a leg's quantity still checks the entry or held position and exit coverage.
                        OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT -> if (!rule.brackets.enabled || !effect.grows) null else {
                            val stop = order.role == OrderRole.STOP_LOSS
                            val pendingEntry = snapshot.orders.firstOrNull {
                                it.role == OrderRole.ENTRY && it.remainingLots > 0 &&
                                    (if (stop) it.stopLossOrderId else it.takeProfitOrderId) == order.id
                            }
                            val pendingError = pendingEntry?.request?.let { before ->
                                amounts(before, if (stop) before.copy(stopLoss = action.price) else before.copy(takeProfit = action.price))
                            }
                            pendingError ?: snapshot.positions.firstOrNull { it.symbol == order.request.symbol && it.side != order.request.side }?.let { held ->
                                fun leg(price: Long?, lots: Long) = OrderRequest(held.symbol, held.side, OrderKind.MARKET, minOf(lots, held.lotsHundredths),
                                    held.entryPrice, stopLoss = if (stop) price else null, takeProfit = if (stop) null else price)
                                amounts(leg(order.request.entryPrice, order.remainingLots), leg(action.price, changed.lotsHundredths - order.filledLotsHundredths))
                            }
                        }
                        OrderRole.UNRESOLVED -> null
                    }
            }
            is RiskCheck.PositionStop -> snapshot.positions.firstOrNull { it.id == action.positionId }.let { position ->
                paused(position != null && !stopLoosened(position.side, position.stopLoss, action.stopLoss)) ?: position?.let {
                    // The configured amounts set the initial prices; they do not cap a filled position's price edits.
                    // Keep the existing removal rule, independently of the other line's new price.
                    when {
                        (rule.brackets.loss != null || rule.brackets.sizingRisk != null) && it.stopLoss != null && action.stopLoss == null ->
                            "该子账户设有风险金额，止损不能移除"
                        rule.brackets.profit != null && it.takeProfit != null && action.takeProfit == null ->
                            "该子账户设有利润金额，止盈不能移除"
                        else -> null
                    }
                }
            }
            is RiskCheck.OrderStop -> snapshot.orders.firstOrNull { it.id == action.orderId }.let { order ->
                paused(order != null && !stopLoosened(order.request.side, order.request.stopLoss, action.stopLoss))
                    ?: order?.takeIf { it.role == OrderRole.ENTRY }?.let {
                        when {
                            (rule.brackets.loss != null || rule.brackets.sizingRisk != null) && it.request.stopLoss != null && action.stopLoss == null ->
                                "该子账户设有风险金额，止损不能移除"
                            rule.brackets.profit != null && it.request.takeProfit != null && action.takeProfit == null ->
                                "该子账户设有利润金额，止盈不能移除"
                            else -> null
                        }
                    }
            }
        }
    }

    /**
     * Latches a limit the broker's day P&L has reached, and lets go of an old latch on a later trading day. Returns
     * why exposure may not grow right now, or null.
     */
    private suspend fun evaluate(broker: BrokerPlugin, session: AccountSession): String? = storageMutex.withLock {
        val id = session.account.id
        latchLoss(broker, id, session.state.value)
        expireLotFreeze(broker, id)
        evaluateDaily(broker, session) ?: cooldownRestriction(broker, session)
    }

    /** A cooling-off period must never mask another independently configured restriction. Under storageMutex. */
    private suspend fun evaluateDaily(broker: BrokerPlugin, session: AccountSession): String? {
        if (!broker.capabilities.allowLocalPnlRules) return dailyRestriction(broker, session)
        val id = session.account.id
        val fresh = freshPnl(broker, session)
        // A freeze is over once a fresh broker day reaches its end. That is saved at once: a snapshot that goes stale
        // later counts as frozen again, and would bring back a freeze that ended long ago.
        rule(broker, id).let { if (it.frozenUntil != null && fresh != null && fresh.first >= it.frozenUntil) persist(broker, id, it.copy(frozenUntil = null)) }
        dailyRestriction(broker, session)?.let { return it }
        val previous = pnlRule(broker, id) ?: return null
        val limits = previous.limits
        val (day, pnl) = fresh ?: return "等待券商当日盈亏数据。"
        val lossReached = limits?.loss?.let { pnl <= -it } == true
        val profitReached = limits?.profit?.let { pnl >= it } == true
        if (limits == null || (!lossReached && !profitReached)) {
            if (previous.trigger != null && !persist(broker, id, previous.copy(trigger = null))) {
                return "新交易日的解锁记录保存失败，请检查本机存储。"
            }
            return null
        }
        val trigger = RiskTrigger(day, pnl, FlattenStatus.WAITING.takeIf { limits.action == RiskAction.FLATTEN })
        if (!persist(broker, id, previous.copy(trigger = trigger))) {
            // Keep this process locked even if storage cannot accept the write. No auto-orders before durable state.
            val locked = previous.copy(trigger = trigger.copy(flattenStatus = FlattenStatus.UNSAVED))
            val brokerId = broker.descriptor.id
            mutableRules.value = rules.value + (brokerId to (rules.value[brokerId].orEmpty() + (id to locked)))
        }
        return dailyRestriction(broker, session) ?: "子账户已触发交易锁定。"
    }

    private suspend fun commands(broker: BrokerPlugin, id: String): Mutex =
        storageMutex.withLock { commandMutexes.getOrPut(broker.descriptor.id to id) { Mutex() } }

    private suspend fun reserved(key: Pair<String, String>) = storageMutex.withLock { key in bulkTargets.value }

    private suspend fun applyCopyPolicy(
        broker: BrokerPlugin, raw: AccountSession, check: RiskCheck?, key: Pair<String, String>,
        ready: (() -> Boolean)?, dispatch: suspend () -> TradeResult,
    ): TradeResult {
        val context = currentCoroutineContext()
        if (context[CopyOrderOrigin.Key] != null) {
            if (context[CopyWriteFence]?.allowsSend() == false)
                return TradeResult(false, "复制已暂停或交易状态已变化", outcome = CommandOutcome.NOT_SENT)
            return dispatch()
        }
        if (copyPolicy.value == null && ready == null) return dispatch()
        var follower = false
        var reservation: CopyRiskReservation? = null
        // Keep the policy decision and the pending-write marker atomic with a new binding.
        storageMutex.withLock {
            if (ready?.invoke() == false)
                return TradeResult(false, "复制组或账户已变化，请重新核对", outcome = CommandOutcome.NOT_SENT)
            val policy = copyPolicy.value
            if (policy != null) {
                follower = policy.isFollower(broker, raw.account.id)
                if (follower) {
                    followerOrderRefusal(broker, raw, check)?.let { return TradeResult(false, it) }
                    policy.pauseFollower(broker, raw.account.id)
                } else if (check is RiskCheck.Place || check is RiskCheck.Change) {
                    try {
                        reservation = policy.reserve(broker, raw, check)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return TradeResult(false, e.message ?: "无法核对复制组额度，请稍后重试。")
                    }
                }
            }
            manualWrites.update { it + key }
        }
        var receipt: TradeResult? = null
        return try {
            // Even a valid reduction may be queued behind a broker write on the same login.
            // Keep the manual origin and recheck the net position before the broker sends it.
            val pending = reservation
            val result = if (pending != null) {
                withContext(CopyWriteFence { pending.validForSend() }) { dispatch() }
            } else if (follower && check is RiskCheck.Place)
                withContext(CopyWriteFence(
                    valid = { followerOrderRefusal(broker, raw, check) == null },
                    cleanup = {
                        val current = raw.state.value
                        current.accountId == raw.account.id && current.holdingsComplete &&
                            current.positions.none { it.symbol == check.request.symbol }
                    },
                )) { dispatch() }
            else dispatch()
            receipt = result
            result
        } finally {
            try { reservation?.finish(receipt) }
            finally { manualWrites.update { it - key } }
        }
    }

    fun guard(broker: BrokerPlugin, raw: AccountSession): GuardedAccountSession = object : GuardedAccountSession, AccountSession by raw {
        /** [check] is null for a close or a cancel, which no rule stops. */
        private suspend fun submit(check: RiskCheck?, action: suspend () -> TradeResult): TradeResult {
            // Capture before even the reservation lookup, which also waits on storageMutex.
            val queued = (broker as? TradovateBroker)?.tradeQueueContext()
            val key = broker.descriptor.id to account.id
            val bulkRefusal = TradeResult(false, "该子账户正在批量撤单和平仓。")
            // Stop new follower commands even if another request still owns the account lock.
            // Recheck membership once the command reaches the front of the queue.
            if (currentCoroutineContext()[CopyOrderOrigin.Key] == null) {
                val policy = copyPolicy.value
                if (policy != null && policy.isFollower(broker, account.id)) {
                    followerOrderRefusal(broker, raw, check)?.let { return TradeResult(false, it) }
                    policy.pauseFollower(broker, account.id)
                }
            }
            if (reserved(key)) return bulkRefusal
            // A live balance change may need a capacity request. Never delay a
            // cancellation or exit by making that request under the command lock.
            val policy = copyPolicy.value
            val ready = if (policy is CopyGrowthPreflight && currentCoroutineContext()[CopyOrderOrigin.Key] == null &&
                (check is RiskCheck.Place || check is RiskCheck.Change)) {
                try {
                    policy.beforeGrowth(broker, raw, check)?.let { current ->
                        { copyPolicy.value === policy && current() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return TradeResult(false, e.message ?: "无法核对复制额度", outcome = CommandOutcome.NOT_SENT)
                }
            } else null
            return commands(broker, account.id).withLock {
                if (reserved(key)) return@withLock bulkRefusal
                if (check != null) refusal(broker, raw, check, evaluate(broker, raw))?.let { return@withLock TradeResult(false, it) }
                suspend fun dispatch() = if (queued == null) action() else withContext(queued) { action() }
                applyCopyPolicy(broker, raw, check, key, ready, ::dispatch)
            }
        }

        override suspend fun placeOrder(requestId: String, request: OrderRequest) = placeReviewedOrder(requestId, request, null)

        override suspend fun placeReviewedOrder(requestId: String, request: OrderRequest, reversing: Position?, exit: KeyboardExit?) = submit(RiskCheck.Place(request)) {
            val rule = rule(broker, account.id)
            val snapshot = raw.state.value
            val hedging = broker.capabilities.hedging
            val ticket = currentCoroutineContext()[TicketReview]
            if (ticket != null) {
                if (reversing != null || exit != null) return@submit TradeResult(false, "请重新检查订单类型")
                try {
                    ticket.checked(request, broker, account, rule, snapshot, broker.market.value.quotes[request.symbol])
                } catch (error: IllegalArgumentException) {
                    return@submit TradeResult(false, error.message ?: "保护参数已变化，请重新检查")
                }
                val preview = raw.preview(request)
                if (!preview.valid) return@submit TradeResult(false, preview.errors.firstOrNull() ?: "订单参数无效")
                if (request.kind == OrderKind.MARKET && !ticket.reducing) {
                    val latest = broker.market.value.quotes[request.symbol]
                    val entry = if (request.side == Side.BUY) latest?.ask else latest?.bid
                    if (entry == null || entry != preview.entryPrice)
                        return@submit TradeResult(false, "预检报价已变化，请重新检查订单")
                }
                // Already recomputed against the command-time quote, including saved brackets.
                return@submit raw.placeOrder(requestId, request)
            }
            if (reversing != null) {
                val instrument = broker.instruments.firstOrNull { it.symbol == (request.sourceSymbol ?: request.symbol) }
                val expected = instrument?.let { reversalRequest(snapshot, reversing, it, hedging, rule.brackets.sizingRisk != null) }
                if (expected == null || expected != request.copy(stopLoss = null, takeProfit = null))
                    return@submit TradeResult(false, "持仓或挂单已变化，请重新确认反手。")
            }
            if (exit != null) {
                val position = exit.position
                if (hedging || reversing != null || snapshot.accountId != account.id ||
                    snapshot.positions.singleOrNull { it.symbol == request.symbol } != position ||
                    request.side == position.side || request.lotsHundredths != position.lotsHundredths ||
                    request.kind !in setOf(OrderKind.MARKET, OrderKind.LIMIT) ||
                    request.stopLoss != null || request.takeProfit != null || rule.bracketsApply(snapshot, hedging, request))
                    return@submit TradeResult(false, "仓位已关闭或已更新，请重新选择")
                val protection = CloseProtection(broker, raw, snapshot, position)
                val result = raw.placeOrder(requestId, request)
                return@submit if (request.kind == OrderKind.MARKET) protection.settle(result)
                else protection.followLimit(result, exit) { submit(null) { protection.settle(result) } }
            }
            if (!rule.bracketsApply(snapshot, hedging, request)) return@submit raw.placeOrder(requestId, request)
            val spec = broker.instruments.firstOrNull { it.symbol == request.symbol }
                ?: return@submit TradeResult(false, "合约规格尚未加载")
            // A market order is priced again from the quote of this moment. The quote it was reviewed at is older by the
            // time the command gets here, and one tick against the order would put its stop past the loss amount. A new
            // quote may make a sized order smaller, never larger than the one that was reviewed.
            val order = if (request.kind != OrderKind.MARKET) request else try {
                val priced = rule.bracketed(request, spec, account.currency, broker.market.value.quotes[request.symbol], snapshot, hedging)
                priced.copy(lotsHundredths = minOf(request.lotsHundredths, priced.lotsHundredths))
            } catch (error: IllegalArgumentException) {
                return@submit TradeResult(false, error.message ?: "无法计算金额止损止盈")
            }
            val checked = raw.preview(order)
            val refused = when {
                !checked.valid -> checked.errors.firstOrNull() ?: "订单参数无效"
                order.kind == OrderKind.MARKET -> null
                // A resting entry keeps the price it was reviewed at, so its stop and target must meet the amounts as they stand.
                else -> rule.brackets.refusal(order, spec, account.currency, checked.entryPrice)
            }
            if (refused != null) TradeResult(false, refused) else raw.placeOrder(requestId, order)
        }

        override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) =
            submit(RiskCheck.Change(orderId, entryPrice)) { raw.modifyOrder(requestId, orderId, expectedVersion, entryPrice) }

        override suspend fun changeOrder(requestId: String, orderId: String, expectedVersion: Long, price: Long, lotsHundredths: Long) =
            submit(RiskCheck.Change(orderId, price, lotsHundredths)) {
                raw.changeOrder(requestId, orderId, expectedVersion, price, lotsHundredths)
            }

        override suspend fun modifyOrderProtection(requestId: String, orderId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) =
            submit(RiskCheck.OrderStop(orderId, stopLoss, takeProfit)) { raw.modifyOrderProtection(requestId, orderId, expectedVersion, stopLoss, takeProfit) }

        override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) =
            submit(RiskCheck.PositionStop(positionId, stopLoss, takeProfit)) { raw.modifyProtection(requestId, positionId, expectedVersion, stopLoss, takeProfit) }

        override suspend fun closePosition(requestId: String, positionId: String) =
            close(requestId, positionId, null)

        override suspend fun reduceDemoPosition(requestId: String, reviewed: Position, lots: Long) = submit(null) {
            val demo = broker as? com.unitrading.demo.DemoBroker
                ?: return@submit TradeResult(false, "仅本地模拟支持部分平仓")
            val snapshot = raw.state.value
            if (account.readOnly || snapshot.accountId != account.id || snapshot.positions.singleOrNull { it.id == reviewed.id } != reviewed)
                return@submit TradeResult(false, "仓位已关闭或已更新，请重新选择")
            demo.reducePosition(account.id, requestId, reviewed, lots)
        }

        override suspend fun closeReviewedPosition(requestId: String, reviewed: Position) =
            close(requestId, reviewed.id, reviewed)

        private suspend fun close(requestId: String, positionId: String, reviewed: Position?) = submit(null) {
            val snapshot = raw.state.value
            val current = snapshot.positions.singleOrNull { it.id == positionId }
            if (snapshot.accountId != account.id || reviewed != null && current != reviewed)
                return@submit TradeResult(false, "仓位已关闭或已更新，请重新选择")
            val exit = if (current != null && currentCoroutineContext()[CopyOrderOrigin.Key] != null)
                CopyLiquidation(account.id, current, snapshot.orders, (broker as? CopyTradingAccess)?.copyReadiness) else null
            suspend fun send(): TradeResult {
                val protection = current?.let { CloseProtection(broker, raw, snapshot, it, exit) }
                val result = raw.closePosition(requestId, positionId)
                return protection?.settle(result) ?: result
            }
            if (exit == null) send() else withContext(exit) { send() }
        }

        override suspend fun cancelReviewedOrder(requestId: String, reviewed: PendingOrder) = submit(null) {
            if (raw.state.value.orders.singleOrNull { it.id == reviewed.id } != reviewed)
                TradeResult(false, "挂单或账户已更新，已停止撤单，请核对剩余挂单。")
            else raw.cancelOrder(requestId, reviewed.id)
        }

        override suspend fun cancelOrder(requestId: String, orderId: String) =
            submit(null) { raw.cancelOrder(requestId, orderId) }
    }

    /** Run only against the account identities reviewed in the confirmation dialog. */
    suspend fun flattenAccounts(registry: BrokerRegistry, reviewed: List<FlattenTarget>): List<FlattenOutcome> {
        val targets = reviewed.distinctBy { it.key }
        // All sub-accounts in this confirmation share the original queue boundary.
        val queued = targets.mapNotNull { it.broker as? TradovateBroker }.distinct().associateWith { it.tradeQueueContext() }
        val reserved = targets.mapTo(mutableSetOf()) { it.key }
        storageMutex.withLock {
            if (reserved.any { it in bulkTargets.value }) {
                return targets.map { FlattenOutcome(it, false, "已有批量平仓正在处理，请核对账户。") }
            }
            bulkTargets.value += reserved
            val policy = copyPolicy.value
            if (policy != null) {
                targets.forEach { target ->
                    if (policy.isFollower(target.broker, target.account.id))
                        policy.pauseFollower(target.broker, target.account.id)
                }
            }
        }
        // Stop this confirmed batch on the affected login only. Retain every reviewed row.
        val throttled = mutableSetOf<TradovateBroker>()
        return try {
            targets.map { target ->
                val (broker, account) = target
                fun stillAuthorized() = registry.plugins.any { it === broker } &&
                    broker.catalog.value.accounts.any { it.id == account.id && !it.readOnly }
                if (!stillAuthorized()) return@map FlattenOutcome(target, false, "账户已断开、切换或为只读。",
                    checkProtection = broker is TradovateBroker)
                if (broker is TradovateBroker && broker in throttled)
                    return@map FlattenOutcome(target, false, "同一登录收到 HTTP 429，未发送指令，请通过券商官方渠道核对",
                        checkProtection = true)
                var progress: FlattenProgress? = null
                val confirmed = try {
                    withTimeoutOrNull(90_000) {
                        commands(broker, account.id).withLock {
                            if (!stillAuthorized()) false
                            else if (broker is TradovateBroker) {
                                val raw = broker.openSession(account.id)
                                withContext(queued.getValue(broker)) {
                                    broker.confirmedFlatten(account.id, ::stillAuthorized) { execution ->
                                        val record = FlattenProgress(raw, execution)
                                        progress = record
                                        flatten(broker, raw, ::stillAuthorized, record)
                                    }
                                }
                            } else flatten(broker, broker.openSession(account.id), ::stillAuthorized)
                        }
                    } == true
                } catch (cancel: CancellationException) {
                    if (progress != null) unread.update {
                        it + FlattenFailure(broker.descriptor.id, account, interrupted = true, manual = true)
                    }
                    throw cancel
                } catch (_: Exception) {
                    false
                }
                if (broker is TradovateBroker && progress?.execution?.issue == FlattenIssue.HTTP_429)
                    throttled += broker
                progress?.result(target, confirmed, stillAuthorized())
                    ?: FlattenOutcome(target, confirmed, checkProtection = broker is TradovateBroker && !confirmed)
            }
        } finally {
            withContext(NonCancellable) {
                storageMutex.withLock { bulkTargets.value -= reserved }
            }
        }
    }

    /** Observe configured children even when another account is selected. No network requests or per-child polling. */
    private suspend fun monitorCooldowns(registry: BrokerRegistry) {
        combine(registry.state, rules) { plugins, saved ->
            plugins.mapNotNull { broker ->
                val ids = saved[broker.descriptor.id]?.filterValues { it.cooldown != null }?.keys.orEmpty()
                if (ids.isEmpty()) null else broker to ids
            }
        }.distinctUntilChanged().collectLatest { targets ->
            storageMutex.withLock {
                balanceWatches.value = balanceWatches.value.filter { (key, watch) ->
                    targets.any { (broker, ids) -> broker === watch.broker && key.second in ids }
                }
            }
            coroutineScope {
                for ((broker, ids) in targets) launch {
                    broker.catalog.map { catalog -> catalog.accounts.map { it.id }.filter { it in ids } }
                        .distinctUntilChanged().collectLatest { children ->
                            storageMutex.withLock {
                                balanceWatches.value = balanceWatches.value.filter { (key, watch) ->
                                    watch.broker !== broker || key.second in children
                                }
                            }
                            coroutineScope {
                                for (id in children) launch {
                                    // Authorization and the session map may be replacing one another during reconnect.
                                    while (isActive) {
                                        val raw = runCatching { broker.openSession(id) }.getOrNull()
                                        if (raw == null) { delay(1_000); continue }
                                        combine(raw.state.map { it.balanceReading() }.distinctUntilChanged(),
                                            broker.market.map { it.connected }.distinctUntilChanged()) { reading, connected ->
                                            if (connected) reading else null
                                        }.distinctUntilChanged().collect {
                                            storageMutex.withLock { latchLoss(broker, id, raw.state.value) }
                                        }
                                    }
                                }
                            }
                        }
                }
            }
        }
    }

    /** Persist the end once even for an unselected child. No account refresh on a timer. */
    private suspend fun monitorLotFreezes(registry: BrokerRegistry) {
        combine(registry.state, rules) { brokers, saved ->
            brokers.flatMap { broker ->
                saved[broker.descriptor.id].orEmpty().mapNotNull { (id, rule) ->
                    rule.lotFrozenUntil?.let { Triple(broker, id, it) }
                }
            }
        }.distinctUntilChanged().collectLatest { targets ->
            coroutineScope {
                for ((broker, id) in targets) launch {
                    combine(broker.catalog.map { list -> list.accounts.any { it.id == id } }.distinctUntilChanged(),
                        broker.market.map { it.connected && it.tradingReady }.distinctUntilChanged()) { present, ready ->
                        present && ready
                    }.distinctUntilChanged().collectLatest observe@{ ready ->
                        if (!ready) return@observe
                        val session = runCatching { broker.openSession(id) }.getOrNull() ?: return@observe
                        val times = (broker as? BrokerExchangeClock)?.exchangeTimeMs
                            ?: session.state.map { it.dailyPnl }.distinctUntilChanged()
                        times.collect { checkLotFreeze(broker, id) }
                    }
                }
            }
        }
    }

    /** Monitor every configured child on connected logins, including accounts not selected in the UI. */
    suspend fun monitor(registry: BrokerRegistry) = coroutineScope {
        launch { monitorCooldowns(registry) }
        launch { monitorLotFreezes(registry) }
        val active = mutableMapOf<Pair<String, String>, Job>()
        val lastRefresh = mutableMapOf<Pair<String, String>, Long>()
        while (isActive) {
            active.entries.removeAll { it.value.isCompleted }
            // With no eligible login, suspend until the registry changes. No per-account timer.
            val plugins = registry.state.first { list ->
                list.any { it.capabilities.allowLocalPnlRules && it.capabilities.tradingDayPnl }
            }
            for (broker in plugins) {
                if (!broker.capabilities.allowLocalPnlRules) continue
                for (child in broker.catalog.value.accounts) {
                    if (pnlRule(broker, child.id) == null) continue
                    val key = broker.descriptor.id to child.id
                    if (child.readOnly || key in active) continue
                    active[key] = launch {
                        try {
                            val raw = broker.openSession(child.id)
                            val mutex = commands(broker, child.id)
                            suspend fun checkAccount() = mutex.withLock {
                                evaluate(broker, raw)
                                flattenIfPending(broker, raw)
                            }
                            checkAccount()
                            val time = clock.now().toEpochMilliseconds()
                            val last = lastRefresh[key]
                            val snapshotTime = raw.state.value.dailyPnl?.updatedAtMs
                            val due = (last == null || time - last !in 0..<20_000) &&
                                (snapshotTime == null || time - snapshotTime !in 0..<20_000)
                            if (due && pnlRule(broker, child.id) != null
                                && broker.market.value.let { it.connected && it.tradingReady }) {
                                lastRefresh[key] = time
                                refreshPnl(broker, child.id)
                                checkAccount()
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            // A catalog or connection can be replaced between iterations. Never retry a claimed close.
                        }
                    }
                }
            }
            delay(1_000)
        }
    }

    private suspend fun flattenIfPending(broker: BrokerPlugin, raw: AccountSession) {
        val id = raw.account.id
        val trigger = storageMutex.withLock {
            if ((broker.descriptor.id to id) in bulkTargets.value) return
            val current = pnlRule(broker, id) ?: return
            val trigger = current.trigger ?: return
            if (trigger.flattenStatus != FlattenStatus.WAITING || freshPnl(broker, raw)?.first != trigger.day) return
            // Saved before anything is sent: after a restart the flatten is not sent a second time.
            if (!persist(broker, id, current.copy(trigger = trigger.copy(flattenStatus = FlattenStatus.IN_PROGRESS)))) return
            trigger
        }
        try {
            val confirmed = try {
                withTimeoutOrNull(60_000) { flatten(broker, raw) } == true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
            storageMutex.withLock {
                val current = rule(broker, id)
                if (current.trigger?.day == trigger.day) {
                    val status = if (confirmed) FlattenStatus.FLAT else FlattenStatus.FAILED
                    persist(broker, id, current.copy(trigger = trigger.copy(flattenStatus = status)))
                    // Told also when the state could not be saved: the position may be open either way.
                    if (!confirmed) unread.update { it + FlattenFailure(broker.descriptor.id, raw.account) }
                }
            }
        } catch (cancel: CancellationException) {
            // The monitor ended before the outcome was saved: the screen was built again or closed. What was sent is not
            // known, and IN_PROGRESS stays saved, so nothing is sent again; the user is told to check at the broker. The
            // update does not suspend, so the cancellation cannot stop it.
            unread.update { it + FlattenFailure(broker.descriptor.id, raw.account, interrupted = true) }
            throw cancel
        }
    }

    /**
     * Cancels what could open, add or reverse, closes every position, and only then cancels the orders that were
     * reducing them: this app leaves a stop the user placed after the entry working until its position is confirmed
     * closed. The broker may not. Tradovate's close request cancels the contract's working orders itself, so after a
     * close that failed there the stop may be gone at the broker. Nothing with an unknown outcome is sent again.
     */
    private suspend fun flatten(
        broker: BrokerPlugin, raw: AccountSession, authorized: () -> Boolean = { true },
        progress: FlattenProgress? = null,
    ): Boolean {
        val hedging = broker.capabilities.hedging
        suspend fun ready(): Boolean {
            if (!authorized()) return false
            val state = withTimeoutOrNull(12_000) { broker.market.first { !it.connected || it.tradingReady } }
            return state?.connected == true && authorized() && (progress == null || raw.state.value.holdingsComplete)
        }
        suspend fun cancel(orderId: String): Boolean {
            if (!ready()) return false
            if (raw.state.value.orders.none { it.id == orderId }) return true
            progress?.cancelling = true
            val result = raw.cancelOrder(requestId(), orderId)
            if (result.outcome == CommandOutcome.UNKNOWN) {
                progress?.unknown = true
                return false
            }
            // Stop this account on a server throttle even if the order disappears concurrently.
            if (progress != null && !result.accepted) when (progress.execution.issue) {
                FlattenIssue.HTTP_429, FlattenIssue.HTTP_423, FlattenIssue.PENALTY -> return false
                else -> Unit
            }
            // A refused cancel is no failure once the order has gone: it filled, or the broker cancelled it with its position.
            val removed = withTimeoutOrNull(12_000) { raw.state.first { s -> s.orders.none { it.id == orderId } } } != null
            if (removed) {
                progress?.cancelling = false
                progress?.cancelled = true
            }
            return removed
        }
        /**
         * Orders that reduce no position now: entries, what is more than a position can take (see [reducesPosition]),
         * and whatever a closed position left behind. Entries go before the legs tied to them.
         */
        suspend fun cancelOpening(): Boolean {
            while (true) {
                val state = raw.state.value
                val opening = state.orders.filterNot { reducesPosition(state, hedging, it) }
                val order = opening.firstOrNull { !it.isProtection } ?: opening.firstOrNull() ?: return true
                if (!cancel(order.id)) return false
            }
        }
        if (!ready()) return false
        // A second and third pass close a position that came back: an exit that filled while its position was closing.
        repeat(3) {
            for (position in raw.state.value.positions) {
                if (!cancelOpening() || !ready()) return false
                if (raw.state.value.positions.none { it.id == position.id }) continue
                if (progress != null && raw.state.value.positions.none { it.id == position.id && it.side == position.side }) continue
                progress?.execution?.expectedSide = position.side
                val result = raw.closePosition(requestId(), position.id)
                if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) {
                    progress?.unknown = result.outcome == CommandOutcome.UNKNOWN
                    progress?.rejected = result.outcome == CommandOutcome.REJECTED
                    return false
                }
                progress?.waiting = true
                // A net account keeps one id for a contract: a position that reversed under it is closed too, and the next pass takes the new one.
                val closed = withTimeoutOrNull(12_000) { raw.state.first { s -> s.positions.none { it.id == position.id && it.side == position.side } } }
                if (closed == null) return false
                progress?.waiting = false
            }
            if (!cancelOpening()) return false
            if (raw.state.value.positions.isEmpty()) {
                // Nothing is left to protect: the protection of hedged positions goes too.
                for (order in raw.state.value.orders) if (!cancel(order.id)) return false
                if (raw.state.value.let { it.positions.isEmpty() && it.orders.isEmpty() }) {
                    if (!ready()) return false
                    if (progress == null || raw.state.value.let { it.positions.isEmpty() && it.orders.isEmpty() }) return true
                }
            }
        }
        return false
    }
}
