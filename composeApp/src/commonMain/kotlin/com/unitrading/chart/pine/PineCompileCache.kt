package com.unitrading.chart.pine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Parsed programs are immutable. Each chart still owns its runtime, inputs, and market data. */
internal class PineCompileCache(private val maxEntries: Int = 32, private val maxCharacters: Int = 4 * MAX_PINE_SOURCE_LENGTH) {
    private val mutex = Mutex()
    private val programs = linkedMapOf<String, PineScript>()
    private val compiling = mutableMapOf<String, CompletableDeferred<PineScript>>()
    private var characters = 0

    suspend fun compile(source: String): PineScript {
        var owner = false
        val pending = mutex.withLock {
            programs.remove(source)?.let { hit ->
                programs[source] = hit
                return hit
            }
            compiling.getOrPut(source) {
                owner = true
                CompletableDeferred()
            }
        }
        if (!owner) return pending.await()

        // Compile outside the lock. Publish even if the first chart closed while other charts waited.
        val result = runCatching { compilePine(source) }
        withContext(NonCancellable) {
            mutex.withLock {
                result.getOrNull()?.let { program ->
                    if (source.length <= maxCharacters && maxEntries > 0) {
                        programs[source] = program
                        characters += source.length
                        while (programs.size > maxEntries || characters > maxCharacters) {
                            val oldest = programs.keys.first()
                            programs.remove(oldest)
                            characters -= oldest.length
                        }
                    }
                }
                compiling.remove(source)
                pending.completeWith(result)
            }
        }
        return result.getOrThrow()
    }
}

internal val pineCompileCache = PineCompileCache()
