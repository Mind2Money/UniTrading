package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.broker.AccountInfo
import com.unitrading.ui.LocalizedText as Text

/** Phone forms keep their stacked fields, floating labels and original reading order. */
internal val LocalPhoneRiskForm = staticCompositionLocalOf { false }

@Composable
internal fun RiskSettingRow(
    title: String, detail: String, icon: ImageVector, tag: String, onClick: () -> Unit, enabled: Boolean,
    summary: String, active: Boolean, unavailable: Boolean, frozen: Boolean = false,
) {
    if (LocalPhoneRiskForm.current) {
        SettingsRow(title, detail, icon, tag, onClick, enabled = enabled, navigates = true)
        return
    }
    val colors = TradingColors
    val (status, tint) = when {
        unavailable -> "不可用" to colors.Muted
        frozen -> "已冻结" to colors.Accent
        active -> "已启用" to colors.Profit
        else -> "未启用" to colors.Muted
    }
    SettingsRow(title, if (active || unavailable || frozen) detail else summary, icon, tag, onClick,
        enabled = enabled, navigates = enabled) {
        Text(status, Modifier.background(tint.copy(alpha = .10f), RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable
internal fun RiskAccountHeader(name: String, account: AccountInfo, login: String) {
    val colors = TradingColors
    Row(Modifier.fillMaxWidth().background(colors.Shell).padding(horizontal = 16.dp, vertical = 12.dp)
        .testTag("risk-account-context"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(AppIcons.AccountCircle, null, Modifier.size(24.dp), tint = colors.Accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, color = colors.Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(account.id, login).distinct().joinToString("  ·  "), color = colors.Muted,
                style = MaterialTheme.typography.bodySmall)
        }
        Text(account.currency, Modifier.background(colors.Surface, RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp), color = colors.Muted, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun RiskIntro(name: String, account: AccountInfo, login: String, summary: String) {
    if (LocalPhoneRiskForm.current) {
        Text("$name · ${account.id}", style = MaterialTheme.typography.titleSmall)
        Text(summary, style = MaterialTheme.typography.bodyMedium, color = TradingColors.Muted)
    } else {
        Surface(shape = RoundedCornerShape(10.dp), color = TradingColors.Shell) {
            RiskAccountHeader(name, account, login)
        }
        Text(summary, style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
    }
}

@Composable
internal fun ColumnScope.RiskGroup(title: String, icon: ImageVector, phoneTitle: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    if (LocalPhoneRiskForm.current) {
        if (phoneTitle) Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        content()
        return
    }
    val colors = TradingColors
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = colors.Surface, border = BorderStroke(1.dp, colors.Border)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(17.dp), tint = colors.Accent)
                Text(title, color = colors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

@Composable
internal fun RiskPair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    if (LocalPhoneRiskForm.current) {
        first()
        second()
    } else BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 440.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.weight(1f)) { first() }
            Box(Modifier.weight(1f)) { second() }
        } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            first()
            second()
        }
    }
}

@Composable
internal fun RiskField(
    value: String, change: (String) -> Unit, tag: String, title: String, unit: String?, enabled: Boolean, invalid: Boolean,
    keyboard: KeyboardType = KeyboardType.Decimal, hint: String? = null, unlimited: Boolean = false,
    accent: Color? = null,
) {
    val phone = LocalPhoneRiskForm.current
    val colors = TradingColors
    val type = MaterialTheme.typography
    val label = if (unlimited) "$title（${unit?.plus("，").orEmpty()}留空不限）" else "$title（$unit）"
    val multiline = keyboard == KeyboardType.Text
    val caption = LocalLanguage.current.render(title)
    Column(Modifier.fillMaxWidth()) {
        if (!phone) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (accent != null) Box(Modifier.size(3.dp, 12.dp).background(accent, RoundedCornerShape(2.dp)))
                Text(title, style = type.labelMedium, color = colors.Muted)
            }
            Spacer(Modifier.height(6.dp))
        }
        OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag(tag)
            .then(if (phone) Modifier else Modifier.semantics { contentDescription = caption }),
            shape = MaterialTheme.shapes.small, colors = settingsFieldColors(), enabled = enabled,
            singleLine = !multiline, maxLines = if (multiline) 4 else 1, isError = invalid,
            label = if (phone) ({ Text(label) }) else null,
            placeholder = if (!phone && unlimited) ({ Text("留空不限", style = type.bodyMedium) }) else null,
            suffix = if (!phone && unit != null) ({ Text(unit, color = colors.Muted, style = type.labelMedium) }) else null,
            supportingText = hint?.let { { Text(it) } }, keyboardOptions = KeyboardOptions(keyboardType = keyboard))
    }
}
