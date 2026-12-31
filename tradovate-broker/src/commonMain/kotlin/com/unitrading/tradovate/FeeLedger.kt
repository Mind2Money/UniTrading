package com.unitrading.tradovate

import kotlinx.serialization.json.*

private val wsFeeKeys = feeFields.flatMap { listOf(it.first, it.second) }.toSet() +
    setOf("id", "timestamp", "fillId", "orderId", "accountId")

/** All mutations under the broker lock. Never consume a merged EntityBook fee as a complete event. */
internal class FeeLedger(private val amounts: MutableMap<Long, Long?>, private val book: EntityBook) {
    private class Entry(var target: FeeTarget) {
        var record: Long? = null
        var row: JsonObject? = null
        var watermark: Long? = null
        var deleted = false
        var comparable = false
        var untouched = true
        val pairs = mutableSetOf<String>()
        var pairedQty = 0L
        var validPair = true
    }

    private val entries = mutableMapOf<Long, Entry>()
    private val legacy = mutableMapOf<Long, Long>()
    var conflict = false
        private set
    val missing get() = entries.size - amounts.size
    fun pending() = entries.keys.filterNot(amounts::containsKey)
    fun pendingTarget(id: Long) = entries[id]?.target?.takeUnless { id in amounts }

    // Referential identity is the revision token. Even delete/recreate with the same keys gets a fresh token.
    fun current(target: FeeTarget) = entries[target.id]?.target === target && target.id !in amounts

    private fun unlink(entry: Entry) {
        entry.record?.let { legacy.remove(it) }
        entry.record = null
    }

    private fun invalidate(entry: Entry, renewToken: Boolean = true) {
        entry.untouched = false
        if (amounts.remove(entry.target.id) != null) feeCount(FeeMetric.Invalidated)
        if (renewToken) entry.target = entry.target.copy()
        entry.row = null
    }

    fun clear() {
        feeCount(FeeMetric.Invalidated, amounts.values.count { it != null })
        amounts.clear()
        entries.clear()
        legacy.clear()
        conflict = false
    }

    fun reconcile(eligible: List<FeeTarget>) {
        val byId = eligible.associateBy { it.id }
        val it = entries.iterator()
        while (it.hasNext()) {
            val (id, entry) = it.next()
            if (byId[id] != entry.target) {
                unlink(entry)
                invalidate(entry)
                it.remove()
            }
        }
        for (target in eligible) {
            val entry = entries.getOrPut(target.id) { Entry(target) }
            entry.pairs.clear()
            entry.pairedQty = 0
            entry.validPair = true
        }
        // Keep the original REST filter (even a missing peer can be hydrated). WS reuse is stricter.
        for (pair in book.list("fillPair")) {
            if (pair.bool("active") != true) continue
            val buy = entries[pair.long("buyFillId")]
            val sell = entries[pair.long("sellFillId")]
            val qty = pair.long("qty") ?: 0
            val contract = buy?.let { book.item("fill", it.target.id)?.long("contractId") }
            val valid = buy != null && sell != null && buy.target.account == sell.target.account &&
                contract != null && qty > 0 && pair.long("positionId") != null
            for (entry in listOfNotNull(buy, sell)) {
                entry.pairs.add("pair-${pair.long("id")}")
                val fill = book.item("fill", entry.target.id)
                val price = fill?.priceValue("price")
                val side = if (entry === buy) "Buy" else "Sell"
                val limit = fill?.long("qty") ?: 0
                if (!valid || fill == null || fill.long("contractId") != contract || fill.str("action") != side ||
                    price == null || price <= 0 || price != pair.priceValue(if (entry === buy) "buyPrice" else "sellPrice") ||
                    limit < qty || entry.pairedQty > limit - qty) entry.validPair = false
                else entry.pairedQty += qty
            }
        }
    }

    fun changedFill(id: Long) {
        entries[id]?.let { invalidate(it) }
    }

    private fun remember(entry: Entry, record: Long?) {
        unlink(entry)
        if (record == null || record <= 0 || conflict) return
        val previous = legacy[record]
        if (previous != null && previous != entry.target.id) {
            // A duplicate record key invalidates the reverse index, never the REST masterid binding.
            legacy.clear()
            entries.values.forEach { it.record = null }
            conflict = true
            feeCount(FeeMetric.InvalidMapping)
            return
        }
        legacy[record] = entry.target.id
        entry.record = record
    }

    fun commit(target: FeeTarget, endpoint: FeeEndpoint, row: JsonObject?) {
        val entry = entries.getValue(target.id)
        entry.untouched = false
        val stamp = row?.str("timestamp")?.let(::timestamp)
        val older = stamp != null && stamp < (entry.watermark ?: 0L)
        // An explicit null or an orphaned currency in an items response cannot
        // confirm a total. Preserve the existing sparse REST zero representation.
        val incomplete = endpoint == FeeEndpoint.ITEMS && row != null && feeFields.any { (name, unit) ->
            row[name] == JsonNull || (unit in row && name !in row)
        }
        val amount = if (older || incomplete) null else row?.let { usdFillFees(listOf(it), book) }
        if (older) feeCount(FeeMetric.StaleResponses)
        if (amount == null) ApiDiagnostics.meter?.feeIssue(if (row == null) FeeIssue.MISSING else FeeIssue.INVALID_AMOUNT)
        if (endpoint == FeeEndpoint.DEPS && !older) remember(entry, row?.long("id"))
        if (!older && stamp != null) entry.watermark = stamp
        entry.row = row?.takeIf { amount != null }
        entry.deleted = false
        entry.comparable = !older && stamp != null
        // Missing on a successful read is unknown, not a reason to poll.
        amounts[target.id] = amount
    }

    private fun fullAmount(row: JsonObject, entry: Entry): Long? {
        if (!entry.validPair || entry.pairs.isEmpty()) return null
        val target = entry.target
        if (row.keys.any { it !in wsFeeKeys } ||
            ("timestamp" in row && row.str("timestamp")?.let(::timestamp) == null) ||
            ("orderId" in row && row.long("orderId") != target.order) ||
            ("fillId" in row && row.long("fillId") != target.id) ||
            ("accountId" in row && row.long("accountId") != target.account)) return null
        for ((name, currency) in feeFields) {
            if (row[name] !is JsonPrimitive || row[name] == JsonNull) return null
            val unit = row.long(currency) ?: return null
            if (book.item("currency", unit)?.str("name") != "USD") return null
        }
        return usdFillFees(listOf(row), book)
    }

    // Legacy feeds may number fee records independently. Only an explicit association
    // with the exact authorized fill/order/account can seed a mapping without deps.
    private fun explicitOwner(raw: JsonObject): Entry? {
        if (conflict || (raw.long("id") ?: 0) <= 0) return null
        val entry = entries[raw.long("fillId")] ?: return null
        if (raw.long("orderId") != entry.target.order || raw.long("accountId") != entry.target.account) return null
        val fillAt = book.item("fill", entry.target.id)?.str("timestamp")?.let(::timestamp) ?: return null
        val at = raw.str("timestamp")?.let(::timestamp) ?: return null
        return entry.takeIf { at >= fillAt }
    }

    /** A full replacement snapshot is authoritative. In deps mode the old index was just retired. */
    fun snapshot(rows: List<JsonObject>, endpoint: FeeEndpoint) {
        val counts = if (endpoint == FeeEndpoint.DEPS) rows.groupingBy { it.long("fillId") }.eachCount() else emptyMap()
        for ((id, records) in rows.groupBy { it.long("id") }) {
            val row = records.singleOrNull()
            if (row == null) {
                feeCount(FeeMetric.InvalidMapping)
                continue
            }
            val entry = when (endpoint) {
                FeeEndpoint.ITEMS -> entries[id]
                FeeEndpoint.DEPS -> explicitOwner(row)?.takeIf { counts[it.target.id] == 1 }
            } ?: continue
            entry.untouched = false
            entry.watermark = row.str("timestamp")?.let(::timestamp)
            entry.comparable = entry.watermark != null
            val amount = fullAmount(row, entry)
            if (amount == null) feeCount(FeeMetric.WsPartial)
            else {
                if (endpoint == FeeEndpoint.DEPS) remember(entry, id)
                entry.row = row
                amounts[entry.target.id] = amount
                feeCount(FeeMetric.WsApplied)
            }
        }
    }

    enum class Change { NONE, APPLIED, REFRESH, UNKNOWN }

    fun event(endpoint: FeeEndpoint, data: JsonObject, flight: FeeBatch?, firstRecord: Boolean, hide: (Long, Set<String>) -> Unit): Change {
        val raw = data["entity"] as? JsonObject ?: return Change.UNKNOWN
        val key = raw.long("id")?.takeIf { it > 0 } ?: return Change.UNKNOWN
        val deleted = data.str("eventType").equals("Deleted", true)
        val binding = endpoint == FeeEndpoint.DEPS && key !in legacy
        // A fee push may precede its pair or omit the revision timestamp. Exact
        // live ownership can narrow invalidation, but cannot authenticate an amount.
        if (binding && !conflict && !deleted) {
            val fill = raw.long("fillId")
            val order = raw.long("orderId")
            val owner = raw.long("accountId")
            if (fill != null && order != null && owner != null &&
                book.item("fill", fill)?.long("orderId") == order &&
                book.item("order", order)?.long("accountId") == owner) {
                val entry = entries[fill] ?: return Change.NONE // reconcile on pairing
                if (entry.target.order == order && entry.target.account == owner &&
                    (entry.record != null || explicitOwner(raw) == null)) {
                    if (amounts[fill] != null) hide(owner, entry.pairs)
                    invalidate(entry, fill in amounts || flight?.targets?.any { it === entry.target } == true)
                    return Change.REFRESH
                }
            }
        }
        val id = when {
            endpoint == FeeEndpoint.ITEMS -> key
            binding -> explicitOwner(raw)?.takeIf { it.record == null && !deleted }?.target?.id ?: return Change.UNKNOWN
            else -> legacy.getValue(key)
        }
        val entry = entries[id] ?: return Change.NONE
        // A contradictory owner cannot supply a watermark or delete someone else's fee.
        if (("fillId" in raw && raw.long("fillId") != id) ||
            ("orderId" in raw && raw.long("orderId") != entry.target.order) ||
            ("accountId" in raw && raw.long("accountId") != entry.target.account)) return Change.UNKNOWN
        val stamp = raw.str("timestamp")?.let(::timestamp)
        val previous = entry.watermark
        if (stamp != null && previous != null && stamp < previous) {
            feeCount(FeeMetric.StaleResponses)
            return Change.NONE
        }
        if (deleted) {
            if (amounts[id] != null) hide(entry.target.account, entry.pairs)
            invalidate(entry)
            unlink(entry)
            entry.deleted = true
            if (stamp != null) entry.watermark = stamp
            amounts[id] = null
            return Change.APPLIED
        }
        val amount = fullAmount(raw, entry)
        val first = firstRecord && entry.untouched && explicitOwner(raw) === entry
        if (binding && amount != null && first) remember(entry, key)
        val old = entry.row
        if (amount != null && old != null && amounts[id] == amount &&
            feeFields.all { (name, unit) -> raw[name] == old[name] && raw[unit] == old[unit] }) {
            if (stamp != null) {
                entry.watermark = stamp
                entry.comparable = true
            }
            feeCount(FeeMetric.WsDuplicate)
            feeCount(FeeMetric.CacheHit)
            return Change.NONE
        }
        // Do not infer ordering from delivery order. A changed unversioned event needs a REST read.
        val newer = entry.comparable && stamp != null && previous != null && stamp > previous
        entry.comparable = stamp != null
        if (stamp != null) entry.watermark = stamp
        if (amounts[id] != null) hide(entry.target.account, entry.pairs)
        // An unsent GET has no amount in its payload. Updating the same pending key must
        // not starve it at the queue gate. Revoke a dispatched token exactly once.
        invalidate(entry, id in amounts || flight?.targets?.any { it === entry.target } == true)
        if (amount != null && (first || newer && !binding) && !entry.deleted) {
            entry.row = raw
            amounts[id] = amount
            feeCount(FeeMetric.WsApplied)
            return Change.APPLIED
        }
        feeCount(FeeMetric.WsPartial)
        return Change.REFRESH
    }
}
