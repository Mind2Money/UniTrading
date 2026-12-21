package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.unitrading.chart.ToolbarChip

internal class CommunityActions(val account: () -> Unit, val layouts: (String) -> Unit) {
    var anchored: ((String, Rect) -> Unit)? = null
    var mobile = false
}

@Composable
internal fun CommunityLayoutButton(actions: CommunityActions, workspace: String) {
    val anchor = remember { mutableStateOf(Rect.Zero) }
    ToolbarChip("布局设置", {
        actions.anchored?.invoke(workspace, anchor.value) ?: actions.layouts(workspace)
    }, "chart-layout-settings", Modifier.onGloballyPositioned { anchor.value = it.boundsInWindow() }, leading = AppIcons.Folder)
}
internal val LocalCommunity = staticCompositionLocalOf<CommunityActions?> { null }
