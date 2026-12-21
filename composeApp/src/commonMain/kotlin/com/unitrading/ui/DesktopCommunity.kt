package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    var observe: (suspend (String,(Boolean) -> Unit) -> Unit)? = null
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
    val linked = actions.names[tab]
    var dirty by remember(actions,tab,linked) { mutableStateOf(false) }
    LaunchedEffect(actions,tab,linked) {
        if (linked != null) actions.observe?.invoke(tab) { dirty = it }
    }
    Box {
        content { if (actions.menu == null) cloud() else open = true }
        if (dirty) Box(Modifier.align(Alignment.TopEnd).offset(x = (-3).dp,y = 3.dp).size(10.dp)
            .background(MaterialTheme.colorScheme.surface,CircleShape).padding(1.5.dp)
            .background(Color(0xFFED9D23),CircleShape).testTag("layout-unsaved")
            .semantics { stateDescription = "云布局有未保存的修改" })
        if (open) actions.menu?.invoke(tab,{ open = false },{ open = false; cloud() })
    }
}
internal val LocalCommunity = staticCompositionLocalOf<CommunityActions?> { null }
