package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.unitrading.ui.LocalizedText as Text

// Some dialogs (login, aliases) live next to the workspace rather than inside it.
// Inherit the host size there. Never classify a tablet from a child dialog's own width.
internal val LocalTabletDialogHost = staticCompositionLocalOf { false }

internal val tabletDialogs: Boolean
    @Composable get() = !LocalPhonePanel.current && (LocalTabletWorkspace.current || LocalTabletDialogHost.current)

internal val workspaceDialogs: Boolean
    @Composable get() = !LocalPhonePanel.current && (desktopReview || tabletDialogs)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DialogActions(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(if (tabletDialogs) 10.dp else 6.dp)) {
        content()
    }
}

/** Specialised order buttons keep their own colours, callbacks and keyboard handling. */
internal val dialogButtonShape: androidx.compose.ui.graphics.Shape
    @Composable get() = if (workspaceDialogs) MaterialTheme.shapes.small else ButtonDefaults.shape

@Composable
internal fun Modifier.dialogButtonSize(primary: Boolean = true): Modifier {
    if (!workspaceDialogs) return this
    return widthIn(min = if (primary) 96.dp else 84.dp)
        .heightIn(min = if (tabletDialogs) 48.dp else 40.dp)
}

/** Keep the action row in view while long names, translated copy and warnings scroll. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ActionDialog(
    title: String, icon: ImageVector, action: String,
    onDismiss: () -> Unit, onAction: () -> Unit,
    danger: Boolean = false, tag: String? = null, enabled: Boolean = true, busy: Boolean = false,
    cancel: String? = "取消", width: Dp = 420.dp, cancelTag: String? = null, modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = TradingColors
    val type = MaterialTheme.typography
    val desktop = desktopReview
    val workspace = workspaceDialogs
    val tablet = tabletDialogs
    val gap = if (desktop) LocalDesktopUi.current.gapDp.dp else 10.dp
    val dialogWidth = if (desktop && width == 420.dp) (if (danger) 464.dp else 400.dp) else width
    val tint = if (danger) c.Loss else c.Accent
    val fill = if (danger) c.Loss else c.Brand
    TabletPanelDialog({ if (!busy) onDismiss() }, DialogProperties(usePlatformDefaultWidth = false,
        dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
        tablet = tablet, width = maxOf(width, 472.dp) + 24.dp, height = 752.dp) {
        Surface(modifier.padding(12.dp).widthIn(max = if (tablet) maxOf(width, 472.dp) else dialogWidth).fillMaxWidth(), shape = RoundedCornerShape(if (workspace) 12.dp else 16.dp),
            color = c.Surface, contentColor = c.Ink, border = BorderStroke(1.dp, c.Border), shadowElevation = 8.dp) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(34.dp).background(tint.copy(alpha = .10f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                    }
                    Text(title, Modifier.semantics { heading() }, style = type.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                ProvideTextStyle(type.bodyMedium) {
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(gap), content = content)
                }
                if (action.isNotEmpty()) DialogActions {
                    val shape = MaterialTheme.shapes.small
                    if (cancel != null) OutlinedButton(onDismiss, Modifier.widthIn(min = 84.dp).dialogButtonSize(false)
                        .then(if (cancelTag == null) Modifier else Modifier.testTag(cancelTag)).reviewConfirmation(false),
                        enabled = !busy, shape = shape, border = BorderStroke(1.dp, c.Border)) {
                        Text(cancel, color = if (workspace && busy) c.Muted else c.Ink)
                    }
                    Button(onAction, Modifier.widthIn(min = 96.dp).dialogButtonSize().then(if (tag == null) Modifier else Modifier.testTag(tag))
                        .reviewConfirmation(danger), enabled = enabled && !busy, shape = shape,
                        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = if (workspace && !danger) c.OnBrand else contentOn(fill))) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = c.Muted)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(action, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReviewSummary(title: String, detail: String? = null) {
    val c = TradingColors
    Column(Modifier.fillMaxWidth().background(c.Raised, RoundedCornerShape(10.dp)).padding(14.dp, 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = c.Ink)
        if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.Muted)
    }
}

/** Forms supply their own scrolling or lazy content and preserve their input/focus handling. */
@Composable
internal fun TradingFormDialog(
    onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier, dismissButton: (@Composable () -> Unit)? = null,
    title: @Composable () -> Unit, text: @Composable () -> Unit,
) {
    val c = TradingColors
    val tablet = tabletDialogs
    if (workspaceDialogs) {
        TabletPanelDialog(onDismissRequest, DialogProperties(usePlatformDefaultWidth = false),
            tablet = tablet, width = 552.dp, height = 716.dp) {
            Surface(modifier.padding(12.dp).widthIn(max = 528.dp).fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                color = c.Surface, contentColor = c.Ink, border = BorderStroke(1.dp, c.Border), shadowElevation = 8.dp) {
                Column(Modifier.padding(if (tablet) 16.dp else 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ProvideTextStyle(MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), title)
                    Box(Modifier.weight(1f, fill = false)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                    DialogActions {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    } else {
        AlertDialog(onDismissRequest, confirmButton, modifier, dismissButton = dismissButton,
            properties = DialogProperties(usePlatformDefaultWidth = true),
            shape = RoundedCornerShape(16.dp), containerColor = c.Surface,
            titleContentColor = c.Ink, textContentColor = c.Ink, tonalElevation = 0.dp,
            title = { ProvideTextStyle(MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), title) },
            text = text)
    }
}

@Composable
internal fun DialogActionButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    danger: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val c = TradingColors
    val colors = if (danger) ButtonDefaults.buttonColors(containerColor = c.Loss, contentColor = contentOn(c.Loss))
        else brandButtonColors()
    val sized = modifier.dialogButtonSize()
    Button(onClick, if (workspaceDialogs) sized.reviewConfirmation(danger) else sized, enabled = enabled, colors = colors,
        shape = MaterialTheme.shapes.small, content = content)
}

@Composable
internal fun DialogCancelButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    val sized = modifier.dialogButtonSize(false)
    OutlinedButton(onClick, if (workspaceDialogs) sized.reviewConfirmation(false) else sized, enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TradingColors.Ink),
        shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, TradingColors.Border), content = content)
}
