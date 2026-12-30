package com.unitrading.tradovate

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Only used under the account lock. Keep execution reports out of the trading
 * book: receiving one must not invalidate a preview or trigger an account read. */
internal class CopyCancellationBook {
    private val reports = mutableMapOf<Long, JsonObject>()
    private val synced = mutableMapOf<Long, JsonObject>()

    fun clear() {
        reports.clear()
        synced.clear()
    }

    fun reset(book: EntityBook, snapshot: JsonObject) {
        clear()
        // A complete sync includes the fills for these already-terminal orders.
        // EntityBook replaces the row on every update. Never extend this proof
        // to a later order event, even if it reuses the same order ID.
        for (row in book.list("order")) {
            if (row.str("ordStatus").isCancel()) row.long("id")?.let { synced[it] = row }
        }
        snapshot.array("executionReports").forEach(::remember)
    }

    fun orderChanged(previous: JsonObject?, current: JsonObject?) {
        val id = previous?.long("id") ?: return
        if (current == null || (previous.str("ordStatus").isCancel() && !current.str("ordStatus").isCancel())) {
            reports.remove(id)
            synced.remove(id)
        }
    }

    fun event(data: JsonObject) {
        val report = data["entity"] as? JsonObject ?: return
        if (data.str("eventType").equals("Deleted", true)) {
            val id = report.long("id") ?: return
            reports.entries.removeAll { it.value.long("id") == id }
        } else remember(report)
    }

    private fun remember(report: JsonObject) {
        val order = report.long("orderId") ?: return
        val id = report.long("id") ?: return
        if (!report.str("execType").isCancel() || report.str("ordStatus")?.isCancel() == false) return
        if ((reports[order]?.long("id") ?: -1L) <= id) reports[order] = report
    }

    /** The caller has checked the canceled order's account, contract, active
     * fills and position deltas. A pending cancel or a REST ACK is insufficient. */
    fun confirms(row: JsonObject, filled: Long): Boolean {
        val order = row.long("id") ?: return false
        if (row.str("action") !in setOf("Buy", "Sell")) return false
        val report = reports[order]
        if (report != null) {
            if (report.long("accountId") != row.long("accountId") ||
                report.long("contractId") != row.long("contractId") ||
                report.str("action") != row.str("action")) return false
            if (report["cumQty"] != null && report["cumQty"] != JsonNull) return report.long("cumQty") == filled
        }
        return row.long("cumQty") == filled || synced[order] === row
    }

    private fun String?.isCancel() = this == "Canceled" || this == "Cancelled"
}
