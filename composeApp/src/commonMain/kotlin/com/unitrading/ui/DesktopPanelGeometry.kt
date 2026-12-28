package com.unitrading.ui

import com.unitrading.app.DesktopLayoutPreferences

internal const val PANEL_DIVIDER = 8f

/** The default desktop rail and its one-dp divider at the window's right edge. */
internal const val PANEL_RAIL = 65f

/** The title row every desktop panel shares; it is all that stays of the trade list when folded. */
internal const val PANEL_BAR = 48f
private const val CHART_MIN_WIDTH = 320f

internal data class PanelDimension(val value: Float, val min: Float, val max: Float)

/** Width of the order-flow half; its divider is outside both content panes. */
internal fun orderFlowPanelDimension(chartAreaWidth: Float, fraction: Float): PanelDimension {
    val available = (chartAreaWidth - PANEL_DIVIDER).coerceAtLeast(0f)
    val minimum = minOf(240f, available / 2f)
    val maximum = available - minimum
    val preferred = fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: .5f
    return PanelDimension((available * preferred).coerceIn(minimum, maximum), minimum, maximum)
}
internal data class DesktopPanelGeometry(
    val sidebar: PanelDimension,
    val order: PanelDimension,
    val terminal: PanelDimension,
)

/** Sizes for the panels of a [width] by [height] workspace; a folded panel takes no width, so the chart gets its space. */
internal fun desktopPanelGeometry(
    width: Float, height: Float, wide: Boolean, preferred: DesktopLayoutPreferences,
    orderFlowOpen: Boolean = false, analyticsOpen: Boolean = false, railWidth: Float = PANEL_RAIL,
    tablet: Boolean = false, preferChart: Boolean = false,
): DesktopPanelGeometry {
    fun dimension(value: Float, minimum: Float, maximum: Float): PanelDimension {
        val max = maximum.coerceAtLeast(0f)
        val min = minimum.coerceAtMost(max)
        return PanelDimension(value.coerceIn(min, max), min, max)
    }
    val closed = PanelDimension(0f, 0f, 0f)
    val orderOpen = wide && preferred.orderOpen
    // Each half still fits the compact chart controls or a price column plus one footprint column.
    val chartMinimum = when {
        tablet && width >= 950f -> 488f
        orderFlowOpen -> 488f
        else -> CHART_MIN_WIDTH
    }
    val dividerCount = listOf(preferred.marketOpen, orderOpen).count { it }
    val sidebarMinimum = if (analyticsOpen) { if (tablet) 360f else 440f } else if (tablet) 252f else 280f
    val orderMinimum = if (tablet) 248f else 260f
    val usable = width - railWidth - PANEL_DIVIDER * dividerCount
    // Spend spare width on the chart first, without hiding a ticket or overriding a saved size.
    val panelMinimum = (if (preferred.marketOpen) sidebarMinimum else 0f) + (if (orderOpen) orderMinimum else 0f)
    val chartWidth = if (preferChart && !tablet) (usable - panelMinimum).coerceIn(chartMinimum, 560f)
        else chartMinimum
    val room = usable - chartWidth
    val sidebarPreference = if (analyticsOpen) { if (tablet) preferred.tabletAnalyticsWidth else preferred.analyticsWidth }
        else if (tablet) preferred.tabletSidebarWidth else preferred.sidebarWidth
    val sidebar = if (preferred.marketOpen) dimension(sidebarPreference, sidebarMinimum,
        minOf(if (analyticsOpen) 900f else 520f, room - if (orderOpen) orderMinimum else 0f)) else closed
    val order = if (orderOpen) dimension(if (tablet) preferred.tabletOrderWidth else preferred.orderWidth,
        orderMinimum, minOf(560f, room - sidebar.value)) else closed
    val availableHeight = (height - PANEL_DIVIDER).coerceAtLeast(0f)
    // Leave room for the trading header, section tabs and the list in a short window.
    val terminalMin = minOf(160f, availableHeight * .35f)
    return DesktopPanelGeometry(
        if (preferred.marketOpen) sidebar.copy(max = minOf(sidebar.max, room - order.value).coerceAtLeast(sidebar.min)) else closed, order,
        // Leave enough chart height for the compact order-flow controls and a complete price row.
        if (tablet) dimension(preferred.tabletTerminalHeight ?: (height * .27f).coerceIn(212f, 264f),
            terminalMin, minOf(availableHeight * .56f, maxOf(terminalMin, availableHeight - 280f)))
        else dimension(preferred.terminalHeight, terminalMin, minOf(1000f, maxOf(terminalMin, availableHeight - 320f))),
    )
}
