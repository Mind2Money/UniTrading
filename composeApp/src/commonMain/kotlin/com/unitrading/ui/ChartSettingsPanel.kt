package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.chart.parseHexColor
import com.unitrading.ui.LocalizedText as Text

/** Shared frame for drawings and indicators. Only the middle section scrolls. */
@Composable
internal fun ChartSettingsPanel(
    title: String, icon: ImageVector, tag: String, width: Dp, closeTag: String, onClose: () -> Unit,
    tabs: List<String>, selected: Int, tabTag: (Int) -> String, onSelect: (Int) -> Unit,
    enabled: Boolean = true, footer: @Composable () -> Unit, content: @Composable ColumnScope.(Dp) -> Unit,
) {
    DesktopPanelTheme {
        val tablet = LocalTabletWorkspace.current
        val panelWidth = if (tablet && tag == "indicator-settings") minOf(width, 640.dp) else width
        PanelViewport(tablet, Modifier.fillMaxSize().imePadding().padding(if (tablet) 12.dp else 8.dp), panelWidth) {
            val colors = TradingColors
            val phone = LocalPhonePanel.current
            val short = tablet && maxHeight < 450.dp
            val side = if (phone || maxWidth < 500.dp || short) 12.dp else 20.dp
            val height = when {
                tablet -> minOf(maxHeight, 864.dp)
                phone -> (maxHeight * .72f).coerceIn(336.dp, 598.dp)
                else -> minOf(820.dp, maxHeight * .97f)
            }
            val bounds = if (phone) Modifier.widthIn(max = 448.dp).fillMaxWidth(.96f) else Modifier.widthIn(max = width).fillMaxWidth()
            Surface(bounds.heightIn(max = height).testTag(tag),
                shape = MaterialTheme.shapes.large, color = colors.Surface, border = BorderStroke(1.dp, colors.Border)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = side, end = 6.dp).heightIn(min = if (phone || short) 46.dp else 56.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(32.dp).background(colors.Selection, MaterialTheme.shapes.small),
                            contentAlignment = Alignment.Center) {
                            Icon(icon, null, Modifier.size(20.dp), tint = colors.Accent)
                        }
                        Text(title, Modifier.weight(1f).semantics { heading() }, color = colors.Ink,
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!phone && (desktopReview || tablet)) {
                            if (tag == "indicator-settings") ModalHelpButton("06-02", "help-indicator-settings", "指标设置帮助")
                            else ModalHelpButton("05-03", "help-drawings", "绘图设置帮助")
                        }
                        ActionIcon(AppIcons.Close, "关闭设置", closeTag, enabled = enabled,
                            iconSize = 20.dp, tint = colors.Muted, onClick = onClose)
                    }
                    if (tabs.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = side).padding(bottom = if (phone || short) 6.dp else 12.dp)
                        .selectableGroup().background(colors.Shell, MaterialTheme.shapes.medium).padding(3.dp)) {
                        tabs.forEachIndexed { index, label ->
                            val active = selected == index
                            Box(Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                                .background(if (active) colors.Selection else Color.Transparent)
                                .selectable(active, enabled, role = Role.Tab) { onSelect(index) }
                                .testTag(tabTag(index)).heightIn(min = if (tablet) 44.dp else if (desktopPanel) 34.dp else 42.dp),
                                contentAlignment = Alignment.Center) {
                                Text(label, style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) colors.Accent else colors.Muted,
                                    maxLines = if (tablet) 2 else 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    content(side)
                    DividerLine()
                    Column(Modifier.fillMaxWidth().padding(horizontal = side, vertical = if (phone || short) 4.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) { footer() }
                }
            }
        }
    }
}

@Composable
internal fun SettingsBlock(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = TradingColors
    Surface(Modifier.fillMaxWidth(), color = colors.Surface, shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, colors.Border)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!title.isNullOrBlank()) Text(title, Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall, color = colors.Ink)
            content()
        }
    }
}

/** Anchored palette edits the current draft, including the hex value, without opening another modal. */
@Composable
internal fun ChartColorButton(label: String, hex: String, tag: String, enabled: Boolean = true, showHex: Boolean = false, showAlpha: Boolean = true,
    onChange: (String) -> Unit) {
    val colors = TradingColors
    val name = LocalLanguage.current.render(label)
    val shape = MaterialTheme.shapes.small
    val color = parseHexColor(hex) ?: colors.Muted
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.height(40.dp).clip(shape).background(if (enabled) colors.Surface else colors.Shell)
            .border(1.dp, colors.Border, shape).testTag(tag).semantics { contentDescription = name }
            .clickable(enabled, role = Role.Button) { open = true }.padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).background(color.copy(alpha = if (enabled) color.alpha else color.alpha * .4f), MaterialTheme.shapes.extraSmall)
                .border(1.dp, colors.Muted.copy(.16f), MaterialTheme.shapes.extraSmall))
            if (showHex) {
                Text(hex, style = MaterialTheme.typography.labelMedium, color = colors.Ink)
                Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), tint = colors.Muted)
            }
        }
        WorkspaceDropdown(open, { open = false }, containerColor = colors.Surface, shape = MaterialTheme.shapes.medium) {
            var text by remember { mutableStateOf(hex) }
            Column(Modifier.width(284.dp).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(label, Modifier.weight(1f), color = colors.Ink, style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    fun normalized(raw: String) = "#" + raw.removePrefix("#")
                    IndicatorValueField(text, { raw ->
                        text = raw.trim().uppercase()
                        val value = normalized(text)
                        if (parseHexColor(value) != null && (showAlpha || value.length == 7)) {
                            // Typing RGB changes hue without discarding the current Pine/plot opacity.
                            onChange(if (showAlpha && value.length == 7 && hex.length == 9) value + hex.takeLast(2) else value)
                        }
                    }, "HEX", Modifier.width(104.dp).testTag("$tag-hex"), invalid = parseHexColor(normalized(text)) == null)
                    ActionIcon(AppIcons.Close, "关闭", "$tag-close", Modifier.size(32.dp), iconSize = 18.dp) { open = false }
                }
                ColorControls(color, tag, showAlpha) { next ->
                    text = colorHex(next)
                    onChange(text)
                }
            }
        }
    }
}

/** Compact track, keeping Material's drag, keyboard, accessibility and touch behaviour. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChartSettingsSlider(fraction: Float, onChange: (Float) -> Unit, modifier: Modifier, enabled: Boolean = true) {
    val colors = TradingColors
    val accent = if (enabled) colors.Accent else colors.Muted
    Slider(fraction, onChange, modifier, enabled = enabled, interactionSource = remember { MutableInteractionSource() },
        thumb = { Box(Modifier.size(16.dp).background(accent, CircleShape).border(2.dp, colors.Surface, CircleShape)) },
        track = {
            Box(Modifier.fillMaxWidth().height(5.dp).background(colors.Border, CircleShape)) {
                Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(accent, CircleShape))
            }
        })
}
