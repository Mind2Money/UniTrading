package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.UiLanguage
import com.unitrading.broker.CapacityReference
import com.unitrading.broker.Instrument
import com.unitrading.broker.Side
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Display only. Replacing the source drops the previous account's number even before the first emission. */
@Composable
internal fun RithmicPfReference(source: Flow<CapacityReference?>) {
    val reference by key(source) { source.collectAsState(null) }
    val value = reference ?: return
    if (value.status != "RITHMIC_PF_LOCAL" && value.status != "RITHMIC_PF_HISTORY") return
    LocalizedText(value.message, Modifier.fillMaxWidth().testTag("rithmic-pf-reference"),
        color = TradingColors.Muted, fontSize = 13.sp, lineHeight = 18.sp)
}

/** An inline editor in the current ticket. No changes to the order draft or to any other account. */
@Composable
internal fun RithmicRatioControl(editor: TicketEditor, instrument: Instrument, side: Side, busy: Boolean) {
    val broker = editor.plugin as? RithmicBroker ?: return
    val id = editor.account.id
    val execution = instrument.executionSymbol
    val symbol = execution ?: instrument.symbol
    val product = instrument.futures?.productCode
    val source = remember(broker, id, symbol, product, side) { broker.ratioInfo(id, symbol, product, side) }
    val current by key(source) { source.collectAsState(null) }
    val data = current ?: return
    key(source) {
        val en = LocalLanguage.current == UiLanguage.ENGLISH
        fun t(zh: String, english: String) = if (en) english else zh
        val colors = TradingColors
        val shape = RoundedCornerShape(10.dp)
        var expanded by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var manual by remember { mutableStateOf(false) }
        var input by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val reveal = remember { BringIntoViewRequester() }
        LaunchedEffect(expanded, manual) {
            if (expanded) {
                withFrameNanos { }
                reveal.bringIntoView()
            }
        }
        val enabled = !busy && !saving
        val label = if (data.manual == null) t("自动识别", "Auto") else t("手动", "Manual")
        val ratio = data.manual ?: data.detected
        val status = if (ratio == null) label else "$label · 1 ∶ $ratio"
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(reveal).clip(shape).then(if (expanded) Modifier.background(colors.Raised) else Modifier)) {
            Row(Modifier.fillMaxWidth().testTag("rithmic-ratio").clickable(enabled = enabled, role = Role.Button) {
                if (!expanded) {
                    manual = data.manual != null
                    input = ratio?.toString().orEmpty()
                    failed = false
                }
                expanded = !expanded
            }.padding(horizontal = if (expanded) 12.dp else 0.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("Mini / Micro 换算", "Mini / Micro ratio"), Modifier.weight(1f), color = colors.Muted, fontSize = 14.sp)
                Text(status, Modifier.testTag("rithmic-ratio-status"), color = colors.Accent, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(if (expanded) "  ▴" else "  ▾", color = colors.Accent, fontSize = 14.sp)
            }
            if (execution != null) {
                val projection = remember(broker, id, execution, side) { broker.pfReference(id, execution, side) }
                RithmicPfReference(projection)
            }
            if (expanded) Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("仅当前子账户", "This subaccount only") + " · " + editor.account.name,
                    color = colors.Muted, fontSize = 13.sp, maxLines = 1)
                SegmentedChoice(listOf(false, true), manual,
                    { if (it) t("手动设置", "Manual") else t("自动识别", "Auto") },
                    { if (it) "rithmic-ratio-manual" else "rithmic-ratio-auto" },
                    { manual = it; failed = false }, Modifier.fillMaxWidth(), enabled = enabled, height = 35.dp)
                val value = input.toIntOrNull()?.takeIf { it in 1..100 }
                if (manual) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("1 Mini  =", color = colors.Ink, fontSize = 15.sp)
                        BasicTextField(input, { if (it.length <= 3 && it.all { c -> c in '0'..'9' }) input = it },
                            Modifier.weight(1f).clip(shape).background(colors.Surface).border(1.dp, colors.Border, shape)
                                .testTag("rithmic-ratio-value").padding(9.dp),
                            enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.Ink, textAlign = TextAlign.Center),
                            cursorBrush = SolidColor(colors.Accent))
                        Text("Micro", color = colors.Ink, fontSize = 15.sp)
                    }
                    if (value == null) Text(t("请输入 1 到 100 的整数", "Enter a whole number from 1 to 100"),
                        color = colors.Muted, fontSize = 13.sp)
                }
                val direction = if (side == Side.BUY) t("买入", "buy") else t("卖出", "sell")
                Row(Modifier.fillMaxWidth().background(colors.Surface, shape).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    listOf(t("账户$direction", "Account $direction") to data.accountSide,
                        t("品种$direction", "Product $direction") to data.productSide,
                        t("单笔上限", "Per order") to data.maxOrder).forEach { (caption, number) ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(caption, color = colors.Muted, fontSize = 12.sp)
                            Text(number?.toString() ?: "—", color = colors.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                val note = when {
                    data.accountSide == null -> t("服务器未提供当前方向的账户额度，比例暂不参与计算。", "No account limit for this side. The ratio is inactive.")
                    !data.micro -> t("当前合约按标准手数计入额度。", "This contract counts in standard lots.")
                    !manual && data.detected == null -> t("无法确认换算比例，按原始限额计算。", "Ratio unavailable. Using unscaled limits.")
                    else -> t("按持仓和未成交开仓单估算，实际以券商为准。", "Estimate includes positions and working entries. Broker rules apply.")
                }
                Text(note, color = colors.Muted, fontSize = 13.sp, lineHeight = 18.sp)
                val limit = data.maxOrder
                Text(if (limit == null) t("换算只影响持仓额度，不会提高单笔硬上限。", "The ratio only affects exposure. Order caps still apply.")
                    else t("服务器单笔上限 $limit 张，换算后仍然生效。", "The server cap of $limit per order still applies."),
                    color = colors.Muted, fontSize = 13.sp, lineHeight = 18.sp)
                if (failed) Text(t("未能保存，请重试", "Could not save. Try again."), color = colors.Loss, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ expanded = false }, enabled = !saving) { Text(t("取消", "Cancel")) }
                    Button(onClick = {
                        val next = if (manual) requireNotNull(value) else null
                        saving = true
                        scope.launch {
                            try { broker.setMicroRatio(id, next); expanded = false }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed = true }
                            finally { saving = false }
                        }
                    }, enabled = enabled && (!manual || value != null), shape = shape, modifier = Modifier.testTag("rithmic-ratio-save")) {
                        Text(if (saving) t("保存中…", "Saving…") else t("保存", "Save"))
                    }
                }
            }
        }
    }
}
