package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.OrderKind
import com.unitrading.broker.OrderRole
import com.unitrading.broker.Side
import com.unitrading.broker.TradeFill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

@Composable
internal expect fun rememberFillPicker(onResult: (Result<ImportedClip>) -> Unit): () -> Unit

@Composable
internal fun fillModeLabel(mode: FillMode) = when (mode) {
    FillMode.ORIGINAL -> reviewText("原版音效", "Original sounds")
    FillMode.TONE -> reviewText("经典提示音", "Classic tones")
    FillMode.CLASSIC -> reviewText("经典交易语音", "Classic order voice")
    FillMode.PRODUCT -> reviewText("品种语音", "Instrument voice")
    FillMode.CUSTOM -> reviewText("自定义音效", "Custom sounds")
}

@Composable
private fun slotName(slot: FillSlot) = when (slot) {
    FillSlot.LONG -> reviewText("开多", "Long")
    FillSlot.SHORT -> reviewText("开空", "Short")
    FillSlot.PROFIT -> reviewText("止盈", "Take profit")
    FillSlot.LOSS -> reviewText("止损", "Stop loss")
}

private fun sample(slot: FillSlot, symbol: String, kind: OrderKind) = TradeFill(
    "sample", "sample", "sample", when (slot) {
        FillSlot.LONG, FillSlot.SHORT -> OrderRole.ENTRY
        FillSlot.PROFIT -> OrderRole.TAKE_PROFIT
        FillSlot.LOSS -> OrderRole.STOP_LOSS
    }, symbol, if (slot == FillSlot.LONG || slot == FillSlot.PROFIT) Side.BUY else Side.SELL,
    kind, opensPosition = slot == FillSlot.LONG || slot == FillSlot.SHORT, partial = false
)

@Composable
private fun <T> AudioChoice(title: String, selected: T, values: List<T>, tag: String,
    label: @Composable (T) -> String, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton({ expanded = true }, Modifier.testTag(tag)) {
                Text(label(selected))
                Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp))
            }
            DropdownMenu(expanded, { expanded = false }) {
                values.forEach { item ->
                    DropdownMenuItem(text = { Text(label(item)) }, modifier = Modifier.testTag("$tag-$item"),
                        onClick = { expanded = false; change(item) })
                }
            }
        }
    }
}

@Composable
internal fun FillAudioSettings(
    controller: TradingPreferencesController, prefs: TradingPreferences, saving: Boolean, dismiss: () -> Unit,
) {
    var enabled by remember { mutableStateOf(prefs.tradeSounds) }
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    fun label(zh: String, en: String) = if (english) en else zh
    var audio by remember { mutableStateOf(prefs.fillAudio) }
    var slot by remember { mutableStateOf(FillSlot.SHORT) }
    var kind by remember { mutableStateOf(OrderKind.LIMIT) }
    var symbol by remember { mutableStateOf("MCL") }
    var message by remember { mutableStateOf("") }
    var playing by remember { mutableStateOf<Job?>(null) }
    val player = rememberTradeSoundPlayer()
    val scope = rememberCoroutineScope()
    val files = controller.audioFiles
    val stored = remember { mutableStateMapOf<FillSlot, String>() }
    val changes = remember { mutableStateMapOf<FillSlot, ImportedClip?>() }
    var importing by remember { mutableStateOf(FillSlot.SHORT) }
    var processing by remember { mutableStateOf(false) }
    LaunchedEffect(files) {
        for (item in FillSlot.entries) {
            try { files.load(item)?.let { stored[item] = it.name } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { stored[item] = label("文件不可用", "Unavailable") }
        }
    }
    val picker = rememberFillPicker { result ->
        result.onSuccess { changes[importing] = it; message = "" }
            .onFailure { message = label("请选择 2 MB 以内的 WAV 或 MP3。", "Select a WAV or MP3 up to 2 MB.") }
    }
    fun stop() { playing?.cancel(); playing = null; message = "" }
    fun preview(item: FillSlot) {
        stop()
        val volume = audio.volume
        val example = sample(item, symbol, kind)
        val draft = prefs.copy(fillAudio = audio)
        playing = scope.launch {
            message = label("正在试听…", "Playing…")
            try {
                val result = withTimeoutOrNull(10_000) {
                    if (audio.mode == FillMode.CUSTOM && changes.containsKey(item)) {
                        val clip = changes[item]
                        if (clip != null && volume > 0) {
                            player.playClip(clip.bytes, volume)
                            PlaybackResult.PLAYED
                        } else playFillAudio(player, draft.copy(fillAudio = audio.copy(mode = FillMode.TONE)), files, example)
                    } else playFillAudio(player, draft, files, example)
                }
                message = when (result) {
                    PlaybackResult.PLAYED -> label("试听完成", "Preview complete")
                    PlaybackResult.MUTED -> label("音量为零", "Volume is zero")
                    PlaybackResult.FALLBACK -> if (draft.fillAudio.mode in listOf(FillMode.CLASSIC, FillMode.PRODUCT))
                        label("本机女声不可用，已播放短音。请检查对应语言的离线女声语音包。",
                            "Played a tone. Check that an offline female voice is installed for this language.")
                    else label("音频不可用，已播放短音。", "Audio unavailable. Played a tone instead.")
                    null -> label("试听超时", "Preview timed out")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = label("无法播放，请检查文件或音频设备。", "Check the audio file and output device.") }
        }
    }
    fun close() { if (!processing) { stop(); dismiss() } }
    AlertDialog(onDismissRequest = ::close, modifier = Modifier.testTag("fill-audio-dialog"),
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label("成交音效", "Fill sounds"), Modifier.weight(1f))
                Row(Modifier.testTag("fill-enabled").toggleable(enabled, !processing, Role.Switch) { enabled = it }
                    .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (enabled) label("已开启", "On") else label("已关闭", "Off"),
                        style = MaterialTheme.typography.bodyMedium)
                    CompactSwitch(enabled, null)
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(label("提示方式", "Sound mode"), style = MaterialTheme.typography.labelLarge)
                FlowRow(Modifier.fillMaxWidth().testTag("fill-mode"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (mode in FillMode.entries) {
                        FilterChip(selected = audio.mode == mode,
                            onClick = { stop(); audio = audio.copy(mode = mode) },
                            label = {
                                Text(when (mode) {
                                    FillMode.ORIGINAL -> label("原版音效", "Original")
                                    FillMode.TONE -> label("经典提示音", "Tones")
                                    FillMode.CLASSIC -> label("经典语音", "Order voice")
                                    FillMode.PRODUCT -> label("品种语音", "Instrument voice")
                                    FillMode.CUSTOM -> label("自定义", "Custom")
                                })
                            }, modifier = Modifier.testTag("fill-mode-$mode"))
                    }
                }
                val voice = audio.mode == FillMode.PRODUCT || audio.mode == FillMode.CLASSIC
                if (voice) {
                    AudioChoice(label("播报语言 · 女声", "Language · Female voice"), audio.language, SpeechLanguage.entries, "fill-language", {
                        when (it) {
                            SpeechLanguage.INTERFACE -> label("跟随界面", "Match interface")
                            SpeechLanguage.CHINESE -> "中文"
                            SpeechLanguage.ENGLISH -> "English"
                        }
                    }) { stop(); audio = audio.copy(language = it) }
                    if (audio.mode == FillMode.PRODUCT) AudioChoice(label("品种名称", "Instrument"), audio.useCode,
                        listOf(false, true), "fill-code", { if (it) label("品种代码", "Code") else label("完整名称", "Full name") }) {
                        stop(); audio = audio.copy(useCode = it)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(label("音量", "Volume"))
                    Slider(audio.volume.toFloat(), { audio = audio.copy(volume = it.roundToInt()) },
                        Modifier.weight(1f).testTag("fill-volume"), valueRange = 0f..100f)
                    Text("${audio.volume}%")
                }
                HorizontalDivider()
                if (audio.mode == FillMode.CUSTOM) {
                    Text(label("WAV / MP3，每项最多 2 MB，留空使用经典提示音。", "WAV / MP3 up to 2 MB each. Empty slots use classic tones."),
                        Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                    for (item in FillSlot.entries) {
                        val file = if (changes.containsKey(item)) changes[item]?.name else stored[item]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(slotName(item))
                                Text(file ?: label("默认", "Default"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton({ importing = item; picker() }, enabled = !processing) { Text(label("导入", "Import")) }
                            IconButton({ preview(item) }) { Icon(AppIcons.PlayArrow, label("试听", "Preview")) }
                            IconButton({ stop(); changes[item] = null }, enabled = file != null && !processing) {
                                Icon(AppIcons.Delete, label("恢复默认", "Reset"))
                            }
                        }
                    }
                } else {
                    if (audio.mode == FillMode.PRODUCT) AudioChoice(label("示例品种", "Sample contract"), symbol,
                        listOf("MCL", "MNQ", "MES", "MGC", "CL", "NQ", "ES", "GC"), "fill-symbol", { it }) { stop(); symbol = it }
                    AudioChoice(label("成交场景", "Sample fill"), slot, FillSlot.entries, "fill-slot", { slotName(it) }) {
                        stop(); slot = it
                    }
                    if (audio.mode == FillMode.CLASSIC && slot in listOf(FillSlot.LONG, FillSlot.SHORT)) {
                        AudioChoice(label("订单类型", "Order type"), kind, OrderKind.entries, "fill-kind", {
                            when (it) {
                                OrderKind.LIMIT -> label("限价", "Limit")
                                OrderKind.MARKET -> label("市价", "Market")
                                OrderKind.STOP -> label("突破", "Stop")
                            }
                        }) { stop(); kind = it }
                    }
                    if (voice) Text(fillPhrase(sample(slot, symbol, kind), audio, audio.english(prefs.language)),
                        Modifier.padding(vertical = 8.dp).testTag("fill-phrase"), style = MaterialTheme.typography.titleSmall)
                    OutlinedButton({ preview(slot) }, Modifier.testTag("fill-preview")) {
                        Icon(AppIcons.PlayArrow, null)
                        Text(label("试听", "Preview"))
                    }
                }
                if (!enabled) Text(label("当前仅供试听。打开右上角开关并保存，成交时即可播放。",
                    "Preview only. Turn on the switch above and save to hear fills."),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                if (message.isNotEmpty()) Text(message, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton({
                stop()
                processing = true
                scope.launch {
                    try {
                        changes.toMap().forEach { (key, clip) -> files.save(key, clip) }
                        if (controller.setFillAudio(audio, enabled)) dismiss()
                        else message = label("设置保存失败", "Could not save settings")
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = label("音频保存失败，请检查存储空间。", "Could not save audio. Check local storage.") }
                    finally { processing = false }
                }
            }, Modifier.testTag("fill-save"), enabled = !processing && !saving) { Text(label("保存", "Save")) }
        }, dismissButton = { TextButton(::close, enabled = !processing) { Text(label("取消", "Cancel")) } })
}
