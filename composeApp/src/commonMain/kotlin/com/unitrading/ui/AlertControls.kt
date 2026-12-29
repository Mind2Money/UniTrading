package com.unitrading.ui

import com.unitrading.broker.parseFixed
import com.unitrading.broker.formatFixed

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.AlertChannel
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

internal val AlertShape = RoundedCornerShape(9.dp)
internal val alertFill: Color @Composable get() = if (desktopReview) TradingColors.Raised else lerp(TradingColors.Surface, TradingColors.Ink, .047f)
internal val alertBorder: Color @Composable get() = if (desktopReview) TradingColors.Border else TradingColors.Ink.copy(alpha = .13f)

internal val AlertChannel.glyph: ImageVector get() = when (this) {
    AlertChannel.POPUP -> AppIcons.ViewQuilt
    AlertChannel.SOUND -> AppIcons.VolumeUp
    AlertChannel.SYSTEM -> AppIcons.Notifications
    AlertChannel.EMAIL -> AppIcons.Inbox
    AlertChannel.TELEGRAM -> AppIcons.Send
    AlertChannel.NTFY -> AppIcons.Bolt
    AlertChannel.WEBHOOK -> AppIcons.Link
}

@Composable
internal fun AlertShell(
    title: String, icon: ImageVector, tag: String, closeTag: String, close: () -> Unit,
    width: Dp, height: Dp, subtitle: String? = null, enabled: Boolean = true,
    action: (@Composable () -> Unit)? = null, body: @Composable ColumnScope.(wide: Boolean) -> Unit,
) {
    val c = TradingColors
    Dialog({ if (enabled) close() }, DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.Center) {
            val compact = LocalPhonePanel.current
            val phone = compact || maxWidth < 600.dp
            val wide = !phone && minOf(width, maxWidth - 32.dp) >= 680.dp
            val panel = when {
                compact -> {
                    // Use the space above the keyboard. Keep the header and actions
                    // visible while the list or editor scrolls independently.
                    val short = maxHeight < 520.dp
                    val w = minOf(maxWidth * .92f, if (short) 528.dp else 448.dp)
                    val h = minOf(height, maxHeight * if (short) .94f else .82f)
                    Modifier.size(w, h)
                }
                phone -> Modifier.fillMaxSize()
                else -> Modifier.size(minOf(width, maxWidth - 32.dp),
                    (if (!wide && width >= 680.dp) maxHeight - 32.dp else minOf(maxHeight - 32.dp, height)).coerceAtLeast(1.dp))
            }
            Surface(panel, color = c.Surface, contentColor = c.Ink,
                border = if (phone && !compact) null else BorderStroke(1.dp, alertBorder),
                shape = RoundedCornerShape(if (compact) 16.dp else if (phone) 0.dp else if (workspaceDialogs) 12.dp else 18.dp)) {
                Column(Modifier.fillMaxSize().testTag(tag)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 52.dp else if (phone) 64.dp else 74.dp)
                        .padding(start = if (compact) 12.dp else if (phone) 16.dp else 24.dp, end = if (compact) 4.dp else 10.dp,
                            top = if (compact) 2.dp else 6.dp, bottom = if (compact) 2.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(if (compact) 32.dp else 38.dp).background(c.Accent.copy(alpha = .13f), RoundedCornerShape(11.dp)),
                            contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(if (compact) 18.dp else 22.dp), c.Accent) }
                        Column(Modifier.weight(1f).padding(horizontal = if (compact) 8.dp else 12.dp)) {
                            Text(title, Modifier.semantics { heading() }, fontSize = if (compact) 16.sp else if (phone) 18.sp else 20.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (subtitle != null) Text(subtitle, color = c.Muted, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        action?.invoke()
                        ActionIcon(AppIcons.Close, "关闭", closeTag, enabled = enabled, tint = c.Muted, iconSize = 20.dp, onClick = close)
                    }
                    HorizontalDivider(color = alertBorder)
                    body(wide)
                }
            }
        }
    }
}

@Composable
internal fun AlertAction(label: String, tag: String, icon: ImageVector, enabled: Boolean = true, click: () -> Unit) {
    Button(click, Modifier.testTag(tag).heightIn(min = 42.dp), enabled = enabled, shape = AlertShape,
        colors = brandButtonColors(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp)) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun AlertActions(
    confirm: String, confirmTag: String, enabled: Boolean, busy: Boolean, onConfirm: () -> Unit, cancel: () -> Unit,
    error: String? = null, extra: (@Composable RowScope.() -> Unit)? = null,
) {
    HorizontalDivider(color = alertBorder)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (LocalPhonePanel.current) 5.dp else 10.dp)) {
        error?.let { AlertNote(it, true, Modifier.testTag("alert-error").padding(bottom = 6.dp)) }
        if (workspaceDialogs) BoxWithConstraints(Modifier.fillMaxWidth()) {
            @Composable fun buttons(modifier: Modifier = Modifier) {
                DialogActions(modifier) {
                    DialogCancelButton(cancel, enabled = !busy) { Text("取消") }
                    DialogActionButton(onConfirm, Modifier.testTag(confirmTag), enabled = enabled && !busy) { Text(confirm) }
                }
            }
            if (maxWidth < 480.dp) Column {
                if (extra != null) Row(verticalAlignment = Alignment.CenterVertically, content = extra)
                buttons()
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { extra?.invoke(this) }
                buttons(Modifier.widthIn(max = 280.dp))
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            extra?.invoke(this)
            Spacer(Modifier.weight(1f))
            TextButton(cancel, enabled = !busy, shape = AlertShape) { Text("取消", color = TradingColors.Muted) }
            Spacer(Modifier.width(8.dp))
            AlertAction(confirm, confirmTag, AppIcons.Check, enabled && !busy, onConfirm)
        }
    }
}

@Composable
internal fun AlertNote(message: String, error: Boolean = false, modifier: Modifier = Modifier,
    icon: ImageVector = if (error) AppIcons.ErrorOutline else AppIcons.Info, tint: Color = if (error) TradingColors.Loss else TradingColors.Muted) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint)
        Text(message, color = tint, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun AlertHeading(title: String, icon: ImageVector, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), TradingColors.Accent)
        Text(title, Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        action?.invoke()
    }
}

@Composable
internal fun AlertLabel(label: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted, fontSize = 13.sp)
}

@Composable
internal fun AlertInput(
    label: String, tag: String, value: String, modifier: Modifier = Modifier, placeholder: String = "",
    secret: Boolean = false, enabled: Boolean = true, multi: Boolean = false, numeric: Boolean = false,
    trailing: (@Composable () -> Unit)? = null, labelAction: (@Composable () -> Unit)? = null, change: (String) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val c = TradingColors
    val name = LocalLanguage.current.render(label)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { AlertLabel(label) }
            labelAction?.invoke()
        }
        BasicTextField(value, change, Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = name },
            enabled = enabled, singleLine = !multi, maxLines = if (multi) 4 else 1, minLines = if (multi) 2 else 1,
            interactionSource = interaction, cursorBrush = SolidColor(c.Accent),
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink, fontSize = 14.sp),
            keyboardOptions = KeyboardOptions(keyboardType = when {
                secret -> KeyboardType.Password
                numeric -> KeyboardType.Decimal
                else -> KeyboardType.Text
            }),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            decorationBox = { input ->
                Row(Modifier.fillMaxWidth().heightIn(min = if (multi) 72.dp else if (desktopReview) LocalDesktopUi.current.fieldDp.dp else 42.dp)
                    .background(alertFill, AlertShape).border(1.dp, if (focused) c.Accent else alertBorder, AlertShape)
                    .padding(start = 12.dp, end = if (trailing == null) 12.dp else 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).padding(vertical = 9.dp)) {
                        if (value.isEmpty() && placeholder.isNotEmpty())
                            Text(placeholder, color = c.Muted.copy(alpha = .7f), style = MaterialTheme.typography.bodyMedium,
                                maxLines = if (multi) 2 else 1, overflow = TextOverflow.Ellipsis)
                        input()
                    }
                    trailing?.invoke()
                }
            })
    }
}

@Composable
internal fun <T> AlertSelect(
    title: String, tag: String, selected: T, items: List<T>, label: (T) -> String, modifier: Modifier = Modifier,
    enabled: Boolean = true, choose: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val name = LocalLanguage.current.render(title)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AlertLabel(title)
        Box {
            Row(Modifier.fillMaxWidth().heightIn(min = if (desktopReview) LocalDesktopUi.current.fieldDp.dp else 42.dp).clip(AlertShape).background(alertFill)
                .border(1.dp, if (expanded) TradingColors.Accent else alertBorder, AlertShape)
                .testTag(tag).semantics { contentDescription = name }.clickable(enabled, role = Role.Button) { expanded = true }
                .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label(selected), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp), TradingColors.Muted)
            }
            WorkspaceDropdown(expanded, { expanded = false },
                containerColor = if (desktopReview) TradingColors.Surface else MaterialTheme.colorScheme.surfaceContainer,
                shape = if (desktopReview) MaterialTheme.shapes.medium else RoundedCornerShape(4.dp)) {
                items.forEach { option ->
                    WorkspaceMenuItem({ Text(label(option), color = if (option == selected) TradingColors.Accent else TradingColors.Ink) },
                        onClick = { expanded = false; choose(option) }, checked = selected == option,
                        modifier = Modifier.testTag("$tag-$option")
                            .then(if (desktopReview) Modifier.heightIn(max = LocalDesktopUi.current.rowDp.dp) else Modifier),
                        trailingIcon = { if (selected == option) Icon(AppIcons.Check, null, Modifier.size(16.dp), TradingColors.Accent) })
                }
            }
        }
    }
}

@Composable
internal fun AlertCheck(label: String, tag: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).testTag(tag)
        .toggleable(value = on, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(on, null, enabled = enabled, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun AlertPriceInput(tag: String, price: String, decimals: Int, tick: Long, change: (String) -> Unit) {
    AlertInput("目标价格", tag, price, numeric = true, trailing = {
        val value = parseFixed(price, decimals)
        listOf(false, true).forEach { up ->
            val valid = value != null && if (up) value <= Long.MAX_VALUE - tick else value >= Long.MIN_VALUE + tick
            val stepTag = if (up) "$tag-plus" else "$tag-minus"
            IconButton({
                if (value != null && valid) change(formatFixed(if (up) value + tick else value - tick, decimals))
            }, Modifier.size(34.dp).testTag(stepTag), enabled = valid) {
                Icon(if (up) AppIcons.Add else AppIcons.Remove, if (up) "增加一个最小跳动" else "减少一个最小跳动", Modifier.size(17.dp))
            }
        }
    }, change = change)
}
