package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Never focus a hint over a trading control. Keyboard focus stays with the field or chart. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopHint(label: String, content: @Composable () -> Unit) {
    if (!desktopReview) return content()
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
        { PlainTooltip { LocalizedText(label) } }, rememberTooltipState(), focusable = false, content = content)
}

@Composable
internal fun DesktopToolDivider() {
    if (desktopReview) VerticalDivider(Modifier.padding(horizontal = 2.dp).height(20.dp), color = TradingColors.Border)
}

@Composable
internal fun toolbarSurface(fallback: Color) = if (desktopReview) TradingColors.Surface else fallback
