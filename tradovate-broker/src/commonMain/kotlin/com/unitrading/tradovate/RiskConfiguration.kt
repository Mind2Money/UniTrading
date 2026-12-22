package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal const val LIMITS = "userAccountPositionLimit"
internal const val PARAMETERS = "userAccountRiskParameter"
private const val DENIAL_MS = 60_000L
private const val MAX_ACCOUNT_IDS = 50

internal enum class RuleState {
    LOADING, AVAILABLE, EMPTY, MISSING, INACTIVE, INVALID, UNSUPPORTED, DENIED, UNAUTHORIZED, FORBIDDEN,
    PENALTY, CAPTCHA, THROTTLED, LOCKED, TIMEOUT, SERVER, FAILED, COOLDOWN
}

internal data class RuleOwner(val environment: TradovateEnvironment, val api: String, val user: Long, val account: Long)
internal data class RuleScope(val contract: Long?, val product: Long?, val exchange: Long?, val productType: String?,
    val group: Long?, val discountGroup: Long?, val fungibleProduct: Long?, val verification: String?)
internal data class PositionRule(val id: Long, val active: Boolean, val totalBy: String, val scope: RuleScope,
    val timePeriod: Long?, val longLimit: Long?, val shortLimit: Long?, val exposedLimit: Long?,
    val fungibleExposedLimit: Long?, val unsupported: Boolean)
internal data class RiskParameter(val id: Long, val parent: Long, val scope: RuleScope, val hard: Boolean?,
    val maxOpeningOrderQty: Long?, val maxClosingOrderQty: Long?, val unsupported: Boolean,
    val fungibleOpening: Long? = null, val fungibleClosing: Long? = null)
internal data class ParameterRead(val state: RuleState, val at: Long, val values: List<RiskParameter> = emptyList())
internal data class RiskConfiguration(val owner: RuleOwner, val version: Long, val state: RuleState, val at: Long,
    val rules: List<PositionRule> = emptyList(), val parameters: Map<Long, ParameterRead> = emptyMap(),
    val historical: Boolean = false) {
    val source = "USER_ACCOUNT_RISK"
    // Preserve the published native quantity. Never translate a group, weight or fungible unit into lots.
    val unit = "API_QUANTITY"
    // Validity covers only the described parent records. A pending/absent parameter is unknown.
    val valid get() = !historical && state == RuleState.AVAILABLE
    val coversAllConstraints = false
}

private fun JsonObject.number(name: String, min: Long = 0): Long? {
    val raw = get(name) ?: return null
    val p = raw.jsonPrimitive
    require(!p.isString)
    return requireNotNull(p.longOrNull?.takeIf { it >= min && (min == 1L || it <= Int.MAX_VALUE.toLong()) })
}
private fun JsonObject.idOf(name: String) = requireNotNull(number(name, 1))
private fun JsonObject.flag(name: String): Boolean? = get(name)?.jsonPrimitive?.let {
    require(!it.isString)
    requireNotNull(it.booleanOrNull)
}
private fun JsonObject.string(name: String) = get(name)?.jsonPrimitive?.let {
    require(it.isString && it.content.isNotBlank())
    it.content
}
private val scopeFields = setOf("contractId","productId","exchangeId","productType","contractGroupId",
    "riskDiscountContractGroupId","fungibleProductId","productVerificationStatus")
private val ruleFields = scopeFields + setOf("id","accountId","active","totalBy","riskTimePeriodId","longLimit",
    "shortLimit","exposedLimit","fungibleExposedLimit","description")
private val parameterFields = scopeFields + setOf("id","userAccountPositionLimitId","hardLimit","maxOpeningOrderQty","maxClosingOrderQty",
    "fungibleMaxOpeningOrderQty","fungibleMaxClosingOrderQty")
private fun JsonObject.scope() = RuleScope(number("contractId",1),number("productId",1),number("exchangeId",1),
    string("productType"),number("contractGroupId",1),number("riskDiscountContractGroupId",1),
    number("fungibleProductId",1),string("productVerificationStatus"))
private fun RuleScope.unsupported() = group != null || discountGroup != null || fungibleProduct != null || verification != null

/** Strict ownership first, never infer it from array order. A conflicting duplicate invalidates this read. */
internal fun parsePositionRules(data: JsonElement, accounts: Set<Long>): Map<Long, List<PositionRule>> {
    val seen = mutableMapOf<Long, JsonObject>()
    val result = mutableMapOf<Long, MutableList<PositionRule>>()
    for (item in data.jsonArray) {
        val row = item.jsonObject
        val account = row.idOf("accountId")
        require(account in accounts)
        val id = row.idOf("id")
        val old = seen.put(id, row)
        if (old != null) { require(old == row); continue }
        val scope = row.scope()
        val total = requireNotNull(row.string("totalBy"))
        val unknown = row.keys.any { it !in ruleFields } || scope.unsupported() ||
            total !in setOf("Contract","Product","Overall","Exchange","ProductType") ||
            "riskTimePeriodId" in row || "fungibleExposedLimit" in row &&
            (total != "Overall" || scope.contract != null || scope.product != null || scope.exchange != null ||
                scope.productType?.let { it != "Futures" } == true ||
                row.keys.any { it in setOf("exposedLimit","shortLimit","longLimit") })
        val rule = PositionRule(id, requireNotNull(row.flag("active")), total, scope, row.number("riskTimePeriodId",1),
            row.number("longLimit"), row.number("shortLimit"), row.number("exposedLimit"), row.number("fungibleExposedLimit"), unknown)
        result.getOrPut(account) { mutableListOf() }.add(rule)
    }
    return result
}

internal fun parseRiskParameters(data: JsonElement, parent: Long): List<RiskParameter> {
    val seen = mutableMapOf<Long, JsonObject>()
    return data.jsonArray.mapNotNull {
        val row = it.jsonObject
        require(row.idOf("userAccountPositionLimitId") == parent)
        val id = row.idOf("id")
        val old = seen.put(id, row)
        if (old != null) { require(old == row); return@mapNotNull null }
        val scope = row.scope()
        RiskParameter(id, parent, scope, row.flag("hardLimit"), row.number("maxOpeningOrderQty"),
            row.number("maxClosingOrderQty"), scope.unsupported() || row.keys.any { key -> key !in parameterFields },
            row.number("fungibleMaxOpeningOrderQty"), row.number("fungibleMaxClosingOrderQty"))
    }
}

private val readRoutes = setOf("$LIMITS/deps","$LIMITS/ldeps","$PARAMETERS/deps")
internal fun riskEndpoint(path: String) = path.substringBefore('?') in readRoutes

/** Never infer permission to trade from permission to read, or from an HTTP status alone. */
internal class RiskReadFailure(val state: RuleState, val waitMs: Long = 0L) : Exception()
internal fun riskFailure(status: Int, details: JsonObject?, path: String): RiskReadFailure? {
    val seconds = details?.str("p-time")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val wait = seconds?.let { kotlin.math.ceil(it * 1000).toLong() } ?: 0L
    val resource = path.substringBefore('/')
    val reason = details?.str("errorText")?.trim()
    val state = when {
        status == 429 -> RuleState.THROTTLED
        status == 423 -> RuleState.LOCKED
        status == 401 -> RuleState.UNAUTHORIZED
        status >= 500 -> RuleState.SERVER
        details?.bool("p-captcha") == true -> RuleState.CAPTCHA
        details?.hasTicket() == true -> RuleState.PENALTY
        // Only an explicit, resource-specific refusal on a single-parent read. The documented
        // generic "Access is denied" is ambiguous (including a missing/inaccessible parent).
        status == 403 && path.substringBefore('?').endsWith("/deps") &&
            reason.equals("Permission denied: $resource", ignoreCase = true) -> RuleState.DENIED
        status == 403 -> RuleState.FORBIDDEN
        status !in 200..299 || reason != null || details?.get("errorCode") != null -> RuleState.FAILED
        else -> return null
    }
    return RiskReadFailure(state, wait)
}

/** All state transitions use the broker mutex. The worker releases it before entering the REST queue. */
internal class RiskReader(
    private val scope: CoroutineScope, private val lock: Mutex, private val now: () -> Long,
    private val eligible: (Long) -> Boolean, private val owner: (Long) -> RuleOwner,
    private val changed: () -> Unit,
    private val get: suspend (String, () -> Boolean) -> JsonElement
) {
    private class Slot(var record: RiskConfiguration) {
        val contracts = mutableMapOf<Long, Long?>()
        var requested = false
        val requestedParents = mutableSetOf<Long>()
    }
    private data class Read(val slots: List<Slot>, val parent: Long? = null) {
        val ids = slots.map { it.record.owner.account }
        val path = when {
            parent != null -> "$PARAMETERS/deps?masterid=$parent"
            ids.size == 1 -> "$LIMITS/deps?masterid=${ids.single()}"
            else -> "$LIMITS/ldeps?masterids=${ids.joinToString(",")}"
        }
    }
    private var serial = 0L
    private var worker: Job? = null
    private var pausedUntil = 0L
    private var ready = false
    private val slots = linkedMapOf<Long, Slot>()
    private val denied = mutableMapOf<Pair<RuleOwner, Long?>, Long>()
    private val previous = mutableMapOf<Long, RiskConfiguration>()
    private fun count(metric: Measure) { ApiDiagnostics.meter?.metric(metric) }

    fun beginSync(newLogin: Boolean) {
        ready = false
        if (newLogin) { denied.clear(); previous.clear() }
        else for ((id, s) in slots) if (s.record.valid) previous[id] = s.record
        slots.clear()
        changed()
    }

    fun ready(ids: List<Long>) {
        ready = true
        val allowed = ids.filter(eligible).toSet()
        previous.keys.retainAll(allowed)
        denied.keys.removeAll { it.first.account !in allowed }
        allowed.forEach { reset(it, authorizationChanged = false) }
        changed()
        start(afterLogin = true)
    }

    fun stop() { worker?.cancel() }

    fun invalidate(account: Long?, authorizationChanged: Boolean = false) {
        if (!ready) return
        val targets = if (account == null) slots.keys.toList() else listOf(account)
        targets.forEach { reset(it, authorizationChanged) }
        changed()
        start()
    }

    private fun reset(id: Long, authorizationChanged: Boolean) {
        val old = slots.remove(id)
        if (authorizationChanged || !eligible(id)) {
            denied.keys.removeAll { it.first.account == id }
            previous.remove(id)
        } else if (old?.record?.valid == true) previous[id] = old.record
        if (!eligible(id)) return
        val subject = owner(id)
        val time = now()
        denied.entries.removeAll { it.value <= time }
        val status = when {
            (subject to null) in denied -> RuleState.DENIED
            time < pausedUntil -> RuleState.COOLDOWN
            else -> RuleState.LOADING
        }
        val slot = Slot(RiskConfiguration(subject, ++serial, status, time))
        if (old != null && !authorizationChanged) slot.contracts.putAll(old.contracts)
        slots[id] = slot
    }

    fun ownerOf(parent: Long?) = slots.values.singleOrNull { s ->
        s.record.rules.any { it.id == parent }
    }?.record?.owner?.account
    fun parameterOwner(id: Long?) = slots.values.singleOrNull { s ->
        s.record.parameters.values.any { p -> p.values.any { it.id == id } }
    }?.record?.owner?.account
    fun version(id: Long) = slots[id]?.record?.version
    fun snapshot(id: Long) = slots[id]?.record?.takeIf { eligible(id) && it.owner == owner(id) }
    // A retained previous record is never returned as the current version.
    fun historical(id: Long) = previous[id]?.takeIf { eligible(id) && it.owner == owner(id) }?.copy(historical = true)

    fun relevant(rule: PositionRule, contract: Long, product: Long?) = rule.active && !rule.unsupported &&
        (rule.scope.contract == null || rule.scope.contract == contract) &&
        (rule.scope.product == null || rule.scope.product == product) &&
        (rule.scope.productType == null || rule.scope.productType == "Futures")

    fun paused() = now() < pausedUntil

    fun demand(id: Long, contract: Long, product: Long?) {
        val slot = slots[id] ?: return
        if (!eligible(id)) return
        slot.contracts[contract] = product
        if (slot.record.state == RuleState.LOADING && worker?.isActive != true) start()
        if (slot.record.valid && slot.record.rules.any { relevant(it, contract, product) }) {
            count(Measure.CONFIG_HIT)
            if (slot.record.rules.any { it.id !in slot.requestedParents && relevant(it, contract, product) }) start()
        }
    }

    // The negative read cache expires after a minute. The last explicit decision
    // for this live record still identifies an unopened ticket. Never start a
    // fallback on an ambiguous error, a partial load, or an endpoint pause.
    fun explicitlyDenied(id: Long, contract: Long, product: Long?): Boolean {
        val rec = snapshot(id) ?: return false
        if (!ready || now() < pausedUntil || rec.historical) return false
        if (rec.state == RuleState.DENIED) return true
        if (!rec.valid) return false
        // A newly recognized fungible parent must never enable a new dry-run fallback.
        if (rec.rules.any { it.active && it.fungibleExposedLimit != null }) return false
        val states = rec.rules.filter { relevant(it, contract, product) }.map { rec.parameters[it.id]?.state }
        return RuleState.DENIED in states && states.all {
            it == RuleState.DENIED || it == RuleState.AVAILABLE || it == RuleState.EMPTY
        }
    }

    fun refused(id: Long, contract: Long, product: Long?): Boolean {
        val rec = snapshot(id) ?: return false
        val time = now()
        return (rec.state == RuleState.DENIED && time - rec.at in 0 until DENIAL_MS) || rec.rules.any {
            val param = rec.parameters[it.id]
            relevant(it, contract, product) && param?.state == RuleState.DENIED && time - param.at in 0 until DENIAL_MS
        }
    }

    private fun next(): Read? {
        if (!ready || now() < pausedUntil) return null
        val batch = slots.values.filter { !it.requested && it.record.state == RuleState.LOADING && eligible(it.record.owner.account) }
            .take(MAX_ACCOUNT_IDS)
        if (batch.isNotEmpty()) {
            batch.forEach { it.requested = true }
            return Read(batch)
        }
        for (s in slots.values) {
            if (!s.record.valid || !eligible(s.record.owner.account)) continue
            for (r in s.record.rules) {
                if (r.id in s.requestedParents || s.contracts.none { (cid, pid) -> relevant(r, cid, pid) }) continue
                s.requestedParents.add(r.id)
                val blocked = (denied[s.record.owner to r.id] ?: 0L) > now()
                s.record = s.record.copy(parameters = s.record.parameters + (r.id to
                    ParameterRead(if (blocked) RuleState.DENIED else RuleState.LOADING, now())))
                if (!blocked) return Read(listOf(s), r.id)
                changed() // a memoized refusal finishes without a commit or failure callback
            }
        }
        return null
    }

    private fun current(s: Slot): Boolean {
        val id = s.record.owner.account
        return ready && slots[id] === s && eligible(id) && owner(id) == s.record.owner
    }

    private fun start(afterLogin: Boolean = false) {
        if (worker?.isActive == true || !ready) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext().job
            try {
                // Give the first REST start to immediate user/risk work. One-shot only.
                if (afterLogin) delay(100)
                while (isActive) {
                    val read = lock.withLock {
                        next().also { if (it == null && worker === self) worker = null }
                    } ?: break
                    try {
                        val reply = get(read.path) { read.slots.all(::current) && now() >= pausedUntil &&
                            (read.parent == null || read.slots.single().record.valid) }
                        lock.withLock { if (read.slots.any { !current(it) }) count(Measure.CONFIG_STALE) }
                        riskFailure(200, reply as? JsonObject, read.path)?.let { throw it }
                        if (reply is JsonArray) for (row in reply) {
                            val obj = row as? JsonObject ?: continue
                            if (obj.hasTicket())
                                riskFailure(200, obj, read.path)?.let { throw it }
                        }
                        if (read.parent == null) {
                            val parsed = parsePositionRules(reply, read.ids.toSet())
                            lock.withLock { commit(read, parsed, reply.jsonArray.isEmpty()); changed() }
                        } else {
                            val values = parseRiskParameters(reply, read.parent)
                            lock.withLock { commitParameters(read, values); changed() }
                        }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        val failure = when (e) {
                            is RiskReadFailure -> e
                            is TradovateRemoteException -> if (e.status == NOT_SENT) null else riskFailure(e.status, null, read.path)
                            is TimeoutCancellationException -> RiskReadFailure(RuleState.TIMEOUT)
                            is IllegalArgumentException, is IllegalStateException -> RiskReadFailure(RuleState.INVALID)
                            else -> RiskReadFailure(if (e.isRequestTimeout()) RuleState.TIMEOUT else RuleState.FAILED)
                        }
                        lock.withLock {
                            if (failure == null) {
                                // A queued multi-account read lost a member before dispatch.
                                read.slots.filter(::current).forEach { it.requested = false }
                            } else { fail(read, failure); changed() }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) { lock.withLock { if (worker === self) worker = null } }
            }
        }
        worker = job
        job.start()
    }

    private fun commit(read: Read, rows: Map<Long, List<PositionRule>>, empty: Boolean) {
        for (s in read.slots.filter(::current)) {
            val id = s.record.owner.account
            val rules = rows[id].orEmpty()
            val conflicts = slots.values.filter { it !== s && it.record.rules.any { old -> rules.any { it.id == old.id } } }
            conflicts.forEach { it.record = it.record.copy(state = RuleState.INVALID, parameters = emptyMap()) }
            val status = when {
                conflicts.isNotEmpty() -> RuleState.INVALID
                empty -> RuleState.EMPTY
                rules.isEmpty() -> RuleState.MISSING
                rules.none { it.active } -> RuleState.INACTIVE
                rules.any { it.active && it.unsupported } -> RuleState.UNSUPPORTED
                rules.any { it.active && it.longLimit == null && it.shortLimit == null && it.exposedLimit == null && it.fungibleExposedLimit == null } -> RuleState.MISSING
                rules.filter { it.active }.groupBy { it.totalBy to it.scope }.values.any { it.size > 1 } -> RuleState.INVALID
                else -> RuleState.AVAILABLE
            }
            s.record = s.record.copy(state = status, at = now(), rules = rules)
            if (s.record.valid) previous.remove(id)
        }
    }

    private fun commitParameters(read: Read, values: List<RiskParameter>) {
        val s = read.slots.single()
        if (!current(s) || !s.record.valid) return
        val parent = checkNotNull(read.parent)
        val ids = values.map { it.id }.toSet()
        var conflict = false
        for (other in slots.values) for ((key, p) in other.record.parameters) {
            if (key != parent && p.values.any { it.id in ids }) {
                conflict = true
                other.record = other.record.copy(parameters = other.record.parameters + (key to ParameterRead(RuleState.INVALID, now())))
            }
        }
        val state = when {
            conflict || values.groupBy { it.scope }.values.any { it.size > 1 } -> RuleState.INVALID
            values.isEmpty() -> RuleState.EMPTY
            values.any { it.unsupported } -> RuleState.UNSUPPORTED
            else -> RuleState.AVAILABLE
        }
        val p = ParameterRead(state, now(), if (state == RuleState.INVALID) emptyList() else values)
        s.record = s.record.copy(parameters = s.record.parameters + (parent to p))
    }

    private fun fail(read: Read, f: RiskReadFailure) {
        val nowMs = now()
        if (f.state == RuleState.UNAUTHORIZED) count(Measure.CONFIG_401)
        if (f.state == RuleState.FORBIDDEN) count(Measure.CONFIG_403_UNKNOWN)
        if (f.state in setOf(RuleState.THROTTLED, RuleState.PENALTY, RuleState.CAPTCHA, RuleState.LOCKED,
                RuleState.UNAUTHORIZED, RuleState.SERVER, RuleState.TIMEOUT, RuleState.FAILED, RuleState.FORBIDDEN)) {
            val wait = maxOf(60_000L, f.waitMs).coerceAtMost(Long.MAX_VALUE - nowMs)
            pausedUntil = maxOf(pausedUntil, nowMs + wait)
            for (other in slots.values) if (other !in read.slots && other.record.state == RuleState.LOADING) {
                other.record = other.record.copy(state = RuleState.COOLDOWN, at = nowMs)
            }
        }
        for (s in read.slots.filter(::current)) {
            if (f.state == RuleState.DENIED) {
                count(Measure.CONFIG_DENIED)
                denied[s.record.owner to read.parent] = nowMs + DENIAL_MS
            }
            s.record = if (read.parent == null) s.record.copy(state = f.state, at = nowMs)
            else s.record.copy(parameters = s.record.parameters + (read.parent to ParameterRead(f.state, nowMs)))
        }
    }
}
