package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val workspaceMenus: Boolean
    @Composable get() = !LocalPhonePanel.current && (desktopReview || LocalTabletWorkspace.current)

// Apply the viewport constraint before a caller's preferred width. Material owns focus,
// dismissal, scrolling and anchor placement, including for nested menus.
@Composable
internal fun WorkspaceDropdown(
    expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    shape: Shape? = null, containerColor: Color? = null, content: @Composable ColumnScope.() -> Unit,
) {
    if (!workspaceMenus) {
        // Preserve the existing phone variants, including unstyled Material menus.
        when {
            shape != null && containerColor != null -> DropdownMenu(expanded, onDismissRequest, modifier,
                shape = shape, containerColor = containerColor, content = content)
            containerColor != null -> DropdownMenu(expanded, onDismissRequest, modifier,
                containerColor = containerColor, content = content)
            else -> DropdownMenu(expanded, onDismissRequest, modifier, content = content)
        }
        return
    }
    val c = TradingColors
    val size = LocalWindowInfo.current.containerSize
    val tablet = LocalTabletWorkspace.current
    val bounds = with(LocalDensity.current) {
        if (size.width <= 0 || size.height <= 0) Modifier
        else Modifier.widthIn(max = (size.width.toDp() - 24.dp).coerceAtLeast(1.dp))
            .heightIn(max = if (tablet) tabletMenuHeight() else (size.height.toDp() - 32.dp).coerceAtLeast(1.dp))
    }
    DropdownMenu(expanded, onDismissRequest, bounds.then(modifier), shape = RoundedCornerShape(12.dp),
        containerColor = c.Surface, tonalElevation = 0.dp, shadowElevation = 8.dp,
        border = BorderStroke(1.dp, c.Border), content = content)
}

@Composable
internal fun Modifier.menuFeedback(active: Boolean = false, enabled: Boolean = true): Modifier {
    if (!workspaceMenus) return this
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val c = TradingColors
    return hoverable(source, enabled).background(when {
        active -> c.Selection
        enabled && hovered -> c.Accent.copy(alpha = .08f)
        else -> Color.Transparent
    })
}

@Composable
internal fun WorkspaceMenuItem(
    text: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null, trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true, checked: Boolean? = null,
) {
    if (!workspaceMenus) {
        DropdownMenuItem(text, onClick, modifier, leadingIcon, trailingIcon, enabled)
        return
    }
    val c = TradingColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val background = when {
        enabled && (hovered || focused) -> c.Accent.copy(alpha = if (checked == true) .17f else .09f)
        checked == true -> c.Selection
        else -> Color.Transparent
    }
    val state = if (checked != null) Modifier.semantics { selected = checked } else Modifier
    val end: (@Composable () -> Unit)? = if (checked != true || trailingIcon != null) trailingIcon
        else ({ Icon(AppIcons.Check, null, Modifier.size(17.dp), tint = c.Accent) })
    DropdownMenuItem(text, onClick, modifier.padding(horizontal = 6.dp)
        .clip(RoundedCornerShape(7.dp)).background(background).then(state),
        leadingIcon, end, enabled, contentPadding = PaddingValues(horizontal = 10.dp),
        colors = MenuDefaults.itemColors(textColor = if (checked == true) c.Accent else c.Ink,
            leadingIconColor = c.Muted, trailingIconColor = c.Accent),
        interactionSource = source)
}
