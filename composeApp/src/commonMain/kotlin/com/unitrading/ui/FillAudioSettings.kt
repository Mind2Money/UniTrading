package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
    FillMode.PRODUCT -> reviewText("品种语音", "Instrument voice")
    FillMode.CUSTOM -> reviewText("自定义", "Custom sounds")
}

@Composable
private fun slotName(slot: FillSlot) = when (slot) {
    FillSlot.LONG -> reviewText("开多", "Long")
    FillSlot.SHORT -> reviewText("开空", "Short")
    FillSlot.PROFIT -> reviewText("止盈", "Take profit")
    FillSlot.LOSS -> reviewText("止损", "Stop loss")
}

private fun sample(slot: FillSlot, symbol: String) = TradeFill(
    "sample", "sample", "sample", when (slot) {
        FillSlot.LONG, FillSlot.SHORT -> OrderRole.ENTRY
        FillSlot.PROFIT -> OrderRole.TAKE_PROFIT
        FillSlot.LOSS -> OrderRole.STOP_LOSS
    }, symbol, if (slot == FillSlot.LONG || slot == FillSlot.PROFIT) Side.BUY else Side.SELL,
    OrderKind.LIMIT, opensPosition = slot == FillSlot.LONG || slot == FillSlot.SHORT, partial = false
)

@Composable
private fun <T> AudioChoice(title: String, selected: T, values: List<T>, tag: String,
    label: @Composable (T) -> String, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton({ expanded = true }, Modifier.testTag(tag),
                colors = ButtonDefaults.textButtonColors(contentColor = TradingColors.Muted)) {
                Text(label(selected))
                Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp))
            }
            WorkspaceDropdown(expanded, { expanded = false }) {
                values.forEach { item ->
                    WorkspaceMenuItem(checked = item == selected, text = { Text(label(item)) }, modifier = Modifier.testTag("$tag-$item"),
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
        val example = sample(item, symbol)
        val draft = prefs.copy(fillAudio = audio)
        playing = scope.launch {
            message = label("正在试听…", "Playing…")
            try {
                val result = withTimeoutOrNull(10_000) {
                    playFillAudio(player, draft, files, example) { key ->
                        if (changes.containsKey(key)) changes[key] else files.load(key)
                    }
                }
                message = when (result) {
                    PlaybackResult.PLAYED -> label("试听完成", "Preview complete")
                    PlaybackResult.MUTED -> label("音量为零", "Volume is zero")
                    PlaybackResult.FALLBACK -> if (draft.fillAudio.mode == FillMode.PRODUCT)
                        label("本机女声不可用，已播放原版音效。请检查对应语言的离线女声语音包。",
                            "Original sound played. Check the offline female voice for this language.")
                    else label("未指定可用音频，已播放原版音效。", "No usable clip. Original sound played.")
                    null -> label("试听超时", "Preview timed out")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = label("无法播放，请检查文件或音频设备。", "Check the audio file and output device.") }
        }
    }
    fun close() { if (!processing) { stop(); dismiss() } }
    val c = TradingColors
    TradingFormDialog(onDismissRequest = ::close, modifier = Modifier.testTag("fill-audio-dialog"),
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).background(c.Accent.copy(alpha = .09f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center) {
                    Icon(AppIcons.VolumeUp, null, tint = c.Accent, modifier = Modifier.size(21.dp))
                }
                Text(label("成交音效", "Fill sounds"), Modifier.weight(1f).padding(horizontal = 10.dp))
                Row(Modifier.testTag("fill-enabled").toggleable(enabled, !processing, Role.Switch) { enabled = it }
                    .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (enabled) label("已开启", "On") else label("已关闭", "Off"),
                        style = MaterialTheme.typography.bodySmall, color = c.Muted)
                    CompactSwitch(enabled, null, checkedTrack = c.Accent)
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth().testTag("fill-mode").selectableGroup()
                    .background(c.Shell, RoundedCornerShape(11.dp)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (mode in FillMode.entries) {
                        val selected = audio.mode == mode
                        val shape = RoundedCornerShape(8.dp)
                        Surface(Modifier.weight(1f).clip(shape).testTag("fill-mode-$mode")
                            .selectable(selected, enabled = !processing, role = Role.RadioButton) {
                                stop()
                                audio = audio.copy(mode = mode)
                            }, shape = shape, color = if (selected) c.Surface else c.Shell,
                            shadowElevation = if (selected) 2.dp else 0.dp) {
                            Box(Modifier.heightIn(min = 36.dp).padding(3.dp), contentAlignment = Alignment.Center) {
                                Text(when (mode) {
                                    FillMode.ORIGINAL -> label("原版音效", "Original")
                                    FillMode.PRODUCT -> label("品种语音", "Instrument voice")
                                    FillMode.CUSTOM -> label("自定义", "Custom")
                                }, textAlign = TextAlign.Center, color = if (selected) c.Accent else c.Muted,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                PercentSlider(label("音量", "Volume"), audio.volume.toFloat(), "fill-volume",
                    { audio = audio.copy(volume = it.roundToInt()) }, enabled = !processing)
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = c.Border.copy(alpha = .5f))
                val voice = audio.mode == FillMode.PRODUCT
                if (voice) {
                    AudioChoice(label("播报语言", "Language"), audio.language, SpeechLanguage.entries, "fill-language", {
                        when (it) {
                            SpeechLanguage.INTERFACE -> label("跟随界面 · 女声", "Interface · Female")
                            SpeechLanguage.CHINESE -> label("中文 · 女声", "Chinese · Female")
                            SpeechLanguage.ENGLISH -> label("English · 女声", "English · Female")
                        }
                    }) { stop(); audio = audio.copy(language = it) }
                    AudioChoice(label("品种名称", "Instrument"), audio.useCode,
                        listOf(false, true), "fill-code", { if (it) label("品种代码", "Code") else label("完整名称", "Full name") }) {
                        stop(); audio = audio.copy(useCode = it)
                    }
                }
                if (audio.mode == FillMode.CUSTOM) {
                    Text(label("WAV / MP3，每项最多 2 MB，留空使用原版音效。", "WAV / MP3 up to 2 MB each. Empty slots use original sounds."),
                        Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                    for (item in FillSlot.entries) {
                        val file = if (changes.containsKey(item)) changes[item]?.name else stored[item]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(slotName(item))
                                Text(file ?: label("原版音效", "Original sound"), maxLines = 1, overflow = TextOverflow.Ellipsis,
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
                    if (voice) Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)
                        .background(c.Shell, RoundedCornerShape(10.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(symbol, style = MaterialTheme.typography.labelMedium, color = c.Accent)
                            Text(slotName(slot) + label(" · 播报示例", " · Voice preview"),
                                style = MaterialTheme.typography.bodySmall, color = c.Muted)
                        }
                        Text(fillPhrase(sample(slot, symbol), audio, audio.english(prefs.language)),
                            Modifier.testTag("fill-phrase"), style = MaterialTheme.typography.titleSmall)
                    }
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
            DialogActionButton({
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
        }, dismissButton = { DialogCancelButton(::close, enabled = !processing) { Text(label("取消", "Cancel")) } })
}
