package com.unitrading.chart.pine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Worker identity includes only installed imports. Track bundled paths too, to catch later conflicts. */
internal data class PineChartLibraries(val selected: Map<String, String>, private val paths: Set<String>?) {
    fun matches(installed: Map<String, String>): Boolean =
        paths?.all { installed[it] == selected[it] } ?: (installed == selected)
}

/** Parsed programs are immutable. Each chart still owns its runtime, inputs, and market data. */
internal class PineCompileCache(private val maxEntries: Int = 32, private val maxCharacters: Int = 524_288) {
    private data class Source(val text: String, val libraries: Map<String, String>)
    private data class Compiled(val code: PineScript, val cost: Int)

    private val mutex = Mutex()
    private val programs = linkedMapOf<Source, Compiled>()
    private val compiling = mutableMapOf<Source, CompletableDeferred<PineScript>>()
    private var characters = 0

    // Called under mutex. Compare exact bodies, never just version numbers or hashes.
    private fun matchingSource(source: String, libraries: Map<String, String>): Source? =
        programs.keys.firstOrNull { key ->
            key.text == source && key.libraries.all { (path, body) ->
                (libraries[path] ?: pineBundledLibraries[path]) == body
            }
        }

    suspend fun chartLibraries(source: String, installed: Map<String, String>): PineChartLibraries {
        val dependencies = mutex.withLock { matchingSource(source, installed)?.libraries } ?: try {
            pineCompileDependencies(source, installed)
        } catch (_: PineException) {
            // Let the regular compiler report errors and retry if the user installs a missing library.
            return PineChartLibraries(installed, null)
        }
        val selected = dependencies.keys.mapNotNull { path -> installed[path]?.let { path to it } }.toMap()
        return PineChartLibraries(selected, dependencies.keys.toSet())
    }

    suspend fun compile(source: String, libraries: Map<String, String> = emptyMap()): PineScript {
        licensedId(source)?.let { id ->
            return activePineLicenses.value?.resolve(id) ?: unavailablePine()
        }
        val imports = "import" in source
        if (imports) mutex.withLock {
            val match = matchingSource(source, libraries)
            if (match != null) {
                val hit = programs.remove(match)!!
                programs[match] = hit
                return hit.code
            }
        }
        val key = Source(source, if (imports) pineCompileDependencies(source, libraries) else emptyMap())
        var owner = false
        val pending = mutex.withLock {
            programs.remove(key)?.let { hit ->
                programs[key] = hit
                return hit.code
            }
            compiling.getOrPut(key) {
                owner = true
                CompletableDeferred()
            }
        }
        if (!owner) return pending.await()

        // Compile outside the lock. Publish even if the first chart closed while other charts waited.
        val result = runCatching { compilePine(source, key.libraries) }
        withContext(NonCancellable) {
            mutex.withLock {
                result.getOrNull()?.let { program ->
                    val cost = source.length + key.libraries.values.sumOf { it.length }
                    if (cost <= maxCharacters && maxEntries > 0) {
                        programs[key] = Compiled(program, cost)
                        characters += cost
                        while (programs.size > maxEntries || characters > maxCharacters) {
                            val oldest = programs.keys.first()
                            characters -= programs.remove(oldest)!!.cost
                        }
                    }
                }
                compiling.remove(key)
                pending.completeWith(result)
            }
        }
        return result.getOrThrow()
    }
}

internal val pineCompileCache = PineCompileCache()
