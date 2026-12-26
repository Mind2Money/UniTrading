package com.unitrading.tradovate

import com.unitrading.broker.diagnostics.ApiBroker

// Keep existing callers and their TDV-specific allowlist, budget groups and response handling.
typealias ApiRequestLog = com.unitrading.broker.diagnostics.ApiRequestLog
typealias ApiLogSnapshot = com.unitrading.broker.diagnostics.ApiLogSnapshot
typealias ApiLogRow = com.unitrading.broker.diagnostics.ApiLogRow
internal typealias RequestJournal = com.unitrading.broker.diagnostics.RequestJournal

internal fun RequestJournal.start(tag: Tag, budget: ApiBudget?): (Int, String) -> Unit =
    start(ApiBroker.TRADOVATE, budget?.journalGroup, tag.route.transport, safeRoute(tag.route.name),
        tag.source, tag.chart, tag.retry)
