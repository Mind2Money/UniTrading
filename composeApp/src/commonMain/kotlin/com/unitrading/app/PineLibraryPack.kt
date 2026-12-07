package com.unitrading.app

import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.PineException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import unitrading.composeapp.generated.resources.Res

/** Reviewed sources shipped with the app and installed only when a script imports their exact version. */
internal class PineLibraryPack(private val read: suspend (String) -> ByteArray = { Res.readBytes(it) }) {
    @Serializable
    private data class Entry(
        val path: String,
        val upstream: String,
        val license: String,
        val upstreamPineVersion: Int,
        val adaptation: Int,
        val sha256: String,
    )

    private var index: Map<String, Entry>? = null

    suspend fun source(path: String): String? {
        val entries = index ?: readPack(path) {
            val records = Json.decodeFromString<List<Entry>>(read("$root/index.json").decodeToString(throwOnInvalidSequence = true))
            records.associateBy { it.path }.also { check(it.size == records.size) }
        }.also { index = it }
        val entry = entries[path] ?: return null
        val source = readPack(path) { read("$root/${entry.path}.pine").decodeToString(throwOnInvalidSequence = true).replace("\r\n", "\n") }
        if (source.length > MAX_PINE_SOURCE_LENGTH || Sha256.digest(source.encodeToByteArray()).toHexString() != entry.sha256)
            throw PineException("随应用提供的库源码校验失败，请重新安装应用或导入可用源码", 1, path)
        return source
    }

    private suspend fun <T> readPack(path: String, read: suspend () -> T): T = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        throw PineException("无法读取随应用提供的 Pine 库包，请导入该版本源码", 1, path)
    }

    private companion object {
        const val root = "files/pine-libraries"
    }
}
