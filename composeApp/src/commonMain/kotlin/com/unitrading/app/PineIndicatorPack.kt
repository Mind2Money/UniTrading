package com.unitrading.app

import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.PineException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import unitrading.composeapp.generated.resources.Res

/** The packaged sources are opened on demand and use the same compiler as pasted indicators. */
internal class PineIndicatorPack {
    @Serializable
    data class Entry(
        val id: String,
        val title: String,
        val shortTitle: String = title,
        val tradingViewId: String? = null,
        val version: String? = null,
        val license: String,
        val sha256: String,
        val upstreamPineVersion: Int? = null,
        val tradingViewBoosts: Int? = null,
        val category: String? = null,
    ) {
        val isBuiltIn: Boolean get() = tradingViewId?.startsWith("STD;") == true

        fun matches(query: String): Boolean =
            title.contains(query, ignoreCase = true) || shortTitle.contains(query, ignoreCase = true)
    }

    suspend fun entries(): List<Entry> = read {
        Json.decodeFromString<List<Entry>>(Res.readBytes("$root/index.json").decodeToString(throwOnInvalidSequence = true))
    }

    suspend fun source(entry: Entry): String = read {
        val source = Res.readBytes("$root/${entry.id}.pine").decodeToString(throwOnInvalidSequence = true).replace("\r\n", "\n")
        if (source.length > MAX_PINE_SOURCE_LENGTH || Sha256.digest(source.encodeToByteArray()).toHexString() != entry.sha256)
            throw PineException("随附 Pine 指标源码校验失败，请重新安装应用。", 1)
        source
    }

    private suspend fun <T> read(block: suspend () -> T): T = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: PineException) {
        throw error
    } catch (_: Exception) {
        throw PineException("无法读取随附 Pine 指标，请重新安装应用。", 1)
    }

    private companion object {
        const val root = "files/pine-indicators"
    }
}
