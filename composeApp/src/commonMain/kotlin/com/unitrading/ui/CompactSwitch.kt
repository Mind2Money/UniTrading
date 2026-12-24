package com.unitrading.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Same track and thumb as Look.row. A toggleable parent owns the click when the callback is null. */
@Composable
internal fun CompactSwitch(
    checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true,
    checkedTrack: Color? = null,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val track = if (checked) {
        checkedTrack ?: if (dark) Color(0xFF5488FF) else Color(0xFF212327)
    } else if (dark) Color(0xFF4E5868) else Color(0xFFA1A5AE)
    val position by animateFloatAsState(if (checked) 1f else 0f, tween(115), label = "switch")
    val alpha = if (enabled) 1f else .42f
    val control = if (onCheckedChange == null) modifier else
        modifier.toggleable(checked, enabled, Role.Switch, onValueChange = onCheckedChange).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    Box(control, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(42.dp, 22.dp)) {
            val fraction = if (layoutDirection == LayoutDirection.Rtl) 1f - position else position
            val r = minOf(size.height, size.width) / 2
            drawRoundRect(track, cornerRadius = CornerRadius(r), alpha = alpha)
            drawCircle(Color.White, r * 9 / 11, Offset(r + fraction * (size.width - 2 * r), size.height / 2), alpha)
        }
    }
}
