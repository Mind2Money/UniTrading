package com.unitrading.tradovate

import com.unitrading.broker.Side
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Local snapshots only. Implementations must keep disk access off the caller's thread. */
interface FundedNextStore {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String)
}

internal fun fundedNextIdentity(me: JsonObject, user: Long): Boolean =
    me.long("userId") == user && me.str("errorText").isNullOrBlank() &&
        listOf("errorCode", "p-ticket", "p-captcha").none { it in me } &&
        me.str("organizationName")?.trim()?.lowercase() in
            setOf("fundednext", "funded next", "fundednext futures", "funded next futures")

// Separate a genuine position bound from single-order, liquidity and session constraints.
internal fun JsonObject.flatRiskObservation(): Boolean {
    if ("errorCode" in this || str("failureReason")?.let { it != "Success" } == true) return false
    val details = this["details"] as? JsonObject ?: return "details" !in this
    if (details.bool("isExitOrder") == true) return false
    return listOf("beforeNetPos", "beforeInitialMarginReq", "beforeInitialFullMarginReq",
        "beforeOpenCollateralReq").all { key ->
        key !in details || (details[key] as? JsonPrimitive)?.doubleOrNull == 0.0
    }
}

internal fun positionRefusal(reason: String?) =
    reason == "MaxTotalPosLimitReached" || reason == "MaxPosLimitReached"

// Only static identity/risk attributes. Never include balance, P&L, net position or update timestamp.
private val identityFields = listOf("userId", "name", "accountType", "riskCategoryId", "accountPlanId",
    "evaluationSize", "accountSize", "phase", "stage", "resetId", "creationTime", "closed", "restricted",
    "readonly", "futuresDisabled")

internal fun accountIdentity(row: JsonObject?, risk: JsonObject?): String =
    identityFields.map { row?.get(it) }.plusElement(risk?.get("riskCategoryId")).toString()

/**
 * All state transitions run under the existing account mutex. Only the reader and the single
 * ordered writer touch the store, outside that mutex. A later invalidation replaces the slot,
 * so a slow restore cannot resurrect it. A failed store never disables trading.
 */
internal class FundedNextLimits(private val scope: CoroutineScope, private val lock: Mutex,
    private val store: FundedNextStore, private val changed: () -> Unit) {
    class Slot(val key: String, val identity: String, var loading: Boolean = true) {
        var values: Map<String, Long> = emptyMap()
        var writeFailed = false

        // Size and limit-price edits on multiple screens must not rescan the order/fill
        // history under the account mutex. This memo contains only derived display values
        // for the current coherent revision. It never participates in learning or saving.
        private var signal = -1L
        private var revision = -1L
        private val projections = mutableMapOf<Pair<Long, Side>, Long>()
        fun projection(current: Long, bookRevision: Long, contract: Long, side: Side,
            compute: () -> Long?): Long? {
            if (signal != current || revision != bookRevision || projections.size >= 64) {
                signal = current
                revision = bookRevision
                projections.clear()
            }
            val key = contract to side
            return projections[key] ?: compute()?.also { projections[key] = it }
        }
    }
    private val slots = mutableMapOf<Long, Slot>()
    private val invalidated = mutableSetOf<Long>()
    private var started = false
    private var closed = false
    var verified: Boolean? = null
        private set
    private data class Save(val slot: Slot, val values: Map<String, Long>)
    private val writes = Channel<Save>(Channel.UNLIMITED)
    private var writer: Job? = null

    fun start(identify: suspend () -> Boolean, onVerified: () -> Unit) {
        if (started || closed) return
        started = true
        scope.launch {
            val ok = try { withTimeoutOrNull(5_000) { identify() } == true }
                catch (e: CancellationException) { currentCoroutineContext().ensureActive(); false }
                catch (_: Exception) { false }
            lock.withLock {
                if (closed) return@withLock
                verified = ok
                if (ok) onVerified()
                changed()
            }
        }
    }

    fun slot(id: Long) = slots[id]
    fun bind(owner: RuleOwner, identity: String) {
        if (verified != true || closed) return
        val id = owner.account
        val key = "${owner.environment.wire}-${owner.api}-${owner.user}-$id"
        val old = slots[id]
        if (old?.identity == identity && old.key == key) return
        val slot = Slot(key, identity)
        slots[id] = slot
        if (invalidated.remove(id) || old != null) {
            slot.loading = false
            save(slot)
            return
        }
        scope.launch {
            val values = try {
                val text = withTimeoutOrNull(4_000) { store.read(key) }
                if (text == null) emptyMap() else decode(slot, text)
            } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); emptyMap() }
            catch (_: Exception) { emptyMap() }
            lock.withLock {
                if (!closed && slots[id] === slot) {
                    slot.values = values
                    slot.loading = false
                    changed()
                }
            }
        }
    }

    fun invalidate(id: Long) {
        if (closed || verified == false) return
        val old = slots[id]
        if (old == null) { invalidated += id; return }
        val slot = Slot(old.key, old.identity, loading = false)
        slots[id] = slot
        save(slot)
        changed()
    }

    // Caller has checked the exact search context, account-wide flat state and adjacent boundary.
    fun learn(id: Long, original: Slot, root: String, maximum: Long, reason: String?) {
        val slot = slots[id] ?: return
        if (slot !== original || slot.loading || closed || maximum !in 1 until Int.MAX_VALUE.toLong()) return
        val group = FundedNextRules.group(root) ?: return
        val key = when (reason) {
            "MaxTotalPosLimitReached" -> group
            "MaxPosLimitReached" -> root
            else -> return
        }
        var values = slot.values
        if (key == group && key != root) {
            // A new broker-confirmed aggregate supersedes the previous observation for this root.
            values = values - root
        }
        values = values + (key to maximum)
        if (values == slot.values && !slot.writeFailed) return
        slot.values = values
        save(slot)
        changed()
    }

    private fun save(slot: Slot) {
        if (writer == null) writer = scope.launch {
            for ((record, values) in writes) {
                val failed = try {
                    withTimeoutOrNull(5_000) { store.write(record.key, encode(record, values)); true } != true
                } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); true }
                catch (_: Exception) { true }
                lock.withLock {
                    if (!closed && record.values === values && record.writeFailed != failed) {
                        record.writeFailed = failed
                        changed()
                    }
                }
            }
        }
        writes.trySend(Save(slot,slot.values))
    }

    suspend fun drain() { writer?.join() }

    fun close() {
        closed = true
        writes.close()
    }

    // Bind the file to the owner and the identity fields for this policy version. The raw login, tokens and account
    // names are never serialized. A mismatched or malformed file is a cold miss.
    private fun binding(slot: Slot) = ("fn1/" + slot.key + "/" + slot.identity).hashCode()
    private fun encode(slot: Slot, values: Map<String, Long>) = buildJsonObject {
        put("version", 1)
        put("binding", binding(slot))
        putJsonObject("limits") { values.forEach { (key, limit) -> put(key, limit) } }
    }.toString()

    private fun decode(slot: Slot, text: String): Map<String, Long> {
        require(text.length <= 4096)
        val row = Json.parseToJsonElement(text).jsonObject
        require(row.long("version") == 1L && row.long("binding") == binding(slot).toLong())
        val values = row.getValue("limits").jsonObject
        require(values.size <= 64)
        return values.mapValues { (key, data) ->
            require(key == "MINI" || key == "MICRO" || FundedNextRules.group(key) != null)
            require(!data.jsonPrimitive.isString)
            data.jsonPrimitive.long.also { require(it in 1 until Int.MAX_VALUE.toLong()) }
        }
    }
}
