package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.diagnostics.ApiRequestLog
import com.unitrading.broker.diagnostics.RequestJournal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock

internal enum class ReviewEvent { WAITING, CONFLICT, CORRECTED, REBUILT, STALE, GAP, LEGACY, CORRUPT, DISK_RETRY }

/** Available only with the existing API journal. No prices, contract names,
 * credentials, URLs or exception text are written to the exported CSV. */
object RithmicCacheDiagnostics {
    private data class History(val journal: RequestJournal, val symbols: Map<String, Int>, val rows: List<String>)
    private val active = MutableStateFlow<History?>(null)

    internal fun trace(key: ReviewKey, start: Long, event: ReviewEvent, old: Candle? = null,
                       new: Candle? = null, source: CloseSource? = null, count: Int = 1) {
        val journal = ApiRequestLog.journal ?: return
        val fields = if (old == null || new == null) "" else buildString {
            if (old.open != new.open) append('O')
            if (old.high != new.high) append('H')
            if (old.low != new.low) append('L')
            if (old.close != new.close) append('C')
            if (old.volume != new.volume) append('V')
        }
        val now = Clock.System.now().toEpochMilliseconds()
        active.update { current ->
            val previous = current?.takeIf { it.journal === journal } ?: History(journal, emptyMap(), emptyList())
            val symbols = previous.symbols
            val id = symbols[key.first] ?: if (symbols.size < 512) symbols.size + 1 else 0
            val route = if (key.first.startsWith("@")) "CONTINUOUS" else "DATED"
            val row = listOf(now, id, route, key.second.seconds, start, event, source ?: "", fields, count).joinToString(",")
            History(journal, if (key.first in symbols || id == 0) symbols else symbols + (key.first to id),
                previous.rows.takeLast(511) + row)
        }
    }

    fun csvRows(): List<String> = active.value?.takeIf { it.journal === ApiRequestLog.journal }?.rows.orEmpty()
}
