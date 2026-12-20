package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Timeframe
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.render
import kotlin.math.abs
import kotlin.math.roundToInt

/** A direct swipe previews on top of the chart. A tap opens the same wheel for
 * hands that cannot swipe far enough above the original toolbar location. */
@Composable
internal fun PhoneIntervalPicker(
    current: Timeframe, rangeTicks: Int?, choose: (Timeframe) -> Unit,
) = key(current, rangeTicks) {
    // A restored layout can have a non-standard interval. Keep its label truthful
    // until the user explicitly chooses a preset, without adding it to the wheel.
    val entries = Timeframe.presets
    val initial = remember { entries.indices.minBy { abs(entries[it].seconds - current.seconds) } }
    val scheme = MaterialTheme.colorScheme
    PhoneChartWheel(entries, initial, "phone-interval-wheel", { it.label },
        LocalLanguage.current.render("选择图表周期"),
        Modifier.fillMaxHeight().widthIn(min = 56.dp).background(scheme.secondaryContainer),
        choose = { if (rangeTicks != null || it != current) choose(it) }) { position ->
        val cursor = position ?: initial.toFloat()
        val nearest = cursor.roundToInt()
        val style = MaterialTheme.typography.labelMedium
        // Keep the touch target fixed while passing longer labels.
        Text(rangeTicks?.let { "${it}r" } ?: current.shortLabel, Modifier.padding(horizontal = 10.dp), style = style, maxLines = 1,
            color = if (position == null) scheme.onSecondaryContainer else Color.Transparent)
        if (position != null) {
            for (i in maxOf(0, nearest - 1)..minOf(entries.lastIndex, nearest + 1)) {
                Text(entries[i].shortLabel, Modifier.graphicsLayer {
                    translationY = (i - cursor) * 17.dp.toPx()
                    alpha = (1f - .72f * abs(i - cursor)).coerceIn(0f, 1f)
                }, style = style, color = scheme.onSecondaryContainer, maxLines = 1)
            }
        }
    }
}
