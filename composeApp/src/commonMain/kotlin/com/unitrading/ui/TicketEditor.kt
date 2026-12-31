package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch

internal val LocalTicketEditor = compositionLocalOf<TicketEditor?> { null }

internal class TicketEditor(
    val presets: RiskPresets, val plugin: BrokerPlugin?, val account: AccountInfo, val saved: AccountBrackets,
) {
    constructor(runtime: TradingRuntime, plugin: BrokerPlugin, account: AccountInfo, saved: AccountBrackets) :
        this(runtime.ticketPresets, plugin, account, saved)

    val replay get() = plugin == null
    val id = presets.id(plugin?.descriptor?.id ?: "replay", account.id, account.currency)
    fun initialTerms() = if (replay || saved.enabled) TicketTerms() else presets.defaults.state.value[id] ?: TicketTerms()
    var terms by mutableStateOf(initialTerms())
    var lastRisk = ""
    var applyingPreset = false
        private set
    var appliedPreset by mutableStateOf<NamedTicket?>(null)
        private set

    fun resetInputs() {
        terms = initialTerms()
        lastRisk = ""
        appliedPreset = null
    }

    fun applyPreset(preset: NamedTicket, draft: OrderDraft, change: (OrderDraft) -> Unit) {
        applyingPreset = true
        try {
            change(preset.fill(draft))
            terms = preset.terms
            lastRisk = terms.risk.orEmpty()
            appliedPreset = preset
        } finally { applyingPreset = false }
    }

    fun switch(risk: Boolean, spec: Instrument, draft: OrderDraft, order: OrderRequest?, change: (OrderDraft) -> Unit) {
        if (saved.enabled || risk == (terms.risk != null)) return
        if (!risk) {
            lastRisk = terms.risk.orEmpty()
            terms = terms.copy(risk = null)
            if (order != null && order.stopLoss != null) {
                change(draft.copy(quantity = spec.formatQuantity(order.lotsHundredths), stopLossEnabled = true))
            }
            return
        }
        if (terms.sl != TicketUnit.CASH) {
            terms = terms.copy(risk = lastRisk)
            return
        }
        // The amount is for the whole position. Freeze the visible stop before solving
        // for a new size. Never infer a distance or reuse a hidden price on invalid input.
        val stop = order?.stopLoss
        val budget = terms.stop.takeIf { riskAmount(it) != null }.orEmpty()
        val ceiling = terms.ceiling.ifBlank { if (stop != null) draft.quantity else "" }
        terms = terms.copy(risk = budget, sl = TicketUnit.PRICE, stop = "", ceiling = ceiling)
        change(draft.copy(stopLoss = stop?.let(spec::formatPrice).orEmpty(), stopLossEnabled = true))
    }
}

@Composable
private fun TicketNumber(value: String, tag: String, enabled: Boolean, modifier: Modifier = Modifier,
    integer: Boolean = false, label: String = "", change: (String) -> Unit) {
    val colors = TradingColors
    val shape = RoundedCornerShape(8.dp)
    Row(modifier.border(1.dp, colors.Border, shape).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (label.isNotBlank()) Text(label, fontSize = 11.sp, color = colors.Muted)
        BasicTextField(value, change, Modifier.weight(1f).testTag(tag), enabled = enabled, singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.Ink, textAlign = TextAlign.Center),
            keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal),
            decorationBox = { inner -> Box(Modifier.fillMaxWidth().heightIn(min = if (LocalLandscapeTicket.current) 29.dp else if (LocalPhoneTicket.current) 44.dp else 36.dp),
                contentAlignment = Alignment.Center) { inner() } })
    }
}

@Composable
private fun Presets(editor: TicketEditor, busy: Boolean) {
    val repository = editor.presets
    val all by repository.state.collectAsState()
    val defaults = all[editor.id] ?: listOf("50", "100", "250", "500")
    var input by remember(editor) { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()
    var saving by remember(editor) { mutableStateOf(false) }
    var failed by remember(editor) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        defaults.forEachIndexed { index, value ->
            val selected = riskAmount(editor.terms.risk.orEmpty()) == riskAmount(value)
            Surface(onClick = { editor.terms = editor.terms.copy(risk = value) },
                enabled = !busy, shape = RoundedCornerShape(8.dp),
                color = if (selected) TradingColors.Selection else TradingColors.Surface,
                border = BorderStroke(1.dp, if (selected) TradingColors.Accent else TradingColors.Border),
                modifier = Modifier.weight(1f).testTag("risk-preset-$index")) {
                Box(Modifier.heightIn(min = if (LocalPhoneTicket.current) 44.dp else 34.dp), contentAlignment = Alignment.Center) {
                    Text(value, fontSize = 13.sp, color = if (selected) TradingColors.Accent else TradingColors.Ink)
                }
            }
        }
        IconButton({ input = if (input == null) defaults else null; failed = false },
            Modifier.testTag("risk-presets-edit"), enabled = !busy && !saving) {
            Icon(AppIcons.Tune, "编辑风险档位", Modifier.size(18.dp), tint = TradingColors.Muted)
        }
    }
    input?.let { values ->
        val valid = values.mapNotNull(::riskAmount).distinct().size == 4
        Column(Modifier.fillMaxWidth().background(TradingColors.Shell, RoundedCornerShape(9.dp)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("风险快捷档位 · ${editor.account.currency}", style = MaterialTheme.typography.labelMedium)
            values.chunked(2).forEachIndexed { row, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    pair.forEachIndexed { col, value ->
                        val index = row * 2 + col
                        TicketNumber(value, "risk-level-$index", !saving && !busy, Modifier.weight(1f), label = "${index+1}档") { next ->
                            input = values.toMutableList().apply { set(index, next) }
                        }
                    }
                }
            }
            if (!valid || failed) Text(if (failed) "保存失败，请重试" else "请填写四个不同的正数，最多两位小数",
                color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton({ input = null }, enabled = !saving) { Text("取消") }
                TextButton({
                    saving = true
                    scope.launch {
                        failed = !repository.save(editor.id, values)
                        saving = false
                        if (!failed) input = null
                    }
                }, Modifier.testTag("risk-presets-save"), enabled = !busy && valid && !saving) { Text("保存档位") }
            }
        }
    }
}

@Composable
internal fun TicketMode(editor: TicketEditor, spec: Instrument, draft: OrderDraft, order: OrderRequest?,
    change: (OrderDraft) -> Unit, busy: Boolean) {
    val landscape = LocalLandscapeTicket.current
    SegmentedChoice(listOf(false,true), editor.terms.risk != null, { if (it) "风险" else "手数" },
        { if (it) "ticket-mode-risk" else "ticket-mode-size" }, { editor.switch(it, spec, draft, order, change) },
        Modifier.width(if (landscape) 104.dp else 110.dp), enabled = !busy,
        height = if (landscape) 34.dp else if (LocalPhoneTicket.current) 44.dp else 36.dp)
}

@Composable
internal fun TicketSizing(editor: TicketEditor, spec: Instrument, draft: OrderDraft, change: (OrderDraft) -> Unit,
    cap: QuantityCapacityState, busy: Boolean, order: OrderRequest?, quote: Quote? = null) {
    val terms = editor.terms
    val risk = terms.risk != null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (risk) TicketNumber(terms.risk.orEmpty(), "ticket-risk", !busy, Modifier.weight(1f), label = "风险 ${spec.currency}") {
            editor.terms = terms.copy(risk = it)
        } else Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val quantities = if (spec.quantityDecimals == 0) listOf(100L,200L,300L,500L,1000L) else listOf(1L,5L,10L,50L,100L)
            val choices = quantities.filter { it in spec.minLotsHundredths..spec.maxLotsHundredths &&
                spec.lotStepHundredths > 0 && it % spec.lotStepHundredths == 0L }
            for (lots in choices) {
                val selected = spec.parseQuantity(draft.quantity) == lots
                TextButton({ change(draft.copy(quantity = spec.formatQuantity(lots))) },
                    modifier = Modifier.weight(1f).testTag("order-quantity-preset-$lots")
                        .then(if (LocalLandscapeTicket.current) Modifier.height(30.dp) else Modifier),
                    shape = RoundedCornerShape(7.dp), contentPadding = PaddingValues(0.dp),
                    enabled = !busy && (cap.checkedMaximum?.let { lots <= it } != false),
                    colors = if (LocalLandscapeTicket.current) ButtonDefaults.textButtonColors(
                        containerColor = if (selected) MaterialTheme.colorScheme.primary else TradingColors.Shell,
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else TradingColors.Ink)
                    else ButtonDefaults.textButtonColors(containerColor = if (selected) TradingColors.Selection else TradingColors.Shell)) {
                    Text(spec.formatQuantity(lots), fontSize = 12.sp)
                }
            }
        }
        if (!LocalLandscapeTicket.current || risk) TicketMode(editor, spec, draft, order, change, busy)
    }
    if (risk) {
        Presets(editor, busy)
        RiskLimitField(editor, spec, cap, busy, order, quote, compact = true)
    }
}

@Composable
internal fun RiskLimitField(editor: TicketEditor, spec: Instrument, cap: QuantityCapacityState,
    busy: Boolean, order: OrderRequest?, quote: Quote?, compact: Boolean) {
    val terms = editor.terms
    val settings = terms.brackets(editor.saved, spec)
    val missing = terms.ceiling.isBlank()
    val invalid = !missing && settings.sizingMaxLots == null
    val capped = cap.sizedUnder == ORDER_SIZE_LIMIT && order != null
    val language = LocalLanguage.current
    fun label(zh: String, en: String) = if (language == UiLanguage.ENGLISH) en else zh
    val unit = language.render(spec.quantityUnit)
    val title = label("单笔上限", "Max per order")
    val badge = when {
        missing -> label("必填", "Required")
        invalid -> label("请修改", "Invalid")
        capped -> label("上限生效", "Capped")
        else -> null
    }
    val hint = when {
        missing -> label("填写上限并设置止损后，自动计算手数。", "Enter a limit and set a stop to calculate size.")
        invalid -> {
            val range = "${spec.formatQuantity(spec.minLotsHundredths)}–${spec.formatQuantity(spec.maxLotsHundredths)} $unit"
            val step = spec.formatQuantity(spec.lotStepHundredths)
            label("请输入 $range，步长为 $step。", "Enter $range in steps of $step.")
        }
        capped -> {
            val estimated = settings.riskEstimate(order, spec, quote)
            val size = language.render("${spec.formatQuantity(order.lotsHundredths)} ${spec.quantityUnit}")
            if (estimated != null && estimated > order.lotsHundredths) {
                val raw = language.render("${spec.formatQuantity(estimated)} ${spec.quantityUnit}")
                label("按风险计算为 $raw，受上限限制，本单 $size。", "Risk estimate: $raw. Capped at $size.")
            } else label("受单笔上限限制，本单 $size。", "Size capped at $size per order.")
        }
        else -> label("按风险金额和止损距离自动计算，手数不超过此上限。", "Size is based on risk and stop distance, up to this limit.")
    }
    val colors = TradingColors
    val dark = colors.Surface.luminance() < .4f
    val tone = when {
        invalid -> colors.Loss
        capped -> if (dark) Color(0xffffc978) else Color(0xff8b4b00)
        else -> colors.Accent
    }
    var focused by remember(editor) { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val card = RoundedCornerShape(12.dp)
    val textSize = if (compact) 13 else 16
    Column(Modifier.fillMaxWidth().background(tone.copy(alpha = if (dark) .1f else .055f), card)
        .border(1.dp, tone.copy(alpha = .32f), card).padding(horizontal = 12.dp, vertical = 9.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, color = colors.Ink, fontSize = (textSize + 2).sp, fontWeight = FontWeight.Bold)
                if (badge != null) Text(badge, Modifier.background(tone.copy(alpha = .12f), RoundedCornerShape(5.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp), color = tone, fontWeight = FontWeight.Bold,
                    fontSize = (textSize - 1).sp, lineHeight = (textSize + 3).sp)
            }
            BasicTextField(terms.ceiling, { editor.terms = editor.terms.copy(ceiling = it) },
                Modifier.width(if (compact) 112.dp else 155.dp).testTag("ticket-limit")
                    .semantics { contentDescription = "$title ($unit)" }
                    .onFocusChanged { focused = it.isFocused }.background(colors.Surface, shape)
                    .border(if (focused) 2.dp else 1.dp, if (focused) colors.Accent else tone.copy(alpha = .72f), shape),
                enabled = !busy, singleLine = true, cursorBrush = SolidColor(colors.Accent),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.Ink, fontWeight = FontWeight.Bold,
                    fontSize = (textSize + 4).sp, textAlign = TextAlign.Center),
                keyboardOptions = KeyboardOptions(keyboardType = if (spec.quantityDecimals == 0) KeyboardType.Number else KeyboardType.Decimal),
                decorationBox = { inner ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            if (missing && !focused) Text(label("请输入", "Enter"), color = colors.Muted, fontSize = textSize.sp)
                            inner()
                        }
                        Text(unit, color = colors.Muted, fontSize = (textSize - 1).sp)
                    }
                })
        }
        Spacer(Modifier.height(4.dp))
        Text(hint, Modifier.testTag("ticket-limit-hint"), color = if (badge != null) tone else colors.Muted,
            fontSize = textSize.sp, lineHeight = (textSize + 5).sp, letterSpacing = 0.sp)
    }
}

@Composable
internal fun TicketLeg(stop: Boolean, editor: TicketEditor, spec: Instrument, draft: OrderDraft, quote: Quote?,
    change: (OrderDraft) -> Unit, required: Boolean, enabled: Boolean, modifier: Modifier) {
    val terms = editor.terms
    val tag = if (stop) "order-sl" else "order-tp"
    val unit = if (stop) terms.sl else terms.tp
    val active = required || unit != TicketUnit.PRICE || (if (stop) draft.stopLossEnabled else draft.takeProfitEnabled)
    var open by remember(editor) { mutableStateOf(false) }
    val colors = TradingColors
    fun select(next: TicketUnit, text: String) {
        editor.terms = if (stop) editor.terms.copy(sl = next, stop = text) else editor.terms.copy(tp = next, target = text)
    }
    fun choose(next: TicketUnit) {
        change(draft.withProtectionPrice(stop, ""))
        select(next, if (next == TicketUnit.R) "2" else "")
    }
    fun enable(next: Boolean) {
        change(draft.withProtectionEnabled(spec, quote, stop, next))
        if (!next) select(TicketUnit.PRICE, "")
    }
    Column(modifier.border(1.dp, colors.Border, RoundedCornerShape(9.dp)).padding(horizontal = 6.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = if (LocalLandscapeTicket.current) 30.dp else if (LocalPhoneTicket.current) 44.dp else 36.dp)
                .testTag("$tag-enabled").toggleable(active, enabled = enabled && !required, role = Role.Switch,
                    onValueChange = ::enable), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (LocalLandscapeTicket.current) {
                    Text(if (stop) "止损" else "止盈", fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        color = if (!active) colors.Muted else if (stop) colors.DownText else colors.UpText)
                } else {
                    CompactSwitch(active, onCheckedChange = null, enabled = enabled && !required)
                    Text(if (stop) "止损" else "止盈", fontSize = 12.sp)
                }
            }
            Box {
                TextButton({ open = true }, Modifier.testTag("$tag-unit")
                    .then(if (LocalLandscapeTicket.current) Modifier.height(30.dp) else Modifier), enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 2.dp)) {
                    Text(if (LocalLandscapeTicket.current && !active) "关闭" else unit.label, fontSize = 12.sp, color = if (active) colors.Accent else colors.Muted)
                    Icon(AppIcons.ExpandMore, null, Modifier.size(14.dp))
                }
                WorkspaceDropdown(open, { open = false }, shape = RoundedCornerShape(10.dp), containerColor = colors.Surface) {
                    if (LocalLandscapeTicket.current && active && !required) {
                        WorkspaceMenuItem(text = { Text("关闭") }, onClick = { open = false; enable(false) },
                            modifier = Modifier.testTag("$tag-off"))
                    }
                    for (option in TicketUnit.entries) {
                        if (stop && (option == TicketUnit.R || required && option == TicketUnit.CASH)) continue
                        WorkspaceMenuItem(checked = active && option == unit, text = { Text(option.label) }, onClick = {
                            open = false
                            if (option != unit || !active) choose(option)
                        }, modifier = Modifier.testTag("$tag-${option.name}"))
                    }
                }
            }
        }
        if (active) {
            val value = if (unit == TicketUnit.PRICE) (if (stop) draft.stopLoss else draft.takeProfit)
                else if (stop) terms.stop else terms.target
            fun update(next: String) {
                if (unit == TicketUnit.PRICE) change(draft.withProtectionPrice(stop, next)) else select(unit, next)
            }
            Row(Modifier.fillMaxWidth().padding(bottom = if (LocalLandscapeTicket.current) 1.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val ticks = unit == TicketUnit.TICKS
                if (ticks) TextButton({ update(((value.toLongOrNull() ?: 1L) - 1).coerceAtLeast(1).toString()) },
                    Modifier.width(36.dp), enabled = enabled && (value.toLongOrNull() ?: 0) > 1, contentPadding = PaddingValues(0.dp)) { Text("−") }
                TicketNumber(value, if (required && unit == TicketUnit.PRICE) "order-risk-sizing-sl" else tag,
                    enabled, Modifier.weight(1f), ticks, if (unit == TicketUnit.CASH) spec.currency else "") { update(it) }
                if (ticks) TextButton({ update(((value.toLongOrNull() ?: 0L) + 1).toString()) },
                    Modifier.width(36.dp), enabled = enabled && (value.toLongOrNull() ?: 0L) in 0 until Long.MAX_VALUE,
                    contentPadding = PaddingValues(0.dp)) { Text("+") }
            }
            if (stop && value.isBlank() && !required && terms.tp != TicketUnit.R)
                Text("不带止损", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun TicketTotals(spec: Instrument, order: OrderRequest, entry: Long?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (stop in listOf(true, false)) {
            val price = if (stop) order.stopLoss else order.takeProfit
            val pnl = if (price != null && entry != null)
                runCatching { grossPnl(spec, order.side, order.lotsHundredths, entry, price) }.getOrNull() else null
            Column(Modifier.weight(1f)) {
                if (price != null) {
                    Text((if (stop) "SL " else "TP ") + spec.formatPrice(price),
                        style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                    Text(pnl?.let { money(it, signed = true) + " " + spec.currency } ?: "—",
                        style = MaterialTheme.typography.labelMedium, color = if (stop) TradingColors.Loss else TradingColors.Up)
                }
            }
        }
    }
}

@Composable
internal fun SaveTicketSettings(editor: TicketEditor, spec: Instrument, draft: OrderDraft, busy: Boolean,
    accountName: String? = null) {
    if (editor.replay || editor.saved.enabled) return
    val accountLabel = accountName ?: editor.plugin?.let { LocalAccountAliases.current.account(it.descriptor.id, editor.account) } ?: editor.account.name
    val repository = editor.presets.defaults
    val saved by repository.state.collectAsState()
    val previous = saved[editor.id]
    val terms = editor.terms
    val value = terms.relativeDefaults()
    val valid = value != null && (value.risk == null || value.brackets(editor.saved, spec).sizingMaxLots != null)
    val matches = value != null && value == previous
    val language = LocalLanguage.current
    fun t(cn: String, en: String) = if (language == UiLanguage.ENGLISH) en else cn
    val scope = rememberCoroutineScope()
    var saving by remember(editor) { mutableStateOf(false) }
    var failed by remember(editor, terms) { mutableStateOf(false) }
    var prompt by remember(editor, terms, spec.symbol) { mutableStateOf(false) }
    var clear by remember(editor, terms, spec.symbol) { mutableStateOf(false) }
    val colors = TradingColors
    val manualPrice = (terms.sl == TicketUnit.PRICE && draft.stopLossEnabled && draft.stopLoss.isNotBlank()) ||
        (terms.tp == TicketUnit.PRICE && draft.takeProfitEnabled && draft.takeProfit.isNotBlank())
    fun persist() {
        if (saving) return
        val snapshot = value
        val remove = clear
        if (!remove && snapshot == null) return
        saving = true
        failed = false
        // Bind the write to the reviewed account, even if the panel closes or switches accounts.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (remove) repository.clear(editor.id) else repository.save(editor.id, checkNotNull(snapshot))
                }
                failed = !ok
                if (ok) prompt = false
            } finally { saving = false }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(t("仅用于 $accountLabel", "Only for $accountLabel"), Modifier.weight(1f), color = colors.Muted,
            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (previous != null) TextButton({
            clear = true
            prompt = true
            failed = false
        }, Modifier.testTag("ticket-settings-clear"), enabled = !busy && !saving) {
            Text(t("清除", "Clear"), color = colors.Muted)
        }
        TextButton(onClick = { clear = false; prompt = true; failed = false },
            enabled = !busy && !saving && !matches && valid,
            shape = RoundedCornerShape(8.dp), modifier = Modifier.testTag("ticket-settings-save"),
            colors = ButtonDefaults.textButtonColors(containerColor = colors.Selection,
                contentColor = colors.Accent, disabledContentColor = if (matches) colors.Accent else colors.Muted)) {
            Text(when {
                saving -> t("保存中…", "Saving…")
                matches -> t("✓ 已保存", "✓ Saved")
                else -> t("保存模板", "Save template")
            })
        }
    }
    if (manualPrice) Text(t("仅记住价格模式，不保存具体价格。", "Only the price mode is saved, never the price."),
        color = colors.Muted, style = MaterialTheme.typography.bodySmall)
    if (prompt && (clear || valid)) ActionDialog(
        if (clear) t("清除下单模板", "Clear order template") else t("保存下单模板", "Save order template"),
        if (clear) AppIcons.Delete else AppIcons.ReceiptLong,
        if (clear) t("确认清除", "Clear") else t("保存到当前子账户", "Save for this account"),
        onDismiss = { prompt = false }, onAction = ::persist, danger = clear, tag = "ticket-settings-confirm",
        enabled = !busy, busy = saving) {
        ReviewSummary(accountLabel, listOfNotNull(editor.plugin?.descriptor?.name,
            editor.plugin?.descriptor?.environment?.label?.let(language::render), editor.account.currency).joinToString("  ·  "))
        if (!clear && value != null) {
            EstimateRow(t("下单模式", "Sizing"), if (value.risk != null) t("风险", "Risk") else t("手数", "Quantity"))
            if (value.risk != null) {
                EstimateRow(t("单笔风险", "Risk"), value.risk + " " + editor.account.currency)
                EstimateRow(t("单笔上限", "Order limit"), value.ceiling + " " + spec.quantityUnit)
            }
            fun format(unit: TicketUnit, input: String): String = when (unit) {
                TicketUnit.PRICE -> t("价格", "Price")
                TicketUnit.TICKS -> if (input.isBlank()) "Ticks" else "$input Ticks"
                TicketUnit.CASH -> t("金额", "Amount") + if (input.isBlank()) "" else "  ·  $input " + editor.account.currency
                TicketUnit.R -> if (input.isBlank()) t("盈亏比 R", "Ratio R") else "$input R"
            }
            EstimateRow(t("止损", "Stop loss"), format(value.sl, value.stop))
            EstimateRow(t("止盈", "Take profit"), format(value.tp, value.target))
            Text(t("切换账户或重启后将恢复此模板。价格模式只保存输入方式，不保存具体价格。",
                "Restored on this device after switching accounts or restarting. Absolute prices are never saved."), color = colors.Muted)
        } else Text(t("下次打开此子账户时，止损和止盈均默认为价格。当前订单草稿、持仓和挂单不变。",
            "New tickets will default to Price for both legs. The current draft, positions and orders are unchanged."))
        if (failed) Text(t("保存失败，请重试", "Save failed. Try again."), color = colors.Loss)
    }
}
