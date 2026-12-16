package com.unitrading.app

/** Never put a broker exception, credentials or a rule's message in a diagnostic. */
internal data class MonitorChange(val feed: String, val symbol: String, val label: String, val system: Boolean)

internal data class MonitorNotice(val changes: List<MonitorChange>, val id: Long) {
    val recovered get() = changes.all { it.label == "监控已恢复" }
    fun message(render: (String) -> String): String = changes.groupBy { it.label }.entries.joinToString("\n") { (reason, rows) ->
        val symbols = rows.map { "${it.feed} · ${it.symbol}" }.distinct()
        render(reason) + "  " + symbols.take(3).joinToString(", ") +
            (if (symbols.size > 3) " +${symbols.size - 3}" else "")
    }
}

/** Checked by the application clock even when there are no ticks and no alert dialog open. */
internal class AlertWatchdog {
    private class Incident(val reason: String, val since: Long, var reported: Boolean)
    private val incidents = mutableMapOf<String, Incident>()
    fun forget(id: String) { incidents.remove(id) }
    fun clear() { incidents.clear() }

    fun check(now: Long, rules: List<AlertRule>, states: Map<String, String>, health: Map<String, AlertHealth>): MonitorNotice? {
        val changes = mutableListOf<MonitorChange>()
        val active = rules.filter { it.monitoring(now) }
        incidents.keys.retainAll(active.mapTo(mutableSetOf()) { it.id })
        for (rule in active) {
            val status = states[rule.id] ?: "等待行情"
            val reason = health[rule.id]?.state(status, now) ?: status
            val old = incidents[rule.id]
            fun record(label: String) {
                changes += MonitorChange(rule.feed, rule.symbol, label, AlertChannel.SYSTEM in rule.channels)
            }
            val grace = when (reason) {
                "监控中" -> {
                    if (incidents.remove(rule.id)?.reported == true) record("监控已恢复")
                    continue
                }
                "行情已断开" -> 10_000L
                "等待行情" -> 120_000L
                "指标暂不可用", "绘图不存在或不可用", "行情静默" -> 0L
                else -> {
                    // Indicator warm-up and waiting for a drawing's start time are normal.
                    if (old?.reported != true) forget(rule.id)
                    continue
                }
            }
            // Going from offline to waiting for the first tick is still the same outage.
            val sameOutage = old?.reported == true && (reason == "等待行情" ||
                reason == "行情已断开" && old.reason == "等待行情")
            val incident = if (old?.reason == reason) old else
                Incident(reason, now, sameOutage).also { incidents[rule.id] = it }
            if (!incident.reported && now - incident.since >= grace) {
                incident.reported = true
                record(if (reason == "等待行情") "尚未收到有效行情" else reason)
            }
        }
        return if (changes.isEmpty()) null else MonitorNotice(changes, now)
    }
}
