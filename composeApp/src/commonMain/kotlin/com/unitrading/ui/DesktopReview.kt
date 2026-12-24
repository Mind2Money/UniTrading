package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage

internal val desktopReview: Boolean
    @Composable get() = LocalChartPlatform.current == ChartPlatform.DESKTOP

@Composable
internal fun reviewText(zh: String, en: String) = if (LocalLanguage.current == UiLanguage.ENGLISH) en else zh

@Composable
internal fun ReviewLabel(text: String, color: Color = TradingColors.Accent, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(6.dp), color = color.copy(alpha = .11f)) {
        Text(text, Modifier.padding(horizontal = 9.dp, vertical = 5.dp), color = color,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun ReviewNote(text: String, color: Color = TradingColors.Muted) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = color.copy(alpha = .085f)) {
        Text(text, Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            color = color, style = MaterialTheme.typography.bodySmall)
    }
}

/** Keep pointer and focused Space activation. A residual Enter must not confirm a destructive dialog. */
@Composable
internal fun Modifier.reviewConfirmation(destructive: Boolean = true): Modifier {
    if (!desktopReview) return this
    val focused = remember { mutableStateOf(false) }
    val ring = if (focused.value) Modifier.border(2.dp, TradingColors.Accent, RoundedCornerShape(8.dp)) else Modifier
    return then(ring).onFocusChanged { focused.value = it.isFocused }.onPreviewKeyEvent {
        destructive && (it.key == Key.Enter || it.key == Key.NumPadEnter)
    }
}
