package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

@Composable
internal fun PhonePanelScale(phone: Boolean, scale: Float, content: @Composable () -> Unit) {
    if (!phone) {
        content()
        return
    }
    val base = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(base.density * scale, base.fontScale), content = content)
}
