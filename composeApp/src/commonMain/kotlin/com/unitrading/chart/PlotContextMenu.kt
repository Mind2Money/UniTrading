package com.unitrading.chart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderKind
import com.unitrading.broker.Position
import com.unitrading.broker.Quote
import com.unitrading.broker.Side
import com.unitrading.ui.DividerLine
import com.unitrading.ui.AppIcons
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
    val keyboardTrading: Boolean,
    val settings: (() -> Unit)?,
)

/**
 * With a quote, offer a market buy and sell first (no order price), then both limits at [price], even if one could
 * execute immediately. Buy stops still need a price strictly above the ask and sell stops strictly below the bid.
 * Without a quote nothing is offered. The broker still validates the chosen order when it is sent.
 */
internal fun plotOrders(price: Long, quote: Quote?, kinds: Set<OrderKind>): List<PlotOrder> {
    quote ?: return emptyList()
    return listOfNotNull(
        PlotOrder(Side.BUY, OrderKind.MARKET),
        PlotOrder(Side.SELL, OrderKind.MARKET),
        PlotOrder(Side.BUY, OrderKind.LIMIT),
        PlotOrder(Side.SELL, OrderKind.LIMIT),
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
    Icon(icon, contentDescription = null, modifier = Modifier.size(if (phone) 16.dp else 18.dp).testTag("plot-icon-$name"), tint = tint)
}

@Composable
internal fun BreakEvenMenuItem(modifier: Modifier, phone: Boolean, compact: Boolean, onClick: () -> Unit) {
    val typography = MaterialTheme.typography
    DropdownMenuItem(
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
    phone: Boolean = false, compact: Boolean = false, moveStopToEntry: (() -> Unit)? = null, onAlert: (() -> Unit)? = null) {
    val colors = TradingColors
    val extended = menu.desktop || phone
    val shortcut = menu.desktop && !phone
    val compactVisual = phone || compact
    val itemText = if (compactVisual) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge
    val shortcutText = if (compactVisual) MaterialTheme.typography.labelSmall else itemText
    // Material's default menu item width is capped at 280dp. Measure every actual row, including its shortcut,
    // and explicitly size both the popup and items so long desktop labels do not wrap.
    val language = LocalLanguage.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val desktopWidth = if (!compactVisual) {
        val rows = buildList<Pair<String, String?>> {
            if (menu.longPress || (menu.desktop && desktopActions != null))
                add((if (menu.longPress) "重置视图" else "重置图表视图") to if (shortcut) "Alt + R" else null)
            if (!menu.desktop && !menu.longPress && onLine != null)
                add("在 ${instrument.formatPrice(menu.price)} 画水平线" to null)
            menu.orders.forEach { order ->
                val key = if (shortcut && desktopActions?.keyboardTrading == true && order.side == Side.SELL && order.kind == OrderKind.LIMIT) "Alt + Shift + S" else null
                add(plotOrderLabel(instrument, order, lotsHundredths, menu.price, stopRequiredForSizing, attached) to key)
            }
            if (extended && desktopActions != null) {
                add("止损限价单（当前接口不支持）" to null)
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
                (key?.let { measurer.measure(it, shortcutText, softWrap = false).size.width } ?: 0)
        } ?: 0
        // The menu reserves a leading icon slot, shortcut slot and their padding on top of the text.
        // Keep sufficient room for the platform's minimum touch-target sizing as well.
        maxOf(340.dp, with(density) { widest.toDp() } + 160.dp)
    } else 0.dp
    val itemSize = if (compactVisual) Modifier.heightIn(min = 44.dp) else Modifier.width(desktopWidth)
    Box(Modifier.offset { IntOffset(menu.at.x.roundToInt(), menu.at.y.roundToInt()) }) {
        DropdownMenu(true, onDismiss, if (phone) Modifier.widthIn(min = 200.dp, max = 280.dp).testTag("phone-plot-menu") else if (compact) Modifier.widthIn(min = 200.dp, max = 300.dp).testTag("compact-plot-menu") else Modifier.width(desktopWidth).testTag("desktop-plot-menu")) {
            if (menu.longPress || (menu.desktop && desktopActions != null)) {
                DropdownMenuItem(text = { Text(if (menu.longPress) "重置视图" else "重置图表视图", style = itemText) },
                    leadingIcon = { PlotMenuIcon(AppIcons.RestartAlt, "reset", phone = compactVisual) },
                    trailingIcon = if (shortcut) ({ Text("Alt + R", style = shortcutText, color = colors.Muted) }) else null,
                    onClick = { onDismiss(); onReset() }, modifier = itemSize.testTag("plot-reset"))
                if (menu.desktop) DividerLine()
            }
            if (onAlert != null) DropdownMenuItem(
                text = { Text(LocalLanguage.current.render("创建价格警报") + " · " + instrument.formatPrice(menu.price), style = itemText) },
                leadingIcon = { PlotMenuIcon(AppIcons.Notifications, "alert", colors.Muted, compactVisual) },
                onClick = { onDismiss(); onAlert() }, modifier = itemSize.testTag("plot-menu-alert"))
            if (!menu.desktop && !menu.longPress && onLine != null) DropdownMenuItem(
                text = { Text("在 ${instrument.formatPrice(menu.price)} 画水平线", style = itemText) },
                onClick = { onDismiss(); onLine() },
                modifier = itemSize.testTag("plot-menu-horizontal-line"),
            )
            if (moveStopToEntry != null) {
                if (menu.longPress) DividerLine(Modifier.padding(vertical = 4.dp))
                BreakEvenMenuItem(itemSize, phone, compact) { onDismiss(); moveStopToEntry() }
            }
            // The reset, position action, market orders and priced orders form separate groups.
            val groups = listOf(menu.orders.filter { it.kind == OrderKind.MARKET }, menu.orders.filter { it.kind != OrderKind.MARKET })
            var above = moveStopToEntry != null || !menu.desktop && (menu.longPress || onLine != null)
            groups.filter { it.isNotEmpty() }.forEach { group ->
                if (above) DividerLine(Modifier.padding(vertical = 4.dp))
                above = true
                group.forEach { order ->
                    DropdownMenuItem(
                        text = {
                            Text(plotOrderLabel(instrument, order, lotsHundredths, menu.price, stopRequiredForSizing, attached),
                                color = if (order.side == Side.BUY) colors.UpText else colors.DownText, style = itemText, maxLines = if (compactVisual) 2 else Int.MAX_VALUE)
                        },
                        leadingIcon = if (extended) ({ PlotMenuIcon(if (order.side == Side.BUY) AppIcons.ExpandLess else AppIcons.ExpandMore,
                            "${order.side.name}-${order.kind.name}", if (order.side == Side.BUY) colors.UpText else colors.DownText, compactVisual) }) else null,
                        trailingIcon = if (shortcut && desktopActions?.keyboardTrading == true && order.side == Side.SELL && order.kind == OrderKind.LIMIT) ({ Text("Alt + Shift + S", style = shortcutText) }) else null,
                        onClick = { onDismiss(); onOrder(order) },
                        modifier = itemSize.testTag("plot-menu-${order.side.name}-${order.kind.name}"),
                    )
                }
            }
            if (extended && desktopActions != null) {
                DropdownMenuItem(text = { Text("止损限价单（当前接口不支持）", style = itemText) }, enabled = false, onClick = {},
                    leadingIcon = { PlotMenuIcon(AppIcons.Lock, "stop-limit", colors.Muted.copy(alpha = .5f), compactVisual) }, modifier = itemSize.testTag("plot-stop-limit-unavailable"))
                if (!phone) DropdownMenuItem(text = { Text("以 ${instrument.formatPrice(menu.price)} 打开下单面板", style = itemText) }, enabled = desktopActions.openOrder != null,
                    leadingIcon = { PlotMenuIcon(AppIcons.OrderEntry, "open-order", phone = compactVisual) },
                    trailingIcon = { Text("Shift + T", style = shortcutText, color = colors.Muted) },
                    onClick = { onDismiss(); desktopActions.openOrder?.invoke() }, modifier = itemSize.testTag("plot-open-order"))
                DividerLine()
                if (!phone) {
                    DropdownMenuItem(text = { Text("对象树", style = itemText) }, enabled = desktopActions.showObjects != null,
                        leadingIcon = { PlotMenuIcon(AppIcons.Layers, "objects", phone = compactVisual) }, onClick = { onDismiss(); desktopActions.showObjects?.invoke() }, modifier = itemSize.testTag("plot-objects"))
                    DropdownMenuItem(text = { Text("图表模板", style = itemText) }, enabled = desktopActions.showTemplates != null,
                        leadingIcon = { PlotMenuIcon(AppIcons.ViewQuilt, "templates", phone = compactVisual) }, onClick = { onDismiss(); desktopActions.showTemplates?.invoke() }, modifier = itemSize.testTag("plot-templates"))
                    DividerLine()
                }
                if (!phone) DropdownMenuItem(text = { Text("移除 ${desktopActions.indicatorCount} 个指标", style = itemText) }, enabled = desktopActions.removeIndicators != null && desktopActions.indicatorCount > 0,
                    leadingIcon = { PlotMenuIcon(AppIcons.Tune, "remove-indicators", phone = compactVisual) },
                    onClick = { onDismiss(); desktopActions.removeIndicators?.invoke() }, modifier = itemSize.testTag("plot-remove-indicators"))
                DropdownMenuItem(text = { Text("移除 ${desktopActions.drawingCount} 个绘图", style = itemText) }, enabled = desktopActions.removeDrawings != null && desktopActions.drawingCount > 0,
                    leadingIcon = { PlotMenuIcon(AppIcons.Delete, "remove-drawings", phone = compactVisual) },
                    onClick = { onDismiss(); desktopActions.removeDrawings?.invoke() }, modifier = itemSize.testTag("plot-remove-drawings"))
                desktopActions.settings?.takeUnless { phone }?.let { settings ->
                    DividerLine()
                    DropdownMenuItem(text = { Text("设置", style = itemText) }, leadingIcon = { PlotMenuIcon(AppIcons.Settings, "settings", phone = compactVisual) },
                        onClick = { onDismiss(); settings() }, modifier = itemSize.testTag("plot-settings"))
                }

            }
        }
    }
}
