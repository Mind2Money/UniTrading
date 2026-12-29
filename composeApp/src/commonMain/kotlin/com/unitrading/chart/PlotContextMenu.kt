package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import com.unitrading.ui.LocalPhonePanel
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import com.unitrading.ui.LocalTabletWorkspace
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import com.unitrading.ui.LocalCompactMenuDensity
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderKind
import com.unitrading.broker.Position
import com.unitrading.broker.Quote
import com.unitrading.broker.Side
import com.unitrading.ui.DividerLine
import com.unitrading.ui.AppIcons
import com.unitrading.ui.SettingsGlyph
import com.unitrading.ui.WorkspaceIcons
import com.unitrading.ui.TradingColors
import com.unitrading.ui.label
import kotlin.math.roundToInt

/** An entry order the plot's context menu offers at the clicked price. */
internal data class PlotOrder(val side: Side, val kind: OrderKind)

/**
 * A right click on the plot away from every order line and drawing: where the menu opens, the [price] under the pointer
 * on the tick grid, and the [orders] offered when it opened. They stay as they were while the menu is open, so a moving
 * quote does not change the item under the pointer.
 */
internal data class PlotMenu(val at: Offset, val price: Long, val orders: List<PlotOrder>, val desktop: Boolean = false,
    val timeMs: Long? = null, val longPress: Boolean = false, val rangeBarKey: String? = null, val position: Position? = null)

internal class PlotMenuActions(
    val copyPrice: () -> Unit,
    val pasteDrawing: (() -> Unit)?,
    val openOrder: (() -> Unit)?,
    val toggleTimeLock: (() -> Unit)?,
    val timeLocked: Boolean,
    val showTable: () -> Unit,
    val showObjects: (() -> Unit)?,
    val showTemplates: (() -> Unit)?,
    val removeIndicators: (() -> Unit)?,
    val indicatorCount: Int,
    val removeDrawings: (() -> Unit)?,
    val drawingCount: Int,
    val settings: (() -> Unit)?,
)

/** Freeze the menu at open time. A feed without a trade price uses the chart's bid line.
 * Long-press keeps both directions. Stop eligibility always uses the actual spread. */
internal fun plotOrders(price: Long, quote: Quote?, kinds: Set<OrderKind>, desktop: Boolean = true): List<PlotOrder> {
    quote ?: return emptyList()
    val reference = quote.lastTrade ?: quote.bid
    return listOfNotNull(
        PlotOrder(Side.BUY, OrderKind.MARKET),
        PlotOrder(Side.SELL, OrderKind.MARKET),
        PlotOrder(Side.BUY, OrderKind.LIMIT).takeIf { !desktop || price < reference },
        PlotOrder(Side.SELL, OrderKind.LIMIT).takeIf { !desktop || price > reference },
        PlotOrder(Side.BUY, OrderKind.STOP).takeIf { price > quote.ask },
        PlotOrder(Side.SELL, OrderKind.STOP).takeIf { price < quote.bid },
    ).filter { it.kind in kinds }
}

/**
 * "买入限价 1 张 @ 5505.00", or "买入市价 1 张" for a market order, which has no price of its own; the quantity is left
 * out while the order panel holds none that parses. On an account that
 * sizes its orders from a stop ([sizing]) the item only opens the order panel, where the stop sets the quantity, and
 * says so. Otherwise it names the protection the account's cash amounts add ([attached]), which no other step shows
 * when orders go out without a confirmation.
 */
internal fun plotOrderLabel(instrument: Instrument, order: PlotOrder, lotsHundredths: Long?, price: Long,
    sizing: Boolean = false, attached: String? = null): String =
    listOfNotNull("${order.side.label()}${order.kind.label()}",
        lotsHundredths?.takeUnless { sizing }?.let { "${instrument.formatQuantity(it)} ${instrument.quantityUnit}" },
        if (order.kind == OrderKind.MARKET) null else "@ ${instrument.formatPrice(price)}").joinToString(" ") + when {
            sizing -> " · 打开下单栏填写 SL"
            attached != null -> " · 开仓自动附加 $attached"
            else -> ""
        }

@Composable
private fun PlotMenuIcon(icon: ImageVector, name: String, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, phone: Boolean = false) {
    val side = name.startsWith("BUY-") || name.startsWith("SELL-")
    val iconModifier = Modifier.size(if (phone) 16.dp else 18.dp).testTag("plot-icon-$name")
    if (phone) Icon(icon, null, iconModifier, tint = tint)
    else Box(Modifier.size(26.dp).background(if (side) tint.copy(alpha = .12f) else Color.Transparent, RoundedCornerShape(7.dp)),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, iconModifier, tint = if (name == "alert") TradingColors.Accent else tint)
    }
}

@Composable
internal fun BreakEvenMenuItem(modifier: Modifier, phone: Boolean, compact: Boolean, onClick: () -> Unit) {
    val typography = MaterialTheme.typography
    OrderAction(phone || compact,
        text = { Text("一键推保本", style = if (phone) typography.bodySmall else if (compact) typography.bodyMedium else typography.bodyLarge) },
        leadingIcon = { PlotMenuIcon(AppIcons.BreakEven, "break-even", phone = phone || compact) },
        modifier = modifier.testTag("move-stop-to-entry"),
        onClick = onClick,
    )
}

/**
 * A long press offers a view reset; the price-axis menu can still add a horizontal line. [lotsHundredths] is the
 * quantity an order would carry, shown in its label.
 */
@Composable
internal fun PlotContextMenu(menu: PlotMenu, instrument: Instrument, lotsHundredths: Long?, onDismiss: () -> Unit,
    onReset: () -> Unit, onLine: (() -> Unit)?, onOrder: (PlotOrder) -> Unit,
    stopRequiredForSizing: Boolean = false, attached: String? = null, desktopActions: PlotMenuActions? = null,
    phone: Boolean = false, compact: Boolean = false, moveStopToEntry: (() -> Unit)? = null, onAlert: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null, onReview: (() -> Unit)? = null,
    onReviewOne: (() -> Unit)? = null, onReviewDay: (() -> Unit)? = null) {
    val colors = TradingColors
    val extended = menu.desktop || phone || (compact && menu.longPress)
    val shortcut = menu.desktop && !phone
    val compactVisual = phone || compact
    val itemText = if (compactVisual) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge
    // Material's default menu item width is capped at 280dp. Measure every actual row, including its shortcut,
    // and explicitly size both the popup and items so long desktop labels do not wrap.
    val language = LocalLanguage.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val desktopWidth = if (!compactVisual) {
        val rows = buildList<Pair<String, String?>> {
            if (menu.longPress || (menu.desktop && desktopActions != null))
                add((if (menu.longPress) "重置视图" else "重置图表视图") to if (shortcut) "Alt + R" else null)
            if (onReviewOne != null) add(language.render("重新核对当前 K 线") to null)
            if (onReview != null) add(language.render("重新核对可见 K 线") to null)
            if (onReviewDay != null) add(language.render("重新核对当日 K 线") to null)
            if (onAlert != null) add((language.render("创建价格警报") + " · " + instrument.formatPrice(menu.price)) to null)
            if (moveStopToEntry != null) add("一键推保本" to null)
            if (!menu.desktop && !menu.longPress && onLine != null)
                add("在 ${instrument.formatPrice(menu.price)} 画水平线" to null)
            menu.orders.forEach { order ->
                add(plotOrderLabel(instrument, order, lotsHundredths, menu.price, stopRequiredForSizing, attached) to null)
            }
            if (extended && desktopActions != null) {
                if (!phone) {
                    add("以 ${instrument.formatPrice(menu.price)} 打开下单面板" to "Shift + T")
                    add("对象树" to null)
                    add("图表模板" to null)
                    add("移除 ${desktopActions.indicatorCount} 个指标" to null)
                }
                add("移除 ${desktopActions.drawingCount} 个绘图" to null)
                if (!phone && desktopActions.settings != null) add("设置" to null)
            }
        }
        val widest = rows.maxOfOrNull { (label, key) ->
            measurer.measure(language.render(label), itemText, softWrap = false).size.width +
                (key?.let { measurer.measure(it, itemText, softWrap = false).size.width } ?: 0)
        } ?: 0
        // The menu reserves a leading icon slot, shortcut slot and their padding on top of the text.
        // Keep sufficient room for the platform's minimum touch-target sizing as well.
        maxOf(340.dp, with(density) { widest.toDp() } + 120.dp)
    } else 0.dp
    val itemSize = if (phone || LocalTabletWorkspace.current) Modifier else if (compactVisual) Modifier.heightIn(min = 44.dp) else Modifier.width(desktopWidth)
    Box(Modifier.offset { IntOffset(menu.at.x.roundToInt(), menu.at.y.roundToInt()) }) {
        val frame = when {
            phone -> Modifier.widthIn(min = 200.dp, max = 280.dp).testTag("phone-plot-menu")
            compact -> Modifier.widthIn(min = 200.dp, max = 300.dp).testTag("compact-plot-menu")
            else -> Modifier.width(desktopWidth).testTag("desktop-plot-menu")
        }
        ChartOrderMenu(onDismiss, frame, compactVisual, phone) {
            if (menu.longPress || (menu.desktop && desktopActions != null)) {
                OrderAction(compactVisual, text = { Text(if (menu.longPress) "重置视图" else "重置图表视图", style = itemText) },
                    leadingIcon = { PlotMenuIcon(AppIcons.RestartAlt, "reset", phone = compactVisual) },
                    trailingIcon = if (shortcut) ({ OrderKey("Alt + R", compactVisual) }) else null,
                    onClick = { onDismiss(); onReset() }, modifier = itemSize.testTag("plot-reset"))
                if (menu.desktop) OrderDivider(compactVisual)
            }
            if (onShare != null) OrderAction(compactVisual,
                text = { Text("分享图表", style = itemText) },
                leadingIcon = { PlotMenuIcon(AppIcons.Send, "share", colors.Muted, compactVisual) },
                onClick = { onDismiss(); onShare() }, modifier = itemSize.testTag("plot-menu-share"))
            if (onReviewOne != null) OrderAction(compactVisual,
                text = { Text(language.render("重新核对当前 K 线"), style = itemText) },
                onClick = { onDismiss(); onReviewOne() }, modifier = itemSize.testTag("plot-review-one"))
            if (onReview != null) OrderAction(compactVisual,
                text = { Text(language.render("重新核对可见 K 线"), style = itemText) },
                onClick = { onDismiss(); onReview() }, modifier = itemSize.testTag("plot-review-candles"))
            if (onReviewDay != null) OrderAction(compactVisual,
                text = { Text(language.render("重新核对当日 K 线"), style = itemText) },
                onClick = { onDismiss(); onReviewDay() }, modifier = itemSize.testTag("plot-review-day"))
            if (onAlert != null) OrderAction(compactVisual,
                text = { Text(LocalLanguage.current.render("创建价格警报") + " · " + instrument.formatPrice(menu.price), style = itemText) },
                leadingIcon = { PlotMenuIcon(AppIcons.Notifications, "alert", colors.Muted, compactVisual) },
                onClick = { onDismiss(); onAlert() }, modifier = itemSize.testTag("plot-menu-alert"))
            if (!menu.desktop && !menu.longPress && onLine != null) OrderAction(compactVisual,
                text = { Text("在 ${instrument.formatPrice(menu.price)} 画水平线", style = itemText) },
                onClick = { onDismiss(); onLine() },
                modifier = itemSize.testTag("plot-menu-horizontal-line"),
            )
            if (moveStopToEntry != null) {
                if (menu.longPress) OrderDivider(compactVisual, if (phone) 1 else 4)
                BreakEvenMenuItem(itemSize, phone, compact) { onDismiss(); moveStopToEntry() }
            }
            // The reset, position action, market orders and priced orders form separate groups.
            val groups = listOf(menu.orders.filter { it.kind == OrderKind.MARKET }, menu.orders.filter { it.kind != OrderKind.MARKET })
            var above = moveStopToEntry != null || !menu.desktop && (menu.longPress || onLine != null) || !compactVisual && onAlert != null
            groups.filter { it.isNotEmpty() }.forEach { group ->
                if (above) OrderDivider(compactVisual, if (phone) 1 else 4)
                above = true
                group.forEach { order ->
                    OrderAction(compactVisual, side = order.side,
                        text = {
                            Text(plotOrderLabel(instrument, order, lotsHundredths, menu.price, stopRequiredForSizing, attached),
                                color = if (order.side == Side.BUY) colors.UpText else colors.DownText, style = itemText, maxLines = if (compactVisual && !LocalTabletWorkspace.current) 2 else Int.MAX_VALUE)
                        },
                        leadingIcon = if (extended) ({ PlotMenuIcon(if (order.side == Side.BUY) AppIcons.ExpandLess else AppIcons.ExpandMore,
                            "${order.side.name}-${order.kind.name}", if (order.side == Side.BUY) colors.UpText else colors.DownText, compactVisual) }) else null,
                        onClick = { onDismiss(); onOrder(order) },
                        modifier = itemSize.testTag("plot-menu-${order.side.name}-${order.kind.name}"),
                    )
                }
            }
            if (extended && desktopActions != null) {
                if (!phone) OrderAction(compactVisual, text = { Text("以 ${instrument.formatPrice(menu.price)} 打开下单面板", style = itemText) }, enabled = desktopActions.openOrder != null,
                    leadingIcon = { PlotMenuIcon(AppIcons.OrderEntry, "open-order", phone = compactVisual) },
                    trailingIcon = if (shortcut) ({ OrderKey("Shift + T", compactVisual) }) else null,
                    onClick = { onDismiss(); desktopActions.openOrder?.invoke() }, modifier = itemSize.testTag("plot-open-order"))
                OrderDivider(compactVisual)
                if (!phone) {
                    OrderAction(compactVisual, text = { Text("对象树", style = itemText) }, enabled = desktopActions.showObjects != null,
                        leadingIcon = { PlotMenuIcon(WorkspaceIcons.objects, "objects", phone = compactVisual) }, onClick = { onDismiss(); desktopActions.showObjects?.invoke() }, modifier = itemSize.testTag("plot-objects"))
                    OrderAction(compactVisual, text = { Text("图表模板", style = itemText) }, enabled = desktopActions.showTemplates != null,
                        leadingIcon = { PlotMenuIcon(SettingsGlyph.template, "templates", phone = compactVisual) }, onClick = { onDismiss(); desktopActions.showTemplates?.invoke() }, modifier = itemSize.testTag("plot-templates"))
                    OrderDivider(compactVisual)
                }
                if (!phone) OrderAction(compactVisual, text = { Text("移除 ${desktopActions.indicatorCount} 个指标", style = itemText) }, enabled = desktopActions.removeIndicators != null && desktopActions.indicatorCount > 0,
                    leadingIcon = { PlotMenuIcon(WorkspaceIcons.removeIndicators, "remove-indicators", phone = compactVisual) },
                    onClick = { onDismiss(); desktopActions.removeIndicators?.invoke() }, modifier = itemSize.testTag("plot-remove-indicators"))
                OrderAction(compactVisual, text = { Text("移除 ${desktopActions.drawingCount} 个绘图", style = itemText) }, enabled = desktopActions.removeDrawings != null && desktopActions.drawingCount > 0,
                    leadingIcon = { PlotMenuIcon(AppIcons.Delete, "remove-drawings", phone = compactVisual) },
                    onClick = { onDismiss(); desktopActions.removeDrawings?.invoke() }, modifier = itemSize.testTag("plot-remove-drawings"))
                desktopActions.settings?.takeUnless { phone }?.let { settings ->
                    OrderDivider(compactVisual)
                    OrderAction(compactVisual, text = { Text("设置", style = itemText) }, leadingIcon = { PlotMenuIcon(AppIcons.Settings, "settings", phone = compactVisual) },
                        onClick = { onDismiss(); settings() }, modifier = itemSize.testTag("plot-settings"))
                }

            }
        }
    }
}

/** Phone rows grow for multiline labels. Tablet and desktop retain their own density. */
@Composable
internal fun ChartOrderMenu(onDismiss: () -> Unit, modifier: Modifier, compact: Boolean, phone: Boolean = false,
    offset: DpOffset = DpOffset(0.dp, 0.dp), content: @Composable ColumnScope.() -> Unit) {
    val colors = TradingColors
    val density = if (compact) LocalCompactMenuDensity.current ?: LocalDensity.current else LocalDensity.current
    CompositionLocalProvider(LocalDensity provides density, LocalPhonePanel provides phone) {
        if (compact && !phone && LocalTabletWorkspace.current) {
            TabletChartMenu(modifier, onDismiss, rememberScrollState(), content)
            return@CompositionLocalProvider
        }
        DropdownMenu(true, onDismiss, modifier, offset = offset, shape = RoundedCornerShape(12.dp), containerColor = colors.Surface,
            border = BorderStroke(1.dp, colors.Border), tonalElevation = 0.dp, shadowElevation = 8.dp, content = content)
    }
}

@Composable
internal fun OrderAction(
    compact: Boolean, text: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier,
    leadingIcon: (@Composable () -> Unit)? = null, trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true, side: Side? = null,
) {
    if (compact && (LocalPhonePanel.current || LocalTabletWorkspace.current)) {
        // Material menu rows impose a 48 dp minimum. Keep two-line protection labels legible.
        Row(modifier.fillMaxWidth().clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .heightIn(min = 38.dp).padding(horizontal = 12.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides
                if (enabled) TradingColors.Ink else TradingColors.Muted.copy(alpha = .55f)) {
                leadingIcon?.invoke()
                Box(Modifier.weight(1f)) { text() }
                trailingIcon?.invoke()
            }
        }
        return
    }
    if (compact) {
        DropdownMenuItem(text, onClick, modifier, leadingIcon, trailingIcon, enabled)
        return
    }
    val colors = TradingColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val background = when {
        !hovered || !enabled -> Color.Transparent
        side == Side.BUY -> colors.UpText.copy(alpha = .11f)
        side == Side.SELL -> colors.DownText.copy(alpha = .11f)
        else -> colors.Selection
    }
    DropdownMenuItem(text, onClick, modifier.padding(horizontal = 6.dp).clip(RoundedCornerShape(7.dp))
        .hoverable(hover, enabled).background(background), leadingIcon, trailingIcon, enabled,
        contentPadding = PaddingValues(horizontal = 10.dp))
}

@Composable
private fun OrderKey(key: String, compact: Boolean) {
    val colors = TradingColors
    val shape = RoundedCornerShape(5.dp)
    val frame = if (compact) Modifier else Modifier.background(colors.Shell, shape)
        .border(1.dp, colors.Border, shape).padding(horizontal = 6.dp, vertical = 1.dp)
    Text(key, frame, color = colors.Muted, style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodyLarge,
        maxLines = 1)
}

@Composable
private fun OrderDivider(compact: Boolean, vertical: Int = 0) {
    DividerLine(Modifier.padding(horizontal = if (compact) 0.dp else 14.dp, vertical = vertical.dp))
}
