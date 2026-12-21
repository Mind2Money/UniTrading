package com.unitrading.tradovate

import com.unitrading.broker.CapacityQuota
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.TimeSource

// The display threshold is exclusive. Background pressure tiers are inclusive.
const val GLOBAL_HOURLY_WARNING = 4000
private const val PAUSE_OPTIONAL_AT = 4000
private const val PAUSE_DETAILS_AT = 4500
const val DRYRUN_HOURLY_LIMIT = 400
internal const val WINDOW_MS = 3_600_000L
internal const val DRYRUN_MIN_INTERVAL_MS = 1_000L
const val BROKER_LIMIT_MESSAGE = "当前券商API受到限制，请立即通过券商官方交易平台核对持仓、挂单及止损止盈状态。"
private const val BACKGROUND_RECOVERY_MS = 2_000L
private const val NOTICE_MS = 12_000L
private const val REMIND_AFTER_MS = 60_000L

enum class ApiPressure { NORMAL, YELLOW, ORANGE, RED }

/** Display-only evidence. The timestamp never participates in enforcement. */
data class ApiLimitCause(val signal: String, val observedAtMs: Long, val route: String)

data class ApiUsage(
    val rest: Int = 0, val ws: Int = 0, val showNotice: Boolean = false,
    val second: Int = 0, val minute: Int = 0, val nextReleaseMs: Long = 0,
    val dryrun: Int = 0, val dryrunNextMs: Long = 0, val cooldownMs: Long = 0,
    val persistence: String = "MEMORY", val pausedRoutes: Int = 0,
    // Only normalized, allowlisted names and relative times leave the budget.
    val routeWaitMs: Map<String, Long> = emptyMap(),
    val routeCauses: Map<String, ApiLimitCause> = emptyMap(), val loginCause: ApiLimitCause? = null,
) {
    val total get() = rest + ws
    val remaining get() = (GLOBAL_HOURLY_WARNING - total).coerceAtLeast(0)
    val fraction get() = total.toDouble() / GLOBAL_HOURLY_WARNING
    val pressure get() = pressureAt(total)
}

private fun pressureAt(total: Int) = when {
    total >= PAUSE_DETAILS_AT -> ApiPressure.RED
    total >= PAUSE_OPTIONAL_AT -> ApiPressure.ORANGE
    total >= 3500 -> ApiPressure.YELLOW
    else -> ApiPressure.NORMAL
}

internal const val PROTECTION_UNAVAILABLE = "当前券商限制保护订单提交，原保护订单未撤销，请稍后重试。"
internal const val STALE_TRADE = "排队期间券商触发限流，旧指令未发送，请重新核对最新账户状态。"

// Capture all active holds before the account lock. The final write route can depend
// on risk brackets or a protection relationship resolved only after taking the lock.
internal class TradeQueueStamp(
    val owner: ApiBudget, val revision: Long, val loginHeld: Boolean, val held: Set<String>,
    val requiresOco: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TradeQueueStamp>
    fun forReplacementCancel() = TradeQueueStamp(owner, revision, loginHeld, held, requiresOco = true)
}

internal enum class BudgetWork { REQUIRED, PRELOAD, FEE, AUTO_SEARCH, HISTORY_DETAILS }
internal fun ApiPressure.allows(work: BudgetWork) = when (work) {
    BudgetWork.REQUIRED -> true
    BudgetWork.HISTORY_DETAILS -> this < ApiPressure.RED
    else -> this < ApiPressure.ORANGE
}

internal enum class RequestClass { P0, P1, P2, P3, P4 }
internal fun requestClass(route: String, work: BudgetWork, emergency: Boolean = false) = when {
    emergency -> RequestClass.P0
    work != BudgetWork.REQUIRED -> RequestClass.P4
    route == "order/dryrun" || route == "contract/suggest" || route == "md/getChart" -> RequestClass.P3
    route.startsWith("order/") && route != "order/items" -> RequestClass.P1
    else -> RequestClass.P2
}

/** One process-wide namespace for real connections. Tests can supply a separate virtual clock. */
class TradovateRequestBudgets(
    internal val timeSource: TimeSource = TimeSource.Monotonic,
    private val wallTime: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val origin = timeSource.markNow()
    private fun now() = origin.elapsedNow().inWholeMilliseconds
    private data class User(val env: TradovateEnvironment, val user: Long)
    private data class Entry(val budget: ApiBudget, val clients: Int, val idleSince: Long = 0)
    private val users = MutableStateFlow<Map<User, Entry>>(emptyMap())

    internal fun acquire(s: TradovateSession): ApiBudget {
        val key = User(s.environment, s.userId)
        while (true) {
            val old = users.value
            val time = now()
            val kept = old.filterValues { it.clients > 0 || time - it.idleSince < WINDOW_MS || it.budget.hasRestriction() }
            val entry = kept[key] ?: Entry(ApiBudget(wallTime, ::now), 0)
            if (users.compareAndSet(old, kept + (key to entry.copy(clients = entry.clients + 1)))) return entry.budget
        }
    }

    internal fun release(s: TradovateSession, b: ApiBudget) {
        val key = User(s.environment, s.userId)
        users.update { map ->
            val entry = map[key] ?: return@update map
            if (entry.budget !== b || entry.clients == 0) map
            else map + (key to entry.copy(clients = entry.clients - 1, idleSince = now()))
        }
    }

    companion object { val shared = TradovateRequestBudgets() }
}

/** The host uses a pseudonymous file name. Values contain no credentials, IDs or payloads. */
interface ApiBudgetStore {
    suspend fun read(): String?
    suspend fun write(value: String)
}

// Keep v1 readable. Offline time ages local counters only, never a real broker hold.
@Serializable
private data class Checkpoint(
    val version: Int, val rest: List<Long>, val ws: List<Long>, val dry: List<Long>,
    val cooldown: Long, val routes: Map<String, Long>, val remind: Long, val pace: Long,
    val savedAtMs: Long? = null,
)

private fun ArrayDeque<Long>.since(cutoff: Long): Int {
    var left = 0
    var right = size
    while (left < right) {
        val middle = (left + right) ushr 1
        if (this[middle] <= cutoff) left = middle + 1 else right = middle
    }
    return size - left
}

internal data class BudgetGauge(val usage: ApiUsage, val alerts: Long, val limits: Long,
    val late: Long, val recoveries: Long, val blocked: Long, val dryBlocked: Long,
    val deferred: Long, val skipped: Long, val classes: List<Long>, val risk: Long)

/** Locks are never held across network or disk I/O. All admissions, responses and
 * expiry decisions for one login use the same monotonic timeline. */
internal class ApiBudget(
    private val wallTime: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val now: () -> Long,
) {
    private val lock = Mutex()
    private val io = Mutex()
    private val rest = ArrayDeque<Long>()
    private val ws = ArrayDeque<Long>()
    private val dry = ArrayDeque<Long>()
    val capacityLock = Mutex()
    private var lastDryrun: Long? = null
    private val pausedRoutes = mutableMapOf<String,Long>()
    // Per-login bounds on outstanding handshakes, not a rate or a recovery period.
    private val chartStarts = PrioritySlots(4)
    private val ticketStarts = PrioritySlots(2)
    // Progress is only used to distinguish concurrent successful chart opens
    // from a server that keeps refusing every ticket. No ticket is retained here.
    private val chartOpens = MutableStateFlow(0L)
    val chartProgress get() = chartOpens.value
    fun chartOpened() = chartOpens.update { it + 1 }
    private val chartHoldUntil = MutableStateFlow(0L)
    private val causes = mutableMapOf<String, ApiLimitCause>()
    private var loginCause: ApiLimitCause? = null
    internal fun elapsedMs() = now()
    // A short server wait may expire while a caller still waits for a queue slot.
    // Epochs survive expiry. Only whitelisted route names can enter this bounded map.
    private var loginEpoch = 0L
    private val routeEpochs = mutableMapOf<String, Long>()
    private fun epoch(route: String) = maxOf(loginEpoch,routeEpochs[route] ?: 0L)
    private var until = 0L
    private var nextNotice = 0L
    private var noticeUntil = 0L
    private var lastWire = 0L
    internal val journalGroup by lazy { ApiRequestLog.newGroup() }
    private var serial = 0L
    private var alerts = 0L
    private var limits = 0L
    private var late = 0L
    private var recoveries = 0L
    private var blocked = 0L
    private var dryBlocked = 0L
    private var skipped = 0L
    private var deferred = 0L
    private val classes = LongArray(RequestClass.entries.size)
    private var risk = 0L
    private val usage = MutableStateFlow(ApiUsage())
    val state = usage.asStateFlow()
    val pressure get() = state.value.pressure
    // Keep P4 quiet for a short time after a marginal 4000 -> 3999 transition.
    // Display and P0-P3 admission always use the exact window, never this delay.
    private val resumeBackgroundAt = MutableStateFlow(0L)
    // The reader records deadlines at receipt, even if the requesting coroutine is
    // not scheduled until later. A newer response can extend, never shorten, a hold.
    suspend fun awaitChartStart() {
        while (true) {
            val wait = lock.withLock {
                val t = now()
                expire(t)
                val route = "md/getChart"
                val end = pausedRoutes[route] ?: 0L
                if (until > t || end > t && causes[route]?.signal in setOf("p-captcha", "p-ticket (p-time ?)"))
                    check(t, route)
                remaining(end, t)
            }
            if (wait == 0L) return
            delay(wait)
        }
    }

    suspend fun <T : Any> chartStart(retry: Boolean, matching: Boolean, preferred: () -> Boolean,
        owner: Job?, block: suspend () -> T): T {
        val canWait = retry || matching
        var waited = retry
        suspend fun start() = chartStarts.withPermit(preferred, urgent = retry) {
            // A previous handshake can have received another ticket while this
            // caller was waiting for a slot. Release both slots before sleeping.
            if (canWait && chartHoldUntil.value > now()) null else block()
        }
        while (true) {
            owner?.ensureActive()
            if (canWait) {
                if (chartHoldUntil.value > now()) waited = true
                if (owner == null) awaitChartStart() else withContext(owner) { awaitChartStart() }
            }
            val result = if (waited) ticketStarts.withPermit(preferred, urgent = retry) { start() } else start()
            if (result != null) return result
        }
    }

    fun permits(work: BudgetWork): Boolean = permits(pressure, work, now())
    private fun permits(level: ApiPressure, work: BudgetWork, t: Long) =
        !(work == BudgetWork.PRELOAD && t < chartHoldUntil.value) &&
            level.allows(work) && (work == BudgetWork.REQUIRED || work == BudgetWork.HISTORY_DETAILS ||
            level == ApiPressure.NORMAL || t >= resumeBackgroundAt.value)
    private var persistence = "MEMORY"
    private var restored = false
    // A clock rollback while running must not date a fresh checkpoint in the past.
    private var wallAnchor = 0L
    private var anchorTime = 0L
    private var revision = 0L
    private var saved = 0L
    private var nextSave = 0L
    val diagnosticOwner = Any()
    private var protectionRevision = 0L
    private val protectionPending = MutableStateFlow(false)
    val needsCheckpoint get() = protectionPending.value
    private val userUntil = MutableStateFlow(0L)
    private val routeUntil = MutableStateFlow(0L)
    fun hasRestriction() = paused() || routeUntil.value > now()
    fun paused() = userUntil.value > now()
    fun waitMs() = (userUntil.value - now()).coerceAtLeast(0)
    private fun remaining(end: Long, time: Long) = (end - time).coerceAtLeast(0L)
    private fun deadline(at: Long, delta: Long) = at + delta.coerceIn(0L, Long.MAX_VALUE - at)

    private fun expire(t: Long) {
        val wasPaused = pressureAt(rest.size + ws.size) >= ApiPressure.ORANGE
        val cutoff = t - WINDOW_MS
        for (q in listOf(rest,ws,dry)) while (q.isNotEmpty() && q.first() <= cutoff) {
            q.removeFirst()
            revision++
        }
        if (wasPaused && pressureAt(rest.size + ws.size) == ApiPressure.YELLOW)
            resumeBackgroundAt.value = deadline(t, BACKGROUND_RECOVERY_MS)
        if (pausedRoutes.entries.removeAll { it.value <= t }) {
            causes.keys.retainAll(pausedRoutes.keys)
            revision++
        }
        if (until != 0L && t >= until) {
            until = 0
            userUntil.value = 0
            loginCause = null
            recoveries++
            revision++
        }
        if (rest.size + ws.size <= GLOBAL_HOURLY_WARNING) noticeUntil = 0L
    }

    private fun publish(t: Long) {
        fun untilRelease(q: ArrayDeque<Long>) = q.firstOrNull()?.let { WINDOW_MS - (t-it) } ?: 0L
        val next = when {
            rest.isEmpty() -> untilRelease(ws)
            ws.isEmpty() -> untilRelease(rest)
            else -> minOf(untilRelease(rest),untilRelease(ws))
        }
        val u = ApiUsage(rest.size, ws.size, t < noticeUntil,
            rest.since(t-1000) + ws.since(t-1000), rest.since(t-60000) + ws.since(t-60000),
            next,dry.size,untilRelease(dry),remaining(until,t),persistence,pausedRoutes.size,
            if (pausedRoutes.isEmpty()) emptyMap() else pausedRoutes.mapValues { remaining(it.value,t) },
            causes.toMap(), loginCause)
        usage.value = u
        ApiDiagnostics.meter?.budget(diagnosticOwner,BudgetGauge(u,alerts,limits,late,recoveries,blocked,dryBlocked,
            deferred,skipped,classes.toList(),risk))
    }

    suspend fun tick() = lock.withLock { val t = now(); expire(t); publish(t) }

    suspend fun defer() = lock.withLock {
        val t = now()
        expire(t)
        deferred++
        publish(t)
    }

    private fun check(t: Long, route: String) {
        val global = until > t
        if (!global && (pausedRoutes[route] ?: 0) <= t) return
        blocked++
        publish(t)
        if (riskEndpoint(route)) throw RiskReadFailure(if (global) RuleState.THROTTLED else RuleState.PENALTY,
            remaining(if (global) until else pausedRoutes.getValue(route), t))
        throw TradovateRemoteException(if (global) NOT_SENT else PENALTY_STATUS,
            if (global) BROKER_LIMIT_MESSAGE else "券商时间惩罚尚未结束，未发送请求").also { it.unsentRoute = route }
    }

    suspend fun tradeStamp(): TradeQueueStamp = lock.withLock {
        val t = now()
        expire(t)
        TradeQueueStamp(this, revision, until > t, pausedRoutes.keys.toSet())
    }

    // Called under the same mutex as observe() and the final send counter. A local
    // pressure change can never advance loginEpoch or an endpoint epoch.
    private fun verifyTrade(t: Long, route: String, stamp: TradeQueueStamp?) {
        if (stamp == null) return
        val replacing = stamp.requiresOco && route == "order/cancelorder"
        fun changed(path: String) = epoch(path) > stamp.revision
        fun held(path: String) = path in stamp.held || (pausedRoutes[path] ?: 0L) > t
        val stale = stamp.owner !== this || changed(route) || replacing && changed("order/placeoco")
        val global = until > t
        if (!stale && !global && !stamp.loginHeld && !held(route) && !(replacing && held("order/placeoco"))) return
        blocked++
        publish(t)
        val message = when {
            replacing -> PROTECTION_UNAVAILABLE + if (stale) "请重新核对最新账户状态。" else ""
            global -> BROKER_LIMIT_MESSAGE + if (stale) STALE_TRADE else ""
            stale || stamp.loginHeld || route !in pausedRoutes -> STALE_TRADE
            else -> "券商暂时限制此操作，指令未发送，请重新核对最新账户状态。"
        }
        throw TradovateRemoteException(if (global) NOT_SENT else PENALTY_STATUS, message)
    }

    suspend fun checkRoute(route: String, trade: TradeQueueStamp? = null) = lock.withLock {
        val t = now()
        expire(t)
        val key = safeRoute(route)
        verifyTrade(t, key, trade)
        check(t, key)
        epoch(key)
    }

    /** Returns the sequence of the actual wire hand-off, or null for optional work. */
    suspend fun admit(webSocket: Boolean, route: String, work: BudgetWork, emergency: Boolean = false,
        isRisk: Boolean = false, queuedEpoch: Long? = null, trade: TradeQueueStamp? = null): Long? = lock.withLock {
        currentCoroutineContext().ensureActive()
        val t = now()
        expire(t)
        val key = safeRoute(route)
        verifyTrade(t, key, trade)
        check(t,key)
        if (queuedEpoch != null && queuedEpoch != epoch(key)) {
            blocked++
            publish(t)
            throw TradovateRemoteException(NOT_SENT, "排队期间券商触发限流，旧请求未发送，请核对最新状态")
                .also { it.unsentRoute = key }
        }
        val before = pressureAt(rest.size + ws.size)
        if (!permits(before, work, t)) {
            skipped++
            publish(t)
            return@withLock null
        }
        (if (webSocket) ws else rest).addLast(t)
        classes[requestClass(route, work, emergency).ordinal]++
        if (isRisk) risk++
        if (route == "order/dryrun") lastDryrun = t
        lastWire = t
        if (rest.size + ws.size == GLOBAL_HOURLY_WARNING + 1 && t >= nextNotice) {
            noticeUntil = deadline(t,NOTICE_MS)
            nextNotice = deadline(t,REMIND_AFTER_MS)
            alerts++
        }
        revision++
        publish(t)
        ++serial
    }

    suspend fun dispatch(webSocket: Boolean, work: BudgetWork = BudgetWork.REQUIRED) =
        admit(webSocket,"other",work) != null

    // A response belongs to the host which sent the request, even after a host change.
    // Each wire observes the raw status exactly once, including abandoned WS requests.
    suspend fun observe(sequence: Long?, route: String?, status: Int, data: JsonObject? = null,
        standardHost: Boolean = true, retryAfterMs: Long? = null, penaltyMs: Long? = data?.penaltyMs(), webSocket: Boolean = false) {
        if (status != 429 && penaltyMs == null) return
        withContext(NonCancellable) {
            lock.withLock {
                val t = now()
                expire(t)
                val plan = if (status == 429) restriction429(standardHost, retryAfterMs, penaltyMs, route != null) else null
                val routeWait = plan?.routeMs ?: penaltyMs
                val signal = when {
                    status == 429 -> if (webSocket) "WS 429" else "HTTP 429"
                    data?.bool("p-captcha") == true -> "p-captcha"
                    data?.ticket() != null -> if (data.waitSeconds() != null) "p-ticket + p-time" else "p-ticket (p-time ?)"
                    else -> "p-time"
                }
                val cause = ApiLimitCause(signal, wallTime(), route?.let(::safeRoute) ?: "other")
                if (plan != null && plan.login) {
                    loginEpoch = revision + 1
                    limits++
                    if (sequence == null || sequence < serial) late++
                    // NT Connect's clock starts at the latest call, Retry-After at receipt.
                    val start = if (sequence == null) t else lastWire
                    val end = if (plan.hourFromLastCall) deadline(start, WINDOW_MS) else t
                    if (maxOf(end, deadline(t, plan.serverWaitMs)) >= until) loginCause = cause
                    until = maxOf(until, end, deadline(t, plan.serverWaitMs))
                    userUntil.value = until
                }
                if (route != null && routeWait != null) {
                    val key = safeRoute(route)
                    // Even an immediately expired ticket invalidates an older queued write.
                    if (routeWait > 0 || key.startsWith("order/") && key != "order/dryrun" && key != "order/items")
                        routeEpochs[key] = revision + 1
                    if (routeWait > 0) {
                        val end = maxOf(pausedRoutes[key] ?: 0, deadline(t, routeWait))
                        if (end == deadline(t, routeWait)) causes[key] = cause
                        pausedRoutes[key] = end
                        if (key == "md/getChart") chartHoldUntil.value = end
                        routeUntil.value = maxOf(routeUntil.value, end)
                    }
                }
                protectionRevision = ++revision
                protectionPending.value = true
                publish(t)
            }
        }
    }

    // The caller serializes searches via capacityLock. A reservation survives a queue cancellation.
    suspend fun dryDelay(trace: CapacityTrace?): Long = lock.withLock {
        val t = now()
        expire(t)
        if (dry.size >= DRYRUN_HOURLY_LIMIT) {
            dryBlocked++
            trace?.quota(dry,t,true)
            publish(t)
            throw DryrunHourlyLimitReached(CapacityQuota(dry.size,DRYRUN_HOURLY_LIMIT,WINDOW_MS - (t - dry.first())))
        }
        check(t,"order/dryrun")
        val last = listOfNotNull(dry.lastOrNull(), lastDryrun).maxOrNull() ?: return@withLock 0L
        (DRYRUN_MIN_INTERVAL_MS - (t-last)).coerceIn(0L,DRYRUN_MIN_INTERVAL_MS)
    }

    suspend fun reserve(trace: CapacityTrace?) = lock.withLock {
        val t = now()
        expire(t)
        check(t,"order/dryrun")
        check(dry.size < DRYRUN_HOURLY_LIMIT)
        dry.addLast(t)
        trace?.quota(dry,t,false)
        revision++
        publish(t)
    }

    suspend fun restore(store: ApiBudgetStore?) {
        if (store == null) return
        io.withLock {
            if (restored) return
            val value = try {
                withContext(Dispatchers.Default) { store.read()?.let { Json.decodeFromString<Checkpoint>(it) } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                lock.withLock { persistence = "READ_FAILED"; publish(now()) }
                return
            }
            lock.withLock {
                val t = now()
                anchorTime = t
                wallAnchor = wallTime().coerceAtLeast(0L)
                if (value != null && serial == 0L && revision == 0L) {
                    if (value.version !in 1..2 || value.dry.size > DRYRUN_HOURLY_LIMIT ||
                        value.remind !in 0..REMIND_AFTER_MS || value.pace !in 0..DRYRUN_MIN_INTERVAL_MS ||
                        value.cooldown < 0L || value.routes.values.any { it <= 0 } ||
                        listOf(value.rest,value.ws,value.dry).any { q ->
                            q.any { it !in 1..WINDOW_MS } || q.indices.any { it>0 && q[it]<q[it-1] }
                        } || value.routes.keys.any { it != safeRoute(it) }) {
                        persistence = "INVALID"
                        publish(t)
                        return
                    }
                    // Use wall time only at the restart boundary. A rollback or an undated
                    // v1 snapshot cannot release a reservation. Runtime expiry stays monotonic.
                    val stamp = value.savedAtMs
                    val wall = wallAnchor
                    if (stamp != null && stamp > wallAnchor) wallAnchor = stamp
                    val elapsed = if (stamp != null && stamp > 0 && wall >= stamp)
                        (wall - stamp).coerceAtMost(WINDOW_MS) else 0L
                    fun load(q: ArrayDeque<Long>, rows: List<Long>) {
                        for (life in rows) if (life > elapsed) q.addLast(t - (WINDOW_MS - life + elapsed))
                    }
                    load(rest,value.rest); load(ws,value.ws); load(dry,value.dry)
                    until = if (value.cooldown > 0) deadline(t,value.cooldown) else 0
                    userUntil.value = until
                    value.routes.forEach { (k,v) -> pausedRoutes[k] = deadline(t,v) }
                    chartHoldUntil.value = pausedRoutes["md/getChart"] ?: 0L
                    routeUntil.value = pausedRoutes.values.maxOrNull() ?: 0L
                    nextNotice = deadline(t,value.remind.coerceIn(0,REMIND_AFTER_MS) - elapsed)
                    val pace = value.pace.coerceIn(0,DRYRUN_MIN_INTERVAL_MS) - elapsed
                    if (pace > 0) lastDryrun = t - (DRYRUN_MIN_INTERVAL_MS - pace)
                }
                restored = true
                persistence = if (value == null) "READY" else "RESTORED"
                publish(t)
            }
        }
    }

    suspend fun save(store: ApiBudgetStore?, force: Boolean = false, protectionOnly: Boolean = false) {
        if (store == null) return
        io.withLock {
            val (version, value) = lock.withLock {
                val t = now()
                expire(t)
                if (!restored || protectionOnly && !needsCheckpoint ||
                    !force && (revision == saved || t < nextSave)) return
                nextSave = t + 5000
                fun ages(q: ArrayDeque<Long>) = q.map { WINDOW_MS - (t - it) }
                wallAnchor = maxOf(wallTime(), deadline(wallAnchor, t - anchorTime))
                anchorTime = t
                revision to Checkpoint(2,ages(rest),ages(ws),ages(dry),remaining(until,t),
                    pausedRoutes.mapValues { remaining(it.value,t) },remaining(nextNotice,t),
                    lastDryrun?.let { (DRYRUN_MIN_INTERVAL_MS - (t-it)).coerceAtLeast(0L) } ?: 0, wallAnchor)
            }
            try {
                withContext(Dispatchers.Default) { store.write(Json.encodeToString(value)) }
                saved = version
                lock.withLock {
                    if (protectionRevision <= version) protectionPending.value = false
                    persistence = "SAVED"
                    val t = now()
                    expire(t)
                    publish(t)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { lock.withLock { persistence = "WRITE_FAILED"; publish(now()) } }
        }
    }
}

// A null/empty placeholder, JSON object, boolean or non-finite delay alone is
// not a penalty. A real ticket without usable timing retains the conservative hold.
internal fun JsonObject.ticket(): String? = (this["p-ticket"] as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && !it.trim().equals("null", true) }
internal fun JsonObject.waitSeconds() = str("p-time")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
internal fun JsonObject.hasTicket() = ticket() != null || (waitSeconds() ?: 0.0) > 0 || bool("p-captcha") == true

internal fun JsonObject.penaltyMs(): Long? {
    if (!hasTicket()) return null
    val wait = waitSeconds()?.let { ceil(it * 1000).toLong() } ?: WINDOW_MS
    return if (bool("p-captcha") == true) maxOf(wait, WINDOW_MS) else wait
}

internal data class Restriction429(
    val login: Boolean, val hourFromLastCall: Boolean, val serverWaitMs: Long, val routeMs: Long?,
)

internal fun restriction429(standardHost: Boolean, retryAfterMs: Long?, penaltyMs: Long?, knownRoute: Boolean): Restriction429 {
    val wait = retryAfterMs?.takeIf { it > 0 } ?: 0L
    // The documented NT Connect raw 429 takes precedence over any shorter hint.
    // On a redirected gateway use an explicit endpoint penalty or server deadline.
    // Without reliable scope or timing, keep the conservative login-wide safety hold.
    if (!standardHost && knownRoute && penaltyMs != null && penaltyMs > 0)
        return Restriction429(false, false, 0, maxOf(wait, penaltyMs))
    return Restriction429(true, standardHost || wait == 0L, wait, penaltyMs)
}

internal fun standardLimitHost(host: String) = TradovateEnvironment.entries.any {
    host == it.host || host == it.marketHost
}
