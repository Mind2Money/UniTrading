package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlin.io.encoding.Base64
import kotlin.random.Random
import unitrading.composeapp.generated.resources.Res

// Read both retired choices as ORIGINAL without discarding the rest of the device preferences.
@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class FillMode { @JsonNames("TONE", "CLASSIC") ORIGINAL, PRODUCT, CUSTOM }

@Serializable enum class SpeechLanguage { INTERFACE, CHINESE, ENGLISH }
@Serializable data class FillAudio(
    val mode: FillMode = FillMode.ORIGINAL,
    val language: SpeechLanguage = SpeechLanguage.INTERFACE,
    val useCode: Boolean = false,
    val volume: Int = 100,
) {
    fun english(ui: UiLanguage) = language == SpeechLanguage.ENGLISH ||
        (language == SpeechLanguage.INTERFACE && ui == UiLanguage.ENGLISH)
}

internal enum class FillSlot { LONG, SHORT, PROFIT, LOSS }
internal fun TradeFill.slot(): FillSlot? = when (role) {
    OrderRole.STOP_LOSS -> FillSlot.LOSS
    OrderRole.TAKE_PROFIT -> FillSlot.PROFIT
    OrderRole.ENTRY -> when {
        !opensPosition -> null
        side == Side.BUY -> FillSlot.LONG
        side == Side.SELL -> FillSlot.SHORT
        else -> null
    }
    else -> null
}

internal const val MAX_FILL_BYTES = 2 * 1024 * 1024
internal class ImportedClip(val name: String, val bytes: ByteArray) {
    init {
        require(bytes.size in 12..MAX_FILL_BYTES)
        val wav = bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WAVE"
        val mp3 = bytes.decodeToString(0, 3) == "ID3" ||
            (bytes[0].toInt() == -1 && bytes[1].toInt() and 224 == 224)
        require(wav && name.endsWith(".wav", true) || mp3 && name.endsWith(".mp3", true))
    }
}

/** Keep user files separate from the small preferences snapshot. Never reference an arbitrary file on playback. */
internal class FillAudioFiles(private val store: SnapshotStore) {
    private fun key(slot: FillSlot) = "local-fill-audio-v1-" + slot.name.lowercase()
    suspend fun save(slot: FillSlot, clip: ImportedClip?) = withContext(Dispatchers.Default) {
        if (clip == null) store.delete(key(slot))
        else {
            val name = clip.name.filterNot { it.isISOControl() }.takeLast(120)
            store.write(key(slot), name + "\n" + Base64.encode(clip.bytes))
        }
    }
    suspend fun load(slot: FillSlot): ImportedClip? = withContext(Dispatchers.Default) {
        val content = store.read(key(slot)) ?: return@withContext null
        require(content.length <= 3 * 1024 * 1024)
        ImportedClip(content.substringBefore('\n'), Base64.decode(content.substringAfter('\n')))
    }
}

private val names = mapOf(
    "MCL" to ("微型轻质原油期货" to "Micro WTI Crude Oil Futures"),
    "CL" to ("轻质原油期货" to "WTI Crude Oil Futures"),
    "MNQ" to ("微型纳斯达克一百指数期货" to "Micro E-mini Nasdaq 100 Futures"),
    "NQ" to ("小型纳斯达克一百指数期货" to "E-mini Nasdaq 100 Futures"),
    "MES" to ("微型标普五百指数期货" to "Micro E-mini S and P 500 Futures"),
    "ES" to ("小型标普五百指数期货" to "E-mini S and P 500 Futures"),
    "MGC" to ("微型黄金期货" to "Micro Gold Futures"),
    "GC" to ("黄金期货" to "Gold Futures"),
    "MYM" to ("微型道琼斯指数期货" to "Micro E-mini Dow Futures"),
    "YM" to ("小型道琼斯指数期货" to "E-mini Dow Futures"),
    "RTY" to ("小型罗素两千指数期货" to "E-mini Russell 2000 Futures"),
    "M2K" to ("微型罗素两千指数期货" to "Micro E-mini Russell 2000 Futures"),
    "SI" to ("白银期货" to "Silver Futures"),
    "SIL" to ("微型白银期货" to "Micro Silver Futures"),
    "NG" to ("天然气期货" to "Natural Gas Futures"),
)

internal fun fillPhrase(fill: TradeFill, audio: FillAudio, english: Boolean): String {
    val code = fill.symbol?.let(::futuresProductCode)?.takeIf { it.length in 1..18 && it.all { c -> c.isLetterOrDigit() } }
    val name = code?.let { names[it] }?.takeUnless { audio.useCode }
    val prefix = if (code == null) "" else
        (if (name == null) code.toList().joinToString(" ") else if (english) name.second else name.first) +
            if (english) ". " else if (name == null) "，" else ""
    val side = when (fill.side) {
        Side.BUY -> if (english) "Buy " else "买入"
        Side.SELL -> if (english) "Sell " else "卖出"
        null -> ""
    }
    val kind = when (fill.kind) {
        OrderKind.LIMIT -> if (english) "limit " else "限价"
        OrderKind.MARKET -> if (english) "market " else "市价"
        OrderKind.STOP -> if (english) "stop " else "突破"
        null -> ""
    }
    val subject = when (fill.role) {
        OrderRole.TAKE_PROFIT -> if (english) "Take profit order" else "止盈单"
        OrderRole.STOP_LOSS -> if (english) "Stop loss order" else "止损单"
        else -> if (english) (side + kind + "order").replaceFirstChar { it.uppercase() }
            else if (side.isEmpty() && kind.isEmpty()) "订单" else side + kind + "单"
    }
    val phrase = when {
        fill.partial == true -> if (english) "$subject partially filled." else "${subject}部分成交。"
        fill.slot() == FillSlot.LONG -> if (english) "Long position opened." else "多单已成交。"
        fill.slot() == FillSlot.SHORT -> if (english) "Short position opened." else "空单已成交。"
        fill.partial == null -> if (english) "$subject. Fill received." else "${subject}有成交。"
        else -> if (english) "$subject filled." else "${subject}已成交。"
    }
    return prefix + phrase
}

internal enum class PlaybackResult { PLAYED, FALLBACK, MUTED }

/** Uses the same dispatch for the settings preview and the serial, confirmed execution queue. */
internal suspend fun playFillAudio(player: TradeSoundPlayer, prefs: TradingPreferences, files: FillAudioFiles,
    fill: TradeFill, random: Random = Random.Default,
    loadClip: suspend (FillSlot) -> ImportedClip? = files::load,
): PlaybackResult {
    val audio = prefs.fillAudio
    val volume = audio.volume.coerceIn(0, 100)
    if (volume == 0) return PlaybackResult.MUTED
    suspend fun original() {
        val path = TradeSounds.select(fill.role, random)
        if (volume == 100) player.play(path) else player.playClip(Res.readBytes(path), volume)
    }
    if (audio.mode == FillMode.ORIGINAL) {
        original()
        return PlaybackResult.PLAYED
    }
    val english = audio.english(prefs.language)
    try {
        val completed = withTimeoutOrNull(8_500) {
            if (audio.mode == FillMode.PRODUCT) {
                player.speak(fillPhrase(fill, audio, english), english, volume)
            } else {
                val clip = fill.slot()?.let { loadClip(it) } ?: return@withTimeoutOrNull false
                player.playClip(clip.bytes, volume)
            }
            true
        }
        if (completed == true) return PlaybackResult.PLAYED
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { /* Unavailable voice or unreadable clip. */ }
    original()
    return PlaybackResult.FALLBACK
}
