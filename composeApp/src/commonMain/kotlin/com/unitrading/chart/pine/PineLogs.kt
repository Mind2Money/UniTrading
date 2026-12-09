package com.unitrading.chart.pine

internal enum class PineLogLevel { INFO, WARNING, ERROR }
internal data class PineLogEntry(val level: PineLogLevel, val timeMs: Long, val message: String, val realtime: Boolean)

internal val pineLogLevels = PineLogLevel.entries.associateBy { "log.${it.name.lowercase()}" }
internal val pineLogFormatSignature = PineSignature(2, listOf("formatString"), namedVararg = "arg", varargLimit = MAX_PINE_FORMAT_ARGUMENTS)
internal val pineStringFormatSignature = PineSignature(1, listOf("formatString"), namedVararg = "arg", varargLimit = MAX_PINE_FORMAT_ARGUMENTS)

/** Log entries are side effects of actual executions, including unconfirmed updates. */
internal class PineLogs {
    private var entries: ArrayDeque<PineLogEntry>? = null

    fun add(level: PineLogLevel, timeMs: Long, message: String, realtime: Boolean) {
        val buffer = entries ?: ArrayDeque<PineLogEntry>().also { entries = it }
        if (buffer.size == 2_048) buffer.removeFirst()
        buffer.addLast(PineLogEntry(level, timeMs, message.take(MAX_PINE_STRING), realtime))
    }

    fun snapshot(): List<PineLogEntry> = entries?.toList().orEmpty()
}
