package com.unitrading.chart.pine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Parsed programs are immutable. Each chart still owns its runtime, inputs, and market data. */
internal class PineCompileCache(private val maxEntries: Int = 16, private val maxCharacters: Int = 4 * MAX_PINE_SOURCE_LENGTH) {
    private val mutex = Mutex()
    private val programs = linkedMapOf<String, PineScript>()
    private var characters = 0

    suspend fun compile(source: String): PineScript = mutex.withLock {
        programs.remove(source)?.let { hit ->
            programs[source] = hit
            return@withLock hit
        }
        val program = compilePine(source)
        if (source.length <= maxCharacters && maxEntries > 0) {
            programs[source] = program
            characters += source.length
            while (programs.size > maxEntries || characters > maxCharacters) {
                val oldest = programs.keys.first()
                programs.remove(oldest)
                characters -= oldest.length
            }
        }
        program
    }
}

internal val pineCompileCache = PineCompileCache()
