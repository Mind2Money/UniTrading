package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.unitrading.chart.ToolbarChip

internal class CommunityActions(val account: () -> Unit, val layouts: (String) -> Unit) {
    var anchored: ((String, Rect) -> Unit)? = null
    var mobile = false
    var linkWarning by mutableStateOf(false)
    var forgetLocal: ((String) -> Unit)? = null
    var menu: (@Composable (String, () -> Unit, () -> Unit) -> Unit)? = null
    var localNames by mutableStateOf<Map<String,String>>(emptyMap())
    var pine: CommunityPine? = null
    var drawingTemplates: com.unitrading.chart.drawing.AccountDrawingTemplates? = null
    var focusTab: ((String) -> Boolean)? = null
    var catalog: LayoutCatalog? = null
    var names by mutableStateOf<Map<String,String>>(emptyMap())
}

@Composable
internal fun CommunityLayoutButton(actions: CommunityActions, workspace: String) {
    val anchor = remember { mutableStateOf(Rect.Zero) }
    val name = actions.names[workspace] ?: actions.localNames[workspace]
    DeviceMenuAnchor(actions,workspace,{
        actions.anchored?.invoke(workspace, anchor.value) ?: actions.layouts(workspace)
    }) { launch ->
    ToolbarChip(if (actions.linkWarning) "布局绑定未保存" else name ?: "布局设置", launch, "chart-layout-settings", Modifier.widthIn(max = 198.dp).onGloballyPositioned { anchor.value = it.boundsInWindow() },
        active = name != null, leading = AppIcons.Folder, trailing = if (name != null) AppIcons.ExpandMore else null)
    }
}

@Composable
internal fun DeviceMenuAnchor(actions: CommunityActions, tab: String, cloud: () -> Unit, content: @Composable (() -> Unit) -> Unit) {
    var open by remember(actions,tab) { mutableStateOf(false) }
    Box {
        content { if (actions.menu == null) cloud() else open = true }
        if (open) actions.menu?.invoke(tab,{ open = false },{ open = false; cloud() })
    }
}
internal val LocalCommunity = staticCompositionLocalOf<CommunityActions?> { null }
