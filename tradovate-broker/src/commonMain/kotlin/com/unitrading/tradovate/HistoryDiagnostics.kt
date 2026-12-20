package com.unitrading.tradovate

import kotlinx.coroutines.CancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Fixed vocabulary only. No exception text, connection identifiers, payloads or ticket values. */
enum class HistoryStep {
    DRAG, START, BUSY, DUPLICATE, WAIT_FOR_DRAG, DISPOSED, CACHE_HIT, CACHE_WRITE_FAILED,
    FINISHED, MERGED, EMPTY_WINDOWS, INCOMPLETE, CANCELLED, FAILED
}

private val symbolFormat = Regex("[@A-Za-z][@A-Za-z0-9._-]{0,23}")
private fun instrument(symbol: String) = if (symbol.matches(symbolFormat)) symbol else "?"

fun traceOlderHistory(symbol: String, seconds: Int, regular: Boolean, step: HistoryStep, total: Int,
    oldest: Long?, attempted: Long?, active: Boolean, start: Long? = null, end: Long? = null) {
    ApiDiagnostics.meter?.history("symbol=${instrument(symbol)} seconds=$seconds session=${if (regular) "RTH" else "ETH"} " +
        "step=$step total=$total oldest=$oldest attempted=$attempted active=$active from=$start until=$end")
}

internal enum class PageIssue { ACK_TIMEOUT, EOH_TIMEOUT, INVALID_PACKET, REPEATED_PAGE, NO_PROGRESS, CANCEL_FAILED }
internal class HistoryPageFailure(val issue: PageIssue) : IllegalStateException("历史行情读取未完成 ($issue)")

/** One trace per physical shared read. Only the WS send lock increments counts, including ticket resubmission. */
internal class HistoryTrace(symbol: String, seconds: Int, start: Long, end: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HistoryTrace>
    private val prefix = "symbol=${instrument(symbol)} seconds=$seconds from=$start until=$end"
    private var gets = 0
    private var cancels = 0

    fun sent(route: String) {
        when (route) {
            "md/getChart" -> gets++
            "md/cancelChart" -> cancels++
        }
    }

    fun page(closest: Long, load: ChartLoad, retired: Boolean) {
        ApiDiagnostics.meter?.history("$prefix closest=$closest valid=${load.pageBarCount} eoh=${load.pageEnded} " +
            "next=${load.nextPageBefore} complete=${load.complete} retired=$retired")
    }

    fun finish(error: Throwable?) {
        val outcome = when (error) {
            null -> "OK"
            is HistoryPageFailure -> error.issue.name
            is TradovateRemoteException -> when {
                error.unsentRoute != null -> "HELD"
                error.status == 429 || error.status == 423 || error.limitedRoute != null || error.penaltyMs != null -> "LIMITED"
                else -> "REMOTE_ERROR"
            }
            is CancellationException -> "CANCELLED"
            else -> "FAILED"
        }
        ApiDiagnostics.meter?.history("$prefix getChart=$gets cancelChart=$cancels result=$outcome")
    }
}
