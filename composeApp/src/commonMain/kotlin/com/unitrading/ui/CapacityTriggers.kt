package com.unitrading.ui

import com.unitrading.tradovate.CapacityCause

/** Only short-lived local comparison keys. The reporting API accepts enum values exclusively. */
internal class CapacityTriggers(private val emit: (CapacityCause) -> Unit) {
    private var previous: IntArray? = null
    private var positions: Int? = null
    private var orders: Int? = null
    private var revision: Int? = null

    fun restart(account: Int, session: Int, contract: Int, price: Int, sideKind: Int, ready: Boolean, refresh: Int) {
        val current = intArrayOf(account, session, contract, price, sideKind, ready.hashCode(), refresh)
        val old = previous
        previous = current
        if (old == null) emit(CapacityCause.INITIAL)
        else {
            emit(CapacityCause.RESTART)
            val fields = listOf(CapacityCause.ACCOUNT, CapacityCause.SESSION, CapacityCause.CONTRACT,
                CapacityCause.PRICE, CapacityCause.SIDE_KIND, CapacityCause.READY, CapacityCause.MANUAL)
            for (index in fields.indices) if (old[index] != current[index]) emit(fields[index])
        }
        // A new collector always emits its first snapshot. Do not charge it as an account push.
        positions = null
        orders = null
        revision = null
    }

    fun holdings(snapshot: List<*>) {
        // The snapshot used by snapshotFlow is [revision] + 3-field position keys + 7-field order keys.
        var p = 1
        var o = 1
        for (row in snapshot) if (row is List<*>) {
            if (row.size == 3) p = 31 * p + row.hashCode() else o = 31 * o + row.hashCode()
        }
        val r = snapshot.firstOrNull().hashCode()
        if (positions != null && positions != p) emit(CapacityCause.POSITION)
        if (orders != null && orders != o) emit(CapacityCause.ORDER)
        if (revision != null && revision != r) emit(CapacityCause.REVISION)
        positions = p
        orders = o
        revision = r
    }
}
