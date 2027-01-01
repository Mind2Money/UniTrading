package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val LocalTouchTicket = compositionLocalOf { false }
private val LocalTicketViewport = compositionLocalOf { Dp.Unspecified }
internal val LocalDesktopTicketCloseTag = compositionLocalOf { "fullscreen-ticket-close" }

private class TicketPaint(
    palette: TradingPalette, val touch: Boolean, val narrow: Boolean, val field: Dp, val gap: Dp,
) {
    // Tablet tickets retain their touch geometry and colours. Desktop uses the workspace palette.
    val inset = if (narrow) 7.dp else 10.dp
    val actionHeight = maxOf(40.dp, field + 6.dp)
    val presetHeight = maxOf(26.dp, field - 6.dp)
    private val dark = palette.Surface.luminance() < .4f
    val paper = if (!touch) palette.Surface else if (dark) palette.Surface else Color.White
    val fill = if (!touch) palette.Raised else if (dark) palette.Raised else Color(0xfff1f4f9)
    val line = if (!touch) palette.Border else if (dark) palette.Border else Color(0xffdce1e5)
    val ink = if (!touch) palette.Ink else if (dark) palette.Ink else Color(0xff131b25)
    val grey = if (!touch) palette.Muted else if (dark) palette.Muted else Color(0xff536276)
    val blue = if (!touch) palette.Accent else if (dark) Color(0xff91bdff) else Color(0xff1656af)
    val green = if (!touch) palette.Profit else if (dark) Color(0xff6ed8bf) else Color(0xff006c58)
    val red = if (!touch) palette.Loss else if (dark) Color(0xffff939d) else Color(0xffb12b40)
}

private fun Modifier.panel(fill: Color, radius: Int = 12, edge: Color? = null, stroke: Int = 1): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return clip(shape).background(fill).then(if (edge == null) Modifier else Modifier.border(stroke.dp, edge, shape))
}

@Composable
private fun ticketFont(designSize: Int): Int {
    if (LocalTouchTicket.current) return designSize
    val ui = LocalDesktopUi.current
    return when {
        designSize >= 25 -> ui.numberSp + 2
        designSize >= 19 -> ui.numberSp
        else -> ui.bodySp
    }
}

@Composable
private fun Label(text: String, size: Int, color: Color, modifier: Modifier = Modifier, bold: Boolean = false) {
    if (LocalTouchTicket.current && LocalDensity.current.fontScale > 1f) {
        androidx.compose.material3.Text(LocalLanguage.current.render(text), modifier, color = color,
            autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = size.sp),
            lineHeight = 1.15.em, letterSpacing = 0.sp, maxLines = 1, softWrap = false,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, overflow = TextOverflow.Ellipsis)
        return
    }
    val font = ticketFont(size)
    Text(text, modifier, color = color, fontSize = font.sp, lineHeight = (font + 4).sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = 0.sp)
}

@Composable
private fun TicketPaint.number(value: String, tag: String, enabled: Boolean, modifier: Modifier, size: Int = 19,
    align: TextAlign = TextAlign.Center, bold: Boolean = true, change: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val viewport = LocalTicketViewport.current
    val trackInput = if (viewport.isSpecified) {
        val reveal = remember { BringIntoViewRequester() }
        // Switching from an inner scroller to a whole-card scroller does not change focus.
        // Bring the active field into the newly measured viewport when the IME resizes it.
        LaunchedEffect(focused, viewport) {
            if (focused) {
                withFrameNanos { }
                reveal.bringIntoView()
            }
        }
        Modifier.bringIntoViewRequester(reveal)
    } else Modifier
    BasicTextField(value, change, modifier.testTag(tag).then(trackInput).onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(1.dp, blue, RoundedCornerShape(7.dp)) else Modifier),
        enabled = enabled, singleLine = true,
        keyboardOptions = if (LocalTouchTicket.current)
            KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done)
        else KeyboardOptions.Default,
        textStyle = TextStyle(color = ink, fontSize = ticketFont(size).sp, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, textAlign = align),
        cursorBrush = SolidColor(blue), decorationBox = { inner ->
            Box(Modifier.fillMaxSize().padding(horizontal = 4.dp), contentAlignment = when (align) {
                TextAlign.End -> Alignment.CenterEnd
                TextAlign.Center -> Alignment.Center
                else -> Alignment.CenterStart
            }) {
                if (value.isEmpty() && !focused) Label("—", size, grey, Modifier.align(Alignment.Center))
                inner()
            }
        })
}

@Composable
private fun RowScope.segment(p: TicketPaint, text: String, selected: Boolean, tag: String, enabled: Boolean, click: () -> Unit) {
    Box(Modifier.weight(1f).fillMaxHeight().then(if (selected) Modifier.shadow(3.dp, RoundedCornerShape(9.dp))
        .background(p.paper) else Modifier.clip(RoundedCornerShape(9.dp)))
        .testTag(tag).selectable(selected, enabled = enabled, role = Role.Tab, onClick = click),
        contentAlignment = Alignment.Center) {
        Label(text,18,if (selected) p.blue else p.grey,bold = selected)
    }
}

private fun currencyMark(code: String) = when (code) {
    "USD" -> "$"
    "EUR" -> "€"
    "GBP" -> "£"
    "JPY", "CNY" -> "¥"
    else -> "$code "
}

@Composable
private fun TicketPaint.sizing(editor: TicketEditor, spec: Instrument, draft: OrderDraft, change: (OrderDraft) -> Unit,
    cap: QuantityCapacityState, busy: Boolean, order: OrderRequest?, quote: Quote?) {
    val terms = editor.terms
    val risk = terms.risk != null
    val sizing = risk && cap.reducible == null
    val currency = currencyMark(editor.account.currency)
    val separateMode = if (touch) LocalDensity.current.fontScale > 1.15f else narrow
    val modeWidth = if (touch) { if (separateMode) 176.dp else 132.dp } else 116.dp
    @Composable fun mode() {
        Row(Modifier.width(modeWidth).height(if (touch) 48.dp else field).panel(fill).padding(4.dp)) {
            segment(this@sizing,"手数",!risk,"ticket-mode-size",!busy) { editor.switch(false, spec, draft, order, change) }
            segment(this@sizing,"风险",risk,"ticket-mode-risk",!busy) { editor.switch(true, spec, draft, order, change) }
        }
    }
    if (separateMode) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            if (!touch) Label(reviewText("手数方式", "Sizing"), 16, grey, Modifier.weight(1f))
            mode()
        }
        Spacer(Modifier.height(6.dp))
    }
    Row(Modifier.fillMaxWidth().height(if (touch) 62.dp else field + 8.dp).panel(paper, if (touch) 14 else 10, line)
        .padding(start = if (touch) 14.dp else inset, end = if (touch) 8.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (sizing) {
            Label("单笔风险",18,grey)
            Label(currency,21,ink,Modifier.padding(start = 6.dp))
            number(terms.risk.orEmpty(),"ticket-risk",!busy,Modifier.weight(1f).height(44.dp),24,TextAlign.Start) {
                editor.terms = editor.terms.copy(risk = it)
            }
        } else {
            Label(if (cap.reducible == null) "手数" else "减仓数量",18,grey)
            for (up in listOf(false,true)) {
                val limit = listOfNotNull(cap.pickerMaximum,cap.reducible,spec.maxLotsHundredths).minOrNull()
                val next = draft.steppedQuantity(spec,up,limit)
                Box(Modifier.size(if (touch) 41.dp else 29.dp).clip(RoundedCornerShape(8.dp))
                    .testTag(if (up) "quantity-increase" else "quantity-decrease")
                    .clickable(enabled = !busy && next != null) { next?.let { change(draft.copy(quantity = it)) } },
                    contentAlignment = Alignment.Center) { Label(if (up) "+" else "−",21,if (next == null) grey else blue) }
                if (!up) number(draft.quantity,"order-quantity",!busy,Modifier.weight(1f).height(46.dp),23) {
                    change(draft.copy(quantity = it))
                }
            }
        }
        if (!separateMode) mode()
    }
    Spacer(Modifier.height(if (touch) 11.dp else gap / 2))
    if (sizing) {
        presets(editor,busy,currency)
        Spacer(Modifier.height(10.dp))
        RiskLimitField(editor, spec, cap, busy, order, quote, compact = !touch)
    } else {
        val sizes = if (spec.quantityDecimals == 0) listOf(100L,200L,300L,500L,1000L) else listOf(1L,5L,10L,50L,100L)
        val choices = sizes.filter { it in spec.minLotsHundredths..spec.maxLotsHundredths && spec.lotStepHundredths > 0 && it % spec.lotStepHundredths == 0L }
        Row(Modifier.height(if (touch) 58.dp else presetHeight).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            for (n in choices) {
                val selected = spec.parseQuantity(draft.quantity) == n
                val enabled = !busy && n <= (cap.pickerMaximum ?: Long.MAX_VALUE) && n <= (cap.reducible ?: Long.MAX_VALUE)
                Box(Modifier.weight(1f).fillMaxHeight().panel(if (selected) blue.copy(alpha = .09f) else paper,21,if (selected) blue else line)
                    .testTag("order-quantity-preset-$n").selectable(selected,enabled) { change(draft.copy(quantity = spec.formatQuantity(n))) },
                    contentAlignment = Alignment.Center) {
                    Label(spec.formatQuantity(n),16,if (!enabled) grey else if (selected) blue else ink,bold = selected)
                }
            }
        }
    }
}

@Composable
private fun TicketPaint.presets(editor: TicketEditor, busy: Boolean, currency: String) {
    val repo = editor.presets
    val state by repo.state.collectAsState()
    val values = state[editor.id] ?: listOf("50","100","250","500")
    var editing by remember(editor) { mutableStateOf<List<String>?>(null) }
    var saving by remember(editor) { mutableStateOf(false) }
    var failed by remember(editor) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().height(if (touch) 40.dp else presetHeight),horizontalArrangement = Arrangement.spacedBy(if (touch) 7.dp else 4.dp)) {
        values.forEachIndexed { index, amount ->
            val selected = riskAmount(editor.terms.risk.orEmpty()) == riskAmount(amount)
            Box(Modifier.weight(1f).fillMaxHeight().panel(if (selected) blue.copy(alpha = .09f) else paper,21,if (selected) blue else line)
                .testTag("risk-preset-$index").selectable(selected,!busy) { editor.terms = editor.terms.copy(risk = amount) },
                contentAlignment = Alignment.Center) {
                Label(currency + amount,if (amount.length > 7) 13 else 16,if (selected) blue else ink,bold = selected)
            }
        }
        Box(Modifier.width(if (touch) 43.dp else 29.dp).fillMaxHeight().panel(if (editing == null) fill else blue.copy(alpha = .09f),8)
            .testTag("risk-presets-edit").clickable(enabled = !busy && !saving) {
                editing = if (editing == null) values else null
                failed = false
            },contentAlignment = Alignment.Center) {
            Icon(AppIcons.Tune,"编辑风险档位",Modifier.size(21.dp),tint = blue)
        }
    }
    editing?.let { input ->
        val valid = input.mapNotNull(::riskAmount).distinct().size == 4
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().panel(fill).padding(horizontal = 12.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth().height(25.dp),verticalAlignment = Alignment.CenterVertically) {
                Label("风险快捷档位",17,ink,Modifier.weight(1f),true)
                Label("当前子账户 · ${editor.account.currency}",15,grey)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.height(if (touch) 44.dp else field), horizontalArrangement = Arrangement.spacedBy(if (touch) 7.dp else 4.dp)) {
                input.forEachIndexed { index, amount ->
                    Row(Modifier.weight(1f).fillMaxHeight().panel(paper,9,line).padding(start = if (touch) 9.dp else 2.dp,end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Label(currency,16,grey)
                        number(amount,"risk-level-$index",!busy && !saving,Modifier.weight(1f).fillMaxHeight(),if (amount.length > 6) 15 else 19) { next ->
                            editing = input.toMutableList().apply { set(index,next) }
                            failed = false
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.height(40.dp),verticalAlignment = Alignment.CenterVertically) {
                Label(when { failed -> "保存失败，请重试"; !valid -> "请输入四个不同的正数"; else -> "仅修改快捷档位" },
                    15,if (valid && !failed) grey else red,Modifier.weight(1f))
                Box(Modifier.width(if (touch) 76.dp else 48.dp).fillMaxHeight().clickable(enabled = !saving) { editing = null },contentAlignment = Alignment.Center) {
                    Label("取消",16,ink)
                }
                val enabled = !saving && valid && !busy
                Box(Modifier.width(if (touch) 90.dp else 72.dp).fillMaxHeight().panel(if (enabled) (if (touch) Color(0xff1657b4) else TradingColors.Brand) else grey,10)
                    .testTag("risk-presets-save").clickable(enabled = enabled) {
                        saving = true
                        scope.launch {
                            failed = !repo.save(editor.id,input)
                            saving = false
                            if (!failed) editing = null
                        }
                    },contentAlignment = Alignment.Center) { Label("保存档位",16,if (touch) Color.White else TradingColors.OnBrand) }
            }
        }
    }
}

@Composable
private fun TicketPaint.leg(stop: Boolean, editor: TicketEditor, spec: Instrument, draft: OrderDraft,
    change: (OrderDraft) -> Unit, quote: Quote?, entry: Long?, price: Long?, busy: Boolean, modifier: Modifier) {
    val terms = editor.terms
    val unit = if (stop) terms.sl else terms.tp
    val required = stop && terms.risk != null
    val active = required || unit != TicketUnit.PRICE || if (stop) draft.stopLossEnabled else draft.takeProfitEnabled
    val tag = if (stop) "order-sl" else "order-tp"
    val value = if (unit == TicketUnit.PRICE) (if (stop) draft.stopLoss else draft.takeProfit)
        else if (stop) terms.stop else terms.target
    var menu by remember(editor) { mutableStateOf(false) }
    fun set(next: TicketUnit, text: String) {
        editor.terms = if (stop) editor.terms.copy(sl = next, stop = text) else editor.terms.copy(tp = next, target = text)
    }
    fun update(text: String) {
        if (unit == TicketUnit.PRICE) change(draft.withProtectionPrice(stop,text)) else set(unit,text)
    }
    fun toggle(on: Boolean) {
        change(draft.withProtectionEnabled(spec,quote,stop,on))
        set(TicketUnit.PRICE,"")
    }
    fun name(choice: TicketUnit) = if (choice == TicketUnit.TICKS) "跳 (Ticks)" else choice.label
    val legHeader = if (touch) 55.dp else field
    val legInput = if (touch) 56.dp else field
    Column(modifier.height(if (touch) 154.dp else legHeader + legInput + 28.dp)
        .panel(paper, if (touch) 14 else 10, line).padding(horizontal = if (touch) 12.dp else inset)) {
        Row(Modifier.fillMaxWidth().height(legHeader),verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).fillMaxHeight().testTag("$tag-enabled")
                .toggleable(active, enabled = !busy && !required, role = Role.Switch) { toggle(it) },
                contentAlignment = Alignment.CenterStart) { Label(if (touch) { if (stop) "止损" else "止盈" }
                    else if (stop) reviewText("止损", "SL") else reviewText("止盈", "TP"),18,ink) }
            Box {
                Row(Modifier.height(if (touch) 44.dp else legHeader).testTag("$tag-unit").clickable(enabled = !busy) { menu = true },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (touch) 8.dp else 2.dp)) {
                    val unitName = when {
                        touch -> name(unit)
                        unit == TicketUnit.TICKS -> reviewText("跳", "Ticks")
                        unit == TicketUnit.R -> "R"
                        else -> name(unit)
                    }
                    Label(unitName,16,if (active) blue else grey)
                    Icon(AppIcons.ExpandMore,null,Modifier.size(if (touch) 22.dp else 15.dp),tint = grey)
                }
                WorkspaceDropdown(menu, { menu = false },shape = RoundedCornerShape(12.dp),containerColor = paper) {
                    if (!required) WorkspaceMenuItem({ Label("关闭",16,grey) }, {
                        menu = false; toggle(false)
                    }, Modifier.testTag("$tag-OFF"), enabled = !busy, checked = !active)
                    TicketUnit.entries.filterNot { stop && (it == TicketUnit.R || required && it == TicketUnit.CASH) }.forEach { next ->
                        WorkspaceMenuItem({ Label(name(next),16,if (active && next == unit) blue else ink) }, {
                            menu = false
                            if (unit != next || !active) {
                                change(draft.withProtectionPrice(stop,""))
                                set(next,if (next == TicketUnit.R) "2" else "")
                            }
                        },Modifier.testTag("$tag-${next.name}"), enabled = !busy, checked = active && next == unit)
                    }
                }
            }
        }
        if (!active) {
            Box(Modifier.fillMaxWidth().height(if (touch) 40.dp else legInput).panel(fill,10).clickable(enabled = !busy) {
                change(draft.withProtectionPrice(stop, ""))
            },
                contentAlignment = Alignment.Center) { Label(if (stop) "＋ 添加止损" else "＋ 添加止盈",16,grey) }
        } else {
            Row(Modifier.height(legInput).fillMaxWidth().panel(fill,10),verticalAlignment = Alignment.CenterVertically) {
                val ticks = unit == TicketUnit.TICKS
                val n = value.toLongOrNull() ?: 0L
                if (ticks) stepButton(false,!busy && n > 1,tag) { update((n - 1).toString()) }
                if (unit == TicketUnit.CASH) Label(currencyMark(spec.currency),18,grey,Modifier.padding(start = if (touch) 13.dp else 5.dp))
                number(value,if (required && unit == TicketUnit.PRICE) "order-risk-sizing-sl" else tag,
                    !busy,Modifier.weight(1f).fillMaxHeight(),20) { update(it) }
                if (ticks) stepButton(true,!busy && n in 0 until Long.MAX_VALUE,tag) { update((n + 1).toString()) }
                if (unit == TicketUnit.R) Label("R",16,grey,Modifier.padding(end = 12.dp))
                if (touch && unit == TicketUnit.CASH) Spacer(Modifier.width(21.dp))
            }
            val distance = if (price != null && entry != null && spec.tickSize > 0) abs(price - entry) / spec.tickSize else null
            val description = if (stop && value.isBlank() && !required && terms.tp != TicketUnit.R) "不带止损"
            else if (price == null) "—" else when {
                unit == TicketUnit.TICKS || distance == null -> spec.formatPrice(price)
                unit == TicketUnit.PRICE -> "$distance 跳"
                else -> "$distance 跳 · ${spec.formatPrice(price)}"
            }
            Box(Modifier.fillMaxWidth().height(if (touch) 31.dp else 26.dp),contentAlignment = Alignment.Center) {
                Label(description,15,if (touch || price == null) grey else if (stop) red else green)
            }
        }
    }
}

@Composable
private fun TicketPaint.stepButton(up: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Box(Modifier.size(if (touch) 54.dp else 24.dp).testTag(tag + if (up) "-plus" else "-minus")
        .clickable(enabled = enabled, onClick = onClick),contentAlignment = Alignment.Center) {
        Label(if (up) "+" else "−",22,if (enabled) blue else grey)
    }
}

@Composable
private fun TicketPaint.summary(spec: Instrument, request: OrderRequest?, entry: Long?, risk: Boolean, modifier: Modifier) {
    val lots = request?.lotsHundredths
    fun pnl(price: Long?): String {
        if (price == null || entry == null || request == null) return "—"
        val n = runCatching { grossPnl(spec,request.side,request.lotsHundredths,entry,price) }.getOrNull() ?: return "—"
        return (if (n < 0) "−" else "+") + currencyMark(spec.currency) + money(n).removePrefix("-").removeSuffix(".00")
    }
    Column(modifier) {
        HorizontalDivider(color = line)
        if (!touch) {
            Row(Modifier.fillMaxWidth().padding(top = gap / 2), verticalAlignment = Alignment.CenterVertically) {
                Label(reviewText("订单预估", "Order estimate"),18,ink,Modifier.weight(1f),true)
                val stop = request?.stopLoss != null
                val target = request?.takeProfit != null
                val status = when {
                    stop && target -> reviewText("含止损、止盈", "SL and TP")
                    stop -> reviewText("含止损", "SL only")
                    target -> reviewText("仅止盈", "TP only")
                    else -> null
                }
                if (status != null) Label(status,15,if (stop) green else grey)
            }
        }
        Spacer(Modifier.height(if (touch) 10.dp else 4.dp))
        Row(Modifier.height(if (touch) 28.dp else 23.dp),verticalAlignment = Alignment.CenterVertically) {
            Label(if (risk) "自动手数" else "下单手数",18,ink,Modifier.weight(1f))
            Label((lots?.let(spec::formatQuantity) ?: "—") + " " + spec.quantityUnit,18,ink,
                Modifier.testTag(if (risk) "order-risk-sized-quantity" else "order-summary"),true)
        }
        Row(Modifier.height(if (touch) 30.dp else 23.dp),verticalAlignment = Alignment.CenterVertically) {
            Label(if (touch) "预估盈亏" else reviewText("预估盈亏", "Gross P&L"),15,grey,Modifier.weight(1f))
            Label(pnl(request?.stopLoss),18,red)
            Spacer(Modifier.width(17.dp))
            Label(pnl(request?.takeProfit),18,green)
        }
        if (!touch) Label(reviewText("未计费用及滑点", "Excludes fees and slippage"),15,grey)
        Spacer(Modifier.height(if (touch) 10.dp else 4.dp))
        HorizontalDivider(color = line)
    }
}

@Composable
private fun TicketPaint.desktopHeader(
    editor: TicketEditor, spec: Instrument, env: BrokerEnvironment, close: (() -> Unit)?,
    accountName: String?, platform: String?,
) {
    val name = accountName?.takeIf { it.isNotBlank() } ?: editor.account.name
    val id = editor.account.id
    val environment = when {
        editor.replay -> reviewText("回放模拟账户", "Replay account")
        env.live -> reviewText("实盘", "Live")
        env == BrokerEnvironment.LOCAL_DEMO -> reviewText("模拟预览", "Demo preview")
        else -> reviewText("模拟", "Demo")
    }
    val copy = LocalTicketCopyLabel.current?.takeUnless { editor.replay }
    var info by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(32.dp).then(LocalTicketHandle.current),
        verticalAlignment = Alignment.CenterVertically) {
        Label("新建订单", 21, ink, Modifier.weight(1f).semantics { heading() }, bold = true)
        HelpShortcut("08-03", "help-order", 30.dp, "下单方式帮助")
        if (close != null) Box(Modifier.size(30.dp).testTag(LocalDesktopTicketCloseTag.current)
            .clickable(onClick = close), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Close, reviewText("收起下单面板", "Close order ticket"), Modifier.size(17.dp), tint = grey)
        }
    }
    Box {
        Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).testTag("order-platform")
            .clickable { info = true }, verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Label(environment, 15, if (env.live) red else blue,
                Modifier.panel(if (env.live) red.copy(alpha = .1f) else TradingColors.Selection, 5)
                    .padding(horizontal = 5.dp, vertical = 2.dp))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Label(name, 18, ink, Modifier.weight(1f, fill = false).testTag("order-account-name"), bold = true)
                if (!editor.replay && id.isNotBlank() && !name.endsWith(id))
                    Label(" · " + id.takeLast(4), 15, grey)
            }
            if (platform != null && env.remote) Label(platform, 15, grey, Modifier.widthIn(max = if (narrow) 54.dp else 96.dp))
            Icon(AppIcons.ExpandMore, null, Modifier.size(15.dp), tint = grey)
        }
        WorkspaceDropdown(info, { info = false }, containerColor = paper) {
            for (value in listOfNotNull(platform, name, id.takeUnless { editor.replay }, env.label).distinct()) {
                Text(value, Modifier.padding(horizontal = 14.dp, vertical = 6.dp), color = ink, fontSize = ticketFont(16).sp)
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 26.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(spec.executionLabel, 19, if (spec.executionSymbol == null) red else ink,
            Modifier.weight(1f, fill = false).testTag("order-execution-contract"), bold = true)
        if (spec.isContinuous) Label(spec.symbol, 15, grey)
        Label(spec.currency, 15, grey)
    }
    if (copy != null) Text(copy, Modifier.testTag("order-copy-status").padding(vertical = 2.dp),
        color = blue, fontSize = ticketFont(15).sp, lineHeight = 1.3.em, fontWeight = FontWeight.Medium)
}

@Composable
private fun TicketPaint.tabletHeader(spec: Instrument, env: BrokerEnvironment, close: (() -> Unit)?, accountName: String?, platform: String?) {
    var info by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(56.dp),verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("新建订单",21,ink,Modifier.semantics { heading() },bold = true)
                HelpShortcut("08-03", "help-order", 30.dp, "下单方式帮助")
            }
            Label(listOfNotNull(spec.symbol,spec.executionSymbol?.takeIf { it != spec.symbol },spec.currency).joinToString("   ·   "),15,grey)
        }
        Box {
            val name = when {
                env.live -> env.label
                env == BrokerEnvironment.LOCAL_DEMO -> if (LocalTicketEditor.current?.replay == true) "回放模拟账户" else "模拟预览"
                else -> platform ?: env.label
            }
            Box(Modifier.widthIn(max = 150.dp).height(46.dp).panel(if (env.live) red.copy(alpha = .12f) else fill,7)
                .testTag("order-platform").clickable { info = true }.padding(horizontal = 10.dp),contentAlignment = Alignment.Center) {
                Label(name,15,if (env.live) red else grey)
            }
            WorkspaceDropdown(info,{ info = false },containerColor = paper) {
                for (text in listOfNotNull(platform,accountName,env.label).distinct()) {
                    Label(text,16,ink,Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        }
        if (close != null) Box(Modifier.size(56.dp).testTag(LocalDesktopTicketCloseTag.current).clickable(onClick = close),contentAlignment = Alignment.Center) {
            Icon(AppIcons.Close,"关闭悬浮下单窗",Modifier.size(23.dp),tint = grey)
        }
    }
}

@Composable
private fun TicketPaint.quotes(spec: Instrument, quote: Quote?, draft: OrderDraft, change: (OrderDraft) -> Unit, busy: Boolean) {
    Row(Modifier.height(if (touch) 79.dp else field + 22.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (touch) 11.dp else gap / 2)) {
        for (side in listOf(Side.SELL,Side.BUY)) {
            val selected = side == draft.side
            val buy = side == Side.BUY
            val color = if (buy) green else red
            Column(Modifier.weight(1f).fillMaxHeight().panel(if (selected) color.copy(alpha = .07f) else paper,13,
                if (selected) color else line,if (selected) 2 else 1).testTag("order-side-${side.name}")
                .selectable(selected,!busy) { change(draft.withSide(side,spec,quote)) }
                .padding(horizontal = if (touch) 14.dp else inset),verticalArrangement = Arrangement.Center) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Label(side.label(),18,color,Modifier.weight(1f))
                    Label(if (buy) "ASK" else "BID",15,grey)
                }
                Spacer(Modifier.height(4.dp))
                Label(quote?.let { spec.formatPrice(if (buy) it.ask else it.bid) } ?: "—",25,ink,bold = true)
            }
        }
    }
}

/** In-window panel. The workspace owns the order draft, price conversion, review and submission. */
@Composable
internal fun DesktopTicket(
    editor: TicketEditor, spec: Instrument, quote: Quote?, capabilities: BrokerCapabilities, draft: OrderDraft,
    change: (OrderDraft) -> Unit, preview: OrderPreview?, busy: Boolean, submit: () -> Unit, modifier: Modifier,
    env: BrokerEnvironment, cap: QuantityCapacityState, refresh: (() -> Unit)?, skip: Boolean,
    close: (() -> Unit)?, order: OrderRequest?, accountName: String?, platform: String?, market: MarketSessionState?,
    chartControl: TicketChartControl? = null,
    riskBlocked: Boolean = false,
) {
    cap.panels?.let { panels ->
        DisposableEffect(panels) { panels.count++; onDispose { panels.count-- } }
    }
    val focus = LocalFocusManager.current
    val (error,closed,extra) = orderMessages(spec,quote,preview,market)
    val risk = editor.terms.risk != null && cap.reducible == null
    val entry = preview?.entryPrice ?: order?.entryPrice ?: if (draft.kind == OrderKind.MARKET)
        (if (draft.side == Side.BUY) quote?.ask else quote?.bid) else spec.parsePrice(draft.entry)
    var details by remember(editor) { mutableStateOf(false) }
    val currentControl by rememberUpdatedState(chartControl?.takeUnless { busy })
    // Reopen manually hidden chart lines on a click, without consuming scroll or form gestures.
    val activatePreview = if (chartControl == null) Modifier else Modifier.pointerInput(editor, spec) {
        awaitPointerEventScope {
            var down: androidx.compose.ui.geometry.Offset? = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val point = event.changes.firstOrNull()?.position ?: continue
                when (event.type) {
                    PointerEventType.Press -> down = point.takeIf { currentControl?.visible == false }
                    PointerEventType.Move -> if (down?.let { (it - point).getDistance() > viewConfiguration.touchSlop } == true) down = null
                    PointerEventType.Release -> {
                        if (down != null && currentControl?.visible == false) currentControl?.display(true)
                        down = null
                    }
                }
            }
        }
    }
    BoxWithConstraints(modifier.testTag("desktop-order")) {
        val density = LocalDensity.current
        val touch = LocalTouchTicket.current
        val ui = LocalDesktopUi.current
        // A desktop resize changes the arrangement, never the density of the editor.
        val scale = if (touch) (maxWidth.value / 432f).coerceIn(.72f, 1f) else 1f
        val narrow = !touch && maxWidth < (if (LocalLanguage.current == UiLanguage.ENGLISH) 390.dp else 328.dp)
        val compactHeight = !touch && maxHeight < 520.dp
        val paint = TicketPaint(TradingColors, touch, narrow, ui.fieldDp.dp, ui.gapDp.dp)
        val inset = if (touch) 13.dp else if (narrow) 8.dp else paint.gap
        val fixedSummary = !touch && maxHeight >= 690.dp
        // The available height already excludes system bars and the IME. Keep the draft
        // in the same composition while it changes so typing does not clear field focus.
        val short = touch && maxHeight < 400.dp * scale
        // On a compact tablet the design units can overstate how much physical
        // space remains above the keyboard. Keep every footer row reachable.
        val tabletTicket = touch && LocalTabletWorkspace.current
        val scrollCard = touch && (maxHeight < 260.dp * scale ||
            (tabletTicket && with(density) { maxHeight.toPx() } < with(tabletPanelHost()) { 200.dp.toPx() }))
        val base = LocalViewConfiguration.current
        val view = remember(base, touch, scale, tabletTicket) {
            if (!touch) base else object : ViewConfiguration by base {
                override val minimumTouchTargetSize = if (tabletTicket) DpSize(
                    maxOf(base.minimumTouchTargetSize.width, 48.dp) / scale,
                    maxOf(base.minimumTouchTargetSize.height, 48.dp) / scale,
                ) else DpSize(48.dp / scale, 48.dp / scale)
            }
        }
        CompositionLocalProvider(LocalViewConfiguration provides view,
            LocalTicketViewport provides if (touch) maxHeight else Dp.Unspecified,
            LocalDensity provides if (touch) Density(density.density * scale, density.fontScale) else density) {
            with(paint) {
                // On short screens allow the capacity details to scroll with the inputs.
                // Only when even the fixed controls would crowd out the editor do we scroll
                // the entire card. Never put an unbounded scroll inside another vertical scroll.
                val cardScroll = rememberScrollState()
                val fieldsScroll = rememberScrollState()
                Column(Modifier.fillMaxWidth().background(paper)
                    .then(if (scrollCard) Modifier.verticalScroll(cardScroll) else Modifier)
                    .padding(horizontal = inset,
                        vertical = if (short || compactHeight) 4.dp else if (touch) 10.dp else gap)) {
                    @Composable fun capacityRow() {
                        val checked = cap.checkedMaximum
                        val maximum = checked ?: cap.maximum
                        val maximumLabel = when {
                            cap.localMaximum != null -> "本地估算"
                            checked == null && maximum != null -> "历史参考"
                            env == BrokerEnvironment.LOCAL_DEMO -> "模拟上限"
                            else -> "当前最多"
                        }
                        Row(Modifier.fillMaxWidth().height(if (touch) 43.dp else maxOf(32.dp,field)),verticalAlignment = Alignment.CenterVertically) {
                            if (risk && env.remote && maximum != null && cap.localMaximum == null && !narrow) Label("券商",15,grey,Modifier.padding(end = 4.dp))
                            if (risk && maximum == null) Spacer(Modifier.weight(1f))
                            else Label("$maximumLabel ${maximum?.let(spec::formatQuantity) ?: "—"} ${spec.quantityUnit}",15,grey,
                                Modifier.weight(1f).testTag("capacity-confirm-status"))
                            if (refresh != null && cap.reducible == null) {
                                Label(if (cap.loading) "计算中…" else "刷新",15,blue,Modifier.testTag(if (risk) "capacity-confirm" else "capacity-refresh")
                                    .clickable(enabled = !busy && cap.available && !cap.loading,onClick = refresh).padding(8.dp))
                            }
                            if (!editor.replay) Label(when {
                                touch -> if (details) "收起合约信息" else "未计费用及滑点"
                                details -> reviewText("收起", "Less")
                                else -> reviewText("查看费用", "Fees")
                            },15,if (touch) grey else blue,
                                Modifier.testTag("order-estimates-toggle").clickable { details = !details }.padding(vertical = 7.dp))
                        }
                    }
                    if (touch && LocalTicketHandle.current !== Modifier) {
                        Box(Modifier.fillMaxWidth().height(if (short) 30.dp else 40.dp).then(LocalTicketHandle.current), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(40.dp, 4.dp).background(grey.copy(alpha = .5f), RoundedCornerShape(3.dp)))
                        }
                    }
                    if (touch) tabletHeader(spec,env,close,accountName,platform)
                    else if (!compactHeight) desktopHeader(editor, spec, env, close, accountName, platform)
                    if (!compactHeight) Spacer(Modifier.height(if (short) 4.dp else if (touch) 12.dp else gap / 2))
                    val fields = if (scrollCard) Modifier else Modifier.weight(1f, fill = !touch).verticalScroll(fieldsScroll)
                    Column(fields.fillMaxWidth().then(activatePreview).testTag("order-fields")) {
                        if (compactHeight) {
                            desktopHeader(editor, spec, env, close, accountName, platform)
                            Spacer(Modifier.height(gap / 2))
                        }
                        Row(Modifier.height(if (touch) 62.dp else field).fillMaxWidth().panel(fill).padding(3.dp)) {
                            for (kind in OrderKind.entries.filter { it in capabilities.orderKinds }) {
                                segment(paint,kind.label(),draft.kind == kind,"order-kind-${kind.name}",!busy) {
                                    change(draft.withKind(spec,quote,kind))
                                }
                            }
                        }
                        Spacer(Modifier.height(if (touch) 12.dp else gap / 2))
                        quotes(spec,quote,draft,change,busy)
                        OrderSpread(spec, quote, market, editor.replay)
                        if (LocalSpreadDisplay.current == com.unitrading.app.SpreadDisplay.OFF) Spacer(Modifier.height(if (touch) 12.dp else gap))
                        if (draft.kind != OrderKind.MARKET) {
                            // Equal side gutters keep the price on the entire row's centerline at every scale.
                            BoxWithConstraints(Modifier.height(if (touch) 51.dp else field + 4.dp).fillMaxWidth().testTag("order-entry-row")
                                .panel(paper,12,line).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                                val gutter = minOf(maxWidth * .26f, 108.dp)
                                Label(when {
                                    draft.kind == OrderKind.LIMIT -> "限价"
                                    touch -> "突破触发价"
                                    else -> reviewText("触发价", "Stop")
                                }, 17, grey,
                                    Modifier.align(Alignment.CenterStart).widthIn(max = gutter - 4.dp))
                                number(draft.entry, "order-entry", !busy,
                                    Modifier.width(maxWidth - gutter * 2).height(41.dp), 20, TextAlign.Center) {
                                    change(draft.copy(entry = it))
                                }
                            }
                            Spacer(Modifier.height(if (touch) 11.dp else gap))
                        }
                        sizing(editor,spec,draft,change,cap,busy,order,quote)
                        Spacer(Modifier.height(if (touch) 11.dp else gap))
                        if (cap.reducible != null) {
                            Text("减仓单 · 最多 ${spec.formatQuantity(cap.reducible)} ${spec.quantityUnit}，按输入数量下单，不附加止损",
                                Modifier.testTag("order-reduction"),color = blue,fontSize = ticketFont(16).sp)
                        } else {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(if (touch) 11.dp else gap / 2)) {
                                leg(true,editor,spec,draft,change,quote,entry,order?.stopLoss,busy,Modifier.weight(1f))
                                leg(false,editor,spec,draft,change,quote,entry,order?.takeProfit,busy,Modifier.weight(1f))
                            }
                        }
                        if (touch) Spacer(Modifier.height(12.dp))
                        if (cap.reducible == null) SaveTicketSettings(editor, spec, draft, busy, accountName)
                        if (cap.reducible == null && !touch && !editor.replay && LocalChartPlatform.current == ChartPlatform.DESKTOP) {
                            TicketLibrary(editor, spec, draft, busy, accountName, change)
                        }
                        if (!fixedSummary) summary(spec,order,entry,risk,Modifier.fillMaxWidth())
                        if (details) {
                            val estimates = remember { BringIntoViewRequester() }
                            if (!touch) LaunchedEffect(estimates) {
                                withFrameNanos { }
                                estimates.bringIntoView()
                            }
                            Column(Modifier.testTag("order-estimates").bringIntoViewRequester(estimates)
                                .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                EstimateRow(if (cap.localMaximum != null) "本地估算 / 步长" else "可下单上限 / 步长",
                                    "${cap.pickerMaximum?.let(spec::formatQuantity) ?: "未知"} / ${spec.formatQuantity(spec.lotStepHundredths)} ${spec.quantityUnit}")
                                EstimateRow("预计保证金",preview?.takeIf { it.marginKnown }?.let { money(it.marginMicros) + " " + spec.currency } ?: "未知 / 服务器校验")
                                EstimateRow("双边手续费",preview?.takeIf { it.feesKnown }?.let { money(it.feesMicros) + " " + spec.currency } ?: "未知")
                                val loss = preview?.stopLossPnlMicros
                                val profit = preview?.takeProfitPnlMicros
                                EstimateRow("收益 / 风险",if (loss != null && profit != null && loss < 0 && profit > 0)
                                    formatFixed((profit.toDouble() / -loss * 100).toLong(),2) else "—")
                            }
                        }
                        RithmicRatioControl(editor, spec, draft.side, busy)
                        if (cap.sizedUnder != null && !(risk && cap.sizedUnder == ORDER_SIZE_LIMIT)) Text("受${cap.sizedUnder}限制",color = blue,fontSize = ticketFont(15).sp)
                        if (cap.onDemand && cap.reference?.status != "EMPTY") cap.reference?.message?.let {
                            Text(it,Modifier.testTag("capacity-reference"),fontSize = ticketFont(15).sp,color = grey)
                        }
                        listOfNotNull(cap.message,cap.countdown?.text()).forEach { Text(it,fontSize = ticketFont(15).sp,color = grey) }
                        preview?.warnings?.forEach { Text(it,color = grey,fontSize = ticketFont(15).sp) }
                        extra.drop(1).forEach { Text(it,color = red,fontSize = ticketFont(15).sp) }
                        if (short || compactHeight) capacityRow()
                    }
                    if (fixedSummary) summary(spec, order, entry, risk, Modifier.fillMaxWidth())
                    else if (!touch) HorizontalDivider(color = line)
                    if (closed) Text(MarketSessionState.CLOSED.label,Modifier.fillMaxWidth().testTag("order-market-closed"),
                        color = red,fontSize = ticketFont(16).sp,textAlign = TextAlign.Center)
                    if (error != null) Text(error,Modifier.fillMaxWidth().heightIn(max = if (compactHeight || short && !scrollCard) 42.dp else 76.dp)
                        .verticalScroll(rememberScrollState()).testTag("order-error"),color = red,fontSize = ticketFont(16).sp)
                    if (!short && !compactHeight) capacityRow()
                    val enabled = !riskBlocked && !busy && order != null && preview?.valid == true
                    val buy = draft.side == Side.BUY
                    val action = if (touch) { if (buy) Color(0xff006c56) else Color(0xffb12b40) }
                        else actionFill(if (buy) green else red)
                    val button = if (touch) Modifier.height(if (short) 58.dp else 66.dp)
                        else Modifier.heightIn(min = actionHeight).padding(top = if (compactHeight) 4.dp else 0.dp)
                    Box(Modifier.fillMaxWidth().then(button)
                        .panel(if (enabled) action else fill, if (touch) 12 else 8)
                        .testTag("review-order").clickable(enabled = enabled,role = Role.Button) { focus.clearFocus(); submit() },
                        contentAlignment = Alignment.Center) {
                        val lots = order?.let { spec.formatQuantity(it.lotsHundredths) } ?: "—"
                        val quantity = "$lots ${spec.quantityUnit}"
                        val label = when {
                            riskBlocked -> blockedOrderLabel()
                            busy -> "处理中…"
                            touch -> (if (skip) "" else "检查") + draft.side.label() + " $quantity"
                            else -> {
                                val language = LocalLanguage.current
                                val verb = if (skip) reviewText("立即", "Place ") else reviewText("检查", "Review ")
                                val side = language.render(draft.side.label())
                                val contract = spec.executionSymbol?.let { " · $it" }.orEmpty()
                                "$verb$side ${language.render(quantity)}$contract"
                            }
                        }
                        if (touch) Label(label, 19, if (enabled) Color.White else grey, bold = true)
                        else Text(label, Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            color = if (enabled) contentOn(action) else grey, fontSize = ui.numberSp.sp,
                            fontWeight = FontWeight.Bold, lineHeight = 1.25.em, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}
