package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.chart.dateTime
import com.unitrading.chart.ticksText

@Composable
internal fun TerminalLine(selected: Boolean, compact: Boolean, modifier: Modifier, onSelect: (() -> Unit)?,
    content: @Composable ColumnScope.() -> Unit) {
    val colors = TradingColors
    val interactions = remember { MutableInteractionSource() }
    val hover by interactions.collectIsHoveredAsState()
    val surface = when {
        selected -> colors.Selection
        hover -> colors.Raised.copy(alpha = .56f)
        else -> Color.Transparent
    }
    Column(modifier.fillMaxWidth().background(surface).drawBehind {
        if (selected) drawRect(colors.Brand, size = Size(3.dp.toPx(), size.height))
    }.hoverable(interactions).then(if (onSelect == null) Modifier else Modifier.clickable { onSelect() })
        .heightIn(min = if (compact) 38.dp else 54.dp)
        .padding(horizontal = 10.dp, vertical = if (compact) 4.dp else 7.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally, content = content)
    DividerLine(Modifier.fillMaxWidth())
}

@Composable
internal fun ContractCell(symbol: String, spec: Instrument?, modifier: Modifier,
    compact: Boolean, expanded: Boolean = false, tag: String = "", toggle: (() -> Unit)? = null,
    caption: @Composable (() -> Unit)? = null) {
    val colors = TradingColors
    // Keep the disclosure button out of the text measurement. Contract and caption
    // share the column centre, even on rows without a disclosure button.
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val inset = if (toggle == null) 0.dp else 20.dp
            TerminalValue(symbol, Modifier.fillMaxWidth().padding(horizontal = inset), bold = true)
            if (toggle != null) Icon(if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight,
                if (expanded) reviewText("收起明细", "Hide details") else reviewText("展开明细", "Show details"),
                Modifier.align(Alignment.CenterStart).size(20.dp).testTag(tag).clickable { toggle() }, tint = colors.Muted)
        }
        if (caption != null) caption()
        else if (!compact && spec != null && spec.name != symbol)
            TerminalValue(spec.name, color = colors.Muted, size = 11)
    }
}

@Composable
internal fun DirectionPill(side: Side?, position: Boolean, modifier: Modifier = Modifier) {
    val colors = TradingColors
    val tone = when (side) { Side.BUY -> colors.UpText; Side.SELL -> colors.DownText; null -> colors.Muted }
    val text = when (side) {
        Side.BUY -> if (position) reviewText("多", "Long") else reviewText("买入", "Buy")
        Side.SELL -> if (position) reviewText("空", "Short") else reviewText("卖出", "Sell")
        null -> reviewText("配对", "Pair")
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Row(Modifier.background(tone.copy(alpha = .12f), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (position && side != null) {
                Canvas(Modifier.size(9.dp)) {
                    val tip = if (side == Side.BUY) Offset(size.width, 0f) else Offset(size.width, size.height)
                    val tail = Offset(0f, size.height - tip.y)
                    val w = 1.3.dp.toPx()
                    drawLine(tone, tail, tip, w)
                    drawLine(tone, tip, Offset(size.width * .34f, tip.y), w)
                    drawLine(tone, tip, Offset(tip.x, tail.y * .65f + tip.y * .35f), w)
                }
                Spacer(Modifier.width(4.dp))
            }
            TerminalValue(text, color = tone, size = 12, bold = true)
        }
    }
}

@Composable
private fun ProtectionBadge(state: ExitState, modifier: Modifier = Modifier) {
    val palette = TradingColors
    val tone = when (state) {
        ExitState.BOTH -> palette.Profit
        ExitState.NONE -> palette.Muted
        else -> palette.Caution
    }
    val label = when (state) {
        ExitState.BOTH -> reviewText("已保护", "Protected")
        ExitState.STOP -> reviewText("仅止损", "SL only")
        ExitState.TARGET -> reviewText("仅止盈", "TP only")
        ExitState.SIZE -> reviewText("数量不符", "Size mismatch")
        ExitState.NONE -> reviewText("无保护", "No exits")
        ExitState.VERIFY -> reviewText("待核对", "Verify")
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Canvas(Modifier.size(15.dp)) {
            val w = size.width
            val path = Path().apply {
                moveTo(.5f*w, .07f*w); lineTo(.87f*w, .21f*w); lineTo(.87f*w, .45f*w)
                cubicTo(.87f*w, .66f*w, .74f*w, .83f*w, .5f*w, .94f*w)
                cubicTo(.26f*w, .83f*w, .13f*w, .66f*w, .13f*w, .45f*w)
                lineTo(.13f*w, .21f*w); close()
            }
            drawPath(path, tone, style = Stroke(1.25.dp.toPx()))
            if (state == ExitState.BOTH) {
                drawLine(tone, Offset(.31f*w, .47f*w), Offset(.45f*w, .6f*w), 1.3.dp.toPx())
                drawLine(tone, Offset(.45f*w, .6f*w), Offset(.7f*w, .34f*w), 1.3.dp.toPx())
            } else if (state != ExitState.NONE) {
                drawLine(tone, Offset(.5f*w, .3f*w), Offset(.5f*w, .52f*w), 1.4.dp.toPx())
                drawCircle(tone, 1.dp.toPx(), Offset(.5f*w, .67f*w))
            }
        }
        Spacer(Modifier.width(4.dp))
        TerminalValue(label, color = if (state == ExitState.BOTH) palette.Ink else tone, size = 12)
    }
}

@Composable
private fun PnlSpark(points: List<Long>, color: Color, modifier: Modifier) {
    Canvas(modifier.height(13.dp)) {
        if (points.isEmpty() || size.width < 6.dp.toPx()) return@Canvas
        val low = points.minOrNull()!!.toDouble()
        val high = points.maxOrNull()!!.toDouble()
        val inset = 2.dp.toPx()
        val stroke = 1.4.dp.toPx()
        val line = Path()
        val fill = Path()
        val right = size.width - inset
        var end = Offset(right, size.height / 2)
        points.forEachIndexed { i, value ->
            val x = if (points.size == 1) right else inset + (size.width - 2 * inset) * i / (points.size - 1)
            val y = if (high == low) size.height / 2 else inset + (size.height - 2 * inset) * ((high - value) / (high - low)).toFloat()
            if (i == 0) { line.moveTo(x, y); fill.moveTo(x, size.height) } else line.lineTo(x, y)
            fill.lineTo(x, y)
            end = Offset(x, y)
        }
        if (points.size > 1) {
            fill.lineTo(right, size.height); fill.close()
            drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = .22f), color.copy(alpha = .01f))))
            drawPath(line, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        drawCircle(color, inset, end)
    }
}

@Composable
internal fun TerminalHead(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 31.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, content = content)
    DividerLine()
}

@Composable
internal fun HeadCell(label: String, modifier: Modifier) {
    TerminalValue(label, modifier, TradingColors.Muted, size = 12)
}

@Composable
private fun PositionNumber(value: String, modifier: Modifier, color: Color = TradingColors.Ink,
                           size: Int = 13, bold: Boolean = false) {
    val align = if (LocalTabletTerminal.current) TextAlign.Center else TextAlign.End
    TerminalCell(value, modifier, color, size, bold, align)
}

@Composable
private fun SortCell(label: String, column: PositionSort, view: TerminalView, modifier: Modifier) {
    val selected = column == view.sort
    val tone = if (selected) TradingColors.Accent else TradingColors.Muted
    val centered = LocalTabletTerminal.current || column == PositionSort.CONTRACT
    Row(modifier.testTag("terminal-sort-${column.name}").clickable { view.order(column) }.heightIn(min = 28.dp),
        horizontalArrangement = if (centered) Arrangement.Center else Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        if (centered) Spacer(Modifier.width(11.dp))
        TerminalValue(label, Modifier.weight(1f, fill = false), tone, size = 12)
        Icon(if (selected && view.ascending) AppIcons.ExpandLess else AppIcons.ExpandMore,
            null, Modifier.size(11.dp), tint = tone.copy(alpha = if (selected) 1f else .62f))
    }
}

// Shared weights and padding keep headers aligned when the order ticket or watchlist is expanded.
private fun RowScope.field(weight: Float) = Modifier.weight(weight).padding(horizontal = 4.dp)
@Composable
private fun RowScope.positionActions() = Modifier.width(141.dp * LocalDensity.current.fontScale.coerceAtLeast(1f))

@Composable
internal fun PositionHead(view: TerminalView, width: Float, ticks: Boolean) {
    val wide = width >= 1010f
    val two = width < 810f
    val toggle = LocalToggleFloatingUnit.current
    TerminalHead {
        SortCell(reviewText("合约", "Contract"), PositionSort.CONTRACT, view, field(if (wide) 17f else 16f))
        if (wide && !LocalTabletTerminal.current && view.shows(PositionDetail.ORIGIN))
            HeadCell(reviewText("来源", "Source"), field(10f))
        HeadCell(reviewText("方向", "Side"), field(8f))
        SortCell(reviewText("数量", "Qty"), PositionSort.QUANTITY, view, field(8f))
        if (view.shows(PositionDetail.PRICES)) SortCell(if (two) reviewText("均价 / 最新", "Entry / Last") else reviewText("开仓均价", "Avg entry"),
            PositionSort.ENTRY, view, field(if (two) 15f else 11f))
        if (!two && view.shows(PositionDetail.PRICES)) SortCell(reviewText("最新价", "Last"), PositionSort.LAST, view, field(11f))
        Row(field(if (wide) 20f else if (two) 15f else 18f),
            horizontalArrangement = if (LocalTabletTerminal.current) Arrangement.Center else Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            SortCell(reviewText("浮动盈亏", "P&L"), PositionSort.PNL, view, Modifier.weight(1f, fill = false))
            if (width >= 810f) TerminalValue(if (ticks) " Ticks⌄" else " USD⌄", Modifier.testTag("terminal-unit")
                .clickable(enabled = toggle != null) { toggle?.invoke() }, TradingColors.Accent, size = 11)
        }
        if (view.shows(PositionDetail.EXITS)) {
            PositionNumber(if (two) "SL / TP" else reviewText("止损 SL", "SL"), field(if (two) 15f else 10f), TradingColors.Muted, 12)
            if (!two) PositionNumber(reviewText("止盈 TP", "TP"), field(10f), TradingColors.Muted, 12)
        }
        if (wide) HeadCell(reviewText("保护状态", "Protection"), field(12f))
        HeadCell(reviewText("操作", "Actions"), positionActions())
    }
}

@Composable
private fun PositionResult(row: PositionRow, ticks: Boolean, points: List<Long>, showSpark: Boolean, modifier: Modifier) {
    val value = if (ticks) row.ticks else row.pnl
    val color = TradingColors.pnl(value)
    Column(modifier, horizontalAlignment = if (LocalTabletTerminal.current) Alignment.CenterHorizontally else Alignment.End) {
        PositionNumber(if (ticks) ticksText(value) else value?.let { money(it, true) } ?: "—",
            Modifier.fillMaxWidth().testTag("terminal-pnl-${row.position.id}"), color, 14, bold = true)
        if (showSpark && value != null && points.isNotEmpty())
            PnlSpark(points, color, Modifier.width(78.dp))
    }
}

@Composable
private fun PositionOrigin(row: PositionRow, modifier: Modifier) {
    // A copy-enabled account can also receive external fills. The broker snapshot has no origin ID.
    TerminalValue(if (row.localDemo) reviewText("本地模拟", "Local demo") else reviewText("待核对", "Unverified"),
        modifier.testTag("terminal-origin-${row.position.id}"), if (row.localDemo) TradingColors.Muted else TradingColors.Caution, 12)
}

@Composable
internal fun TerminalPosition(row: PositionRow, selected: Boolean, view: TerminalView, width: Float, compact: Boolean,
    ticks: Boolean, points: List<Long>, caps: BrokerCapabilities, busy: Boolean, actions: TerminalActions) {
    val p = row.position
    val colors = TradingColors
    val spec = row.spec
    val wide = width >= 1010f
    val two = width < 810f
    val expanded = view.expanded == p.id
    val enabled = !busy && spec != null
    val editable = enabled && caps.modifyProtection && p.protectionEditable &&
        (caps.addPositionProtection || p.stopLoss != null || p.takeProfit != null || row.orders.isNotEmpty())
    val toggle: () -> Unit = { view.toggle(p.id); if (spec != null) actions.select(p) }
    fun price(n: Long?) = n?.let { spec?.formatPrice(it) } ?: "—"
    fun level(role: OrderRole): String {
        val count = row.orders.count { it.role == role }
        return if (count > 1) "×$count" else price(row.level(role))
    }
    val sl = level(OrderRole.STOP_LOSS)
    val tp = level(OrderRole.TAKE_PROFIT)
    val quantity = spec?.formatQuantity(p.lotsHundredths) ?: formatFixed(p.lotsHundredths, 2)
    val last = price(row.last ?: row.mark) + if (row.last == null && row.mark != null)
        (if (p.side == Side.BUY) " B" else " A") else ""
    val levelClick = Modifier.clickable(enabled = editable) { actions.protect(p) }
    val badge = Modifier.testTag("terminal-state-${p.id}").clickable { if (editable) actions.protect(p) else view.toggle(p.id) }
    val buttons: @Composable () -> Unit = {
        TerminalButton(reviewText("止盈止损", "SL / TP"), "protect-position-${p.id}", editable) { actions.protect(p) }
        Spacer(Modifier.width(6.dp))
        TerminalButton(reviewText("平仓", "Close"), "close-position-${p.id}", enabled, danger = true) { actions.close(p) }
    }
    TerminalLine(selected, compact, Modifier.testTag("position-${p.id}"), if (spec == null) null else ({ actions.select(p) })) {
        if (width >= 680f) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val caption: (@Composable () -> Unit)? = if (wide) null else ({ ProtectionBadge(row.state, badge) })
                ContractCell(p.symbol, spec, field(if (wide) 17f else 16f), compact, expanded,
                    "terminal-expand-${p.id}", toggle, caption)
                if (wide && !LocalTabletTerminal.current && view.shows(PositionDetail.ORIGIN)) PositionOrigin(row, field(10f))
                DirectionPill(p.side, true, field(8f))
                PositionNumber(quantity, field(8f).testTag("terminal-quantity-${p.id}"))
                if (view.shows(PositionDetail.PRICES)) {
                    if (two) Column(field(15f)) {
                        PositionNumber(price(p.entryPrice), Modifier.fillMaxWidth())
                        PositionNumber(last, Modifier.fillMaxWidth(), colors.Muted)
                    } else {
                        PositionNumber(price(p.entryPrice), field(11f).testTag("terminal-entry-${p.id}"))
                        PositionNumber(last, field(11f).testTag("terminal-last-${p.id}"))
                    }
                }
                PositionResult(row, ticks, points, width >= 810f && view.shows(PositionDetail.TREND),
                    field(if (wide) 20f else if (two) 15f else 18f))
                if (view.shows(PositionDetail.EXITS)) {
                    if (two) Column(field(15f).then(levelClick)) {
                        PositionNumber(sl, Modifier.fillMaxWidth(), colors.Stop)
                        PositionNumber(tp, Modifier.fillMaxWidth(), colors.Target)
                    } else {
                        PositionNumber(sl, field(10f).then(levelClick), if (sl == "—") colors.Muted else colors.Ink)
                        PositionNumber(tp, field(10f).then(levelClick), if (tp == "—") colors.Muted else colors.Ink)
                    }
                }
                if (wide) ProtectionBadge(row.state, field(12f).then(badge))
                Row(positionActions(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) { buttons() }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ContractCell(p.symbol, spec, Modifier.weight(1f), true, expanded, "terminal-expand-${p.id}", toggle)
                DirectionPill(p.side, true)
                TerminalValue(quantity)
                PositionResult(row, ticks, points, width > 430f && view.shows(PositionDetail.TREND), Modifier.weight(1.1f))
            }
            if (view.shows(PositionDetail.PRICES) || view.shows(PositionDetail.EXITS)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    if (view.shows(PositionDetail.PRICES)) {
                        TerminalValue(reviewText("均价 ", "Entry ") + price(p.entryPrice), Modifier.weight(1f), size = 12)
                        TerminalValue(reviewText("最新 ", "Last ") + last, Modifier.weight(1f), size = 12)
                    }
                    if (view.shows(PositionDetail.EXITS)) {
                        TerminalValue("SL $sl", Modifier.weight(1f).then(levelClick), colors.Stop, 12)
                        TerminalValue("TP $tp", Modifier.weight(1f).then(levelClick), colors.Target, 12)
                    }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                ProtectionBadge(row.state, badge); Spacer(Modifier.width(10.dp)); buttons()
            }
        }
        if (spec == null) TerminalNote(reviewText("缺少合约规格，交易操作不可用。", "Missing contract specifications. Actions unavailable."))
    }
    if (expanded && spec != null) PositionDetails(row, spec, busy, actions, !wide && view.shows(PositionDetail.ORIGIN))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PositionDetails(row: PositionRow, spec: Instrument, busy: Boolean, actions: TerminalActions, origin: Boolean) {
    val p = row.position
    val levels = protectionDisplay(spec, p.side, p.entryPrice)
    val colors = TradingColors
    Column(Modifier.fillMaxWidth().testTag("terminal-details-${p.id}")
        .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(7.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            TerminalValue("${spec.symbol} · #${shortId(p.id)}", bold = true)
            if (origin && !LocalTabletTerminal.current) PositionOrigin(row, Modifier)
            spec.futures?.exchange?.let { TerminalValue(it) }
            TerminalValue(reviewText("开仓 ", "Opened ") + dateTime(p.openedAtMs, true) + " UTC", size = 12)
            val mark = if (p.side == Side.BUY) reviewText("买价 B", "Bid B") else reviewText("卖价 A", "Ask A")
            TerminalValue("$mark  " + (row.mark?.let(spec::formatPrice) ?: "—"), size = 12)
            TerminalValue(ticksText(row.ticks), color = colors.pnl(row.ticks))
            TerminalValue((row.pnl?.let { money(it, true) } ?: "—") + " USD", color = colors.pnl(row.pnl), bold = true)
            TerminalValue("${spec.formatQuantity(p.lotsHundredths)} ${LocalLanguage.current.render(spec.quantityUnit)}")
            if (row.orders.isEmpty() || row.state == ExitState.VERIFY)
                TerminalValue("SL  ${levels.price(p.stopLoss)}    TP  ${levels.price(p.takeProfit)}")
        }
        actions.chooseDemoSize?.let { choose ->
            TerminalButton(reviewText("按数量平仓", "Close by size"), "choose-demo-size-${p.id}", !busy) { choose(p) }
        }
        if (row.state == ExitState.SIZE) TerminalNote(reviewText("保护单数量与当前持仓不符，请核对下方委托。", "Exit sizes differ from this position. Check the orders below."))
        if (row.state == ExitState.VERIFY) TerminalNote(reviewText("保护单关联或执行状态尚未确认。", "Exit linkage or status is unconfirmed."))
        if (!LocalTabletTerminal.current) CoverageSummary(row, spec)
        ProtectionHelp(row.state)
        if (row.orders.isNotEmpty()) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            row.orders.forEach { order ->
                val estimate = order.request.entryPrice?.let { estimatedExitPnl(spec, p, order.request.lotsHundredths, it) }
                ProtectionChip(order, spec, levels, estimate, !p.feesKnown, busy, actions.cancel, actions.edit)
            }
        }
        (listOfNotNull(p.protectionNote) + row.orders.mapNotNull { it.note }).distinct().forEach { TerminalNote(LocalLanguage.current.render(it)) }
    }
    DividerLine()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CoverageSummary(row: PositionRow, spec: Instrument) {
    val exits = row.exitCoverage()
    val id = row.position.id
    val total = row.position.lotsHundredths
    val unit = LocalLanguage.current.render(spec.quantityUnit)
    val colors = TradingColors
    FlowRow(Modifier.fillMaxWidth().background(colors.Raised, RoundedCornerShape(7.dp)).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TerminalValue(reviewText("关联保护单", "Linked exits"), bold = true)
        if (exits == null) {
            TerminalValue(reviewText("覆盖数量待核对", "Coverage unverified"), Modifier.testTag("terminal-coverage-$id"), colors.Caution)
        } else {
            val coverage = "${spec.formatQuantity(exits.paired)} / ${spec.formatQuantity(total)} $unit"
            val label = if (exits.paired == total) reviewText("已覆盖", "Covered") else reviewText("双向保护", "Both exits")
            TerminalValue("$label $coverage", Modifier.testTag("terminal-coverage-$id"),
                if (exits.paired == total) colors.Profit else colors.Caution, bold = true)
            fun level(role: OrderRole, size: Long): String {
                val price = row.level(role)?.let(spec::formatPrice) ?: "—"
                return "$price × ${spec.formatQuantity(size)} $unit"
            }
            TerminalValue("SL " + level(OrderRole.STOP_LOSS, exits.stop), Modifier.testTag("terminal-sl-coverage-$id"), colors.Stop, 12)
            TerminalValue("TP " + level(OrderRole.TAKE_PROFIT, exits.target), Modifier.testTag("terminal-tp-coverage-$id"), colors.Target, 12)
        }
    }
}
