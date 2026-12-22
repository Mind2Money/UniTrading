package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

internal val LocalPhonePanel = staticCompositionLocalOf { false }

@Composable
internal fun PhonePanelScale(phone: Boolean, scale: Float, content: @Composable () -> Unit) {
    if (!phone) {
        content()
        return
    }
    val base = LocalDensity.current
    CompositionLocalProvider(
        LocalPhonePanel provides true,
        LocalDensity provides Density(base.density * scale, base.fontScale),
        content = content,
    )
}
