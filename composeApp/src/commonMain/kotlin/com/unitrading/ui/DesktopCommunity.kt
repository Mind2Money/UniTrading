package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material3.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import com.unitrading.app.UiLanguage

internal class CommunityActions(val account: () -> Unit, val layouts: (String) -> Unit) {
    var saveLayout: ((String) -> Unit)? = null
    var observe: (suspend (String,(Boolean) -> Unit) -> Unit)? = null
    var anchored: ((String, Rect) -> Unit)? = null
    val progress = mutableStateMapOf<String,Triple<String,Long,String>>()
    fun layoutSaving(tab: String, title: String, epoch: Long, status: String) {
        if (drawingTemplates?.session?.invoke() != epoch) return
        if (status.isEmpty()) progress.remove(tab) else progress[tab] = Triple(title,epoch,status)
    }
    var aliasRequest by mutableStateOf<AliasRequest?>(null)
    var aliasSync: (suspend (Long, Boolean, AliasSelector) -> Int)? = null
    var mobile = false
    var socialOnly = false
    var linkWarning by mutableStateOf(false)
    var forgetLocal: ((String) -> Unit)? = null
    var menu: (@Composable (String, () -> Unit, () -> Unit) -> Unit)? = null
    var localNames by mutableStateOf<Map<String,String>>(emptyMap())
    var reportRenderer: ReportRenderer? = null
    var authorName: (() -> String)? = null
    var pine: CommunityPine? = null
    var drawingTemplates: com.unitrading.chart.drawing.AccountDrawingTemplates? = null
    var focusTab: ((String) -> Boolean)? = null
    var catalog: LayoutCatalog? = null
    var names by mutableStateOf<Map<String,String>>(emptyMap())
}

@Composable
internal fun PhoneCommunityLayoutButton(actions: CommunityActions, workspace: String) {
    DeviceMenuAnchor(actions, workspace, { actions.layouts(workspace) }) { open ->
        val label = LocalLanguage.current.render("布局设置")
        IconButton(open, Modifier.size(44.dp).testTag("chart-layout-settings")
            .semantics { contentDescription = label }) {
            LayoutIndicator(phone = true)
        }
    }
}

@Composable
internal fun CommunityLayoutButton(actions: CommunityActions, workspace: String) {
    val anchor = remember { mutableStateOf(Rect.Zero) }
    val name = actions.names[workspace] ?: actions.localNames[workspace]
    DeviceMenuAnchor(actions,workspace,{
        actions.anchored?.invoke(workspace, anchor.value) ?: actions.layouts(workspace)
    }) { launch ->
        val scheme = MaterialTheme.colorScheme
        val state = LocalLayoutStatus.current
        AdaptiveChartChip(name ?: reviewText("布局管理", "Layouts"), launch, {
            if (name == null || LocalCloseChartTools.current != null) LocalizedText(if (desktopReview) reviewText("布局管理", "Layouts") else "布局设置", maxLines = 1)
            else Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }, Modifier.widthIn(max = 198.dp).testTag("chart-layout-settings")
            .onGloballyPositioned { anchor.value = it.boundsInWindow() },
            leadingIcon = { LayoutIndicator() },
            trailingIcon = if (name != null) { { Icon(AppIcons.ExpandMore,null,Modifier.size(16.dp)) } } else null,
            colors = AssistChipDefaults.assistChipColors(containerColor = if (name != null) scheme.secondaryContainer else toolbarSurface(scheme.surfaceContainerHigh),
                labelColor = if (name != null) scheme.onSecondaryContainer else scheme.onSurface),
            border = if (state.isEmpty()) BorderStroke(1.dp,scheme.outlineVariant) else BorderStroke(1.5.dp,layoutTint(state)))
    }
}

private val LocalLayoutStatus = compositionLocalOf { "" }

@Composable
private fun layoutTint(state: String): Color {
    val scheme = MaterialTheme.colorScheme
    return when (state) {
        "unsaved" -> if (scheme.surface.luminance() < .45f) Color(0xFFFFBD55) else Color(0xFFB65B00)
        "saving" -> scheme.primary
        "failed", "link" -> scheme.error
        else -> scheme.onSurfaceVariant
    }
}

@Composable
internal fun LayoutIndicator(phone: Boolean = false) {
    val status = LocalLayoutStatus.current
    val tint = layoutTint(status)
    val size = if (phone) 22.dp else 18.dp
    val modifier = Modifier.size(size).then(if (status.isEmpty()) Modifier else Modifier.testTag("layout-$status"))
    when (status) {
        "saving" -> CircularProgressIndicator(modifier,color = tint,strokeWidth = 2.dp)
        "failed", "link" -> Icon(AppIcons.ErrorOutline,null,modifier,tint)
        "unsaved" -> Icon(AppIcons.Edit,null,modifier,tint)
        else -> Icon(AppIcons.Folder,null,modifier,tint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceMenuAnchor(actions: CommunityActions, tab: String, cloud: () -> Unit, content: @Composable (() -> Unit) -> Unit) {
    var open by remember(actions,tab) { mutableStateOf(false) }
    val linked = actions.names[tab]
    val local = actions.localNames[tab]
    var dirty by remember(actions,tab,linked,local) { mutableStateOf(false) }
    LaunchedEffect(actions,tab,linked,local) {
        if (linked != null || local != null) actions.observe?.invoke(tab) { dirty = it }
    }
    Box {
        val progress = actions.progress[tab]?.takeIf { it.first == linked && it.second == actions.drawingTemplates?.session?.invoke() }
        val status = if (actions.linkWarning) "link" else progress?.third ?: if (dirty) "unsaved" else ""
        val en = LocalLanguage.current == UiLanguage.ENGLISH
        val hint = when (status) {
            "link" -> if (en) "Layout link not saved" else "布局绑定未保存"
            "unsaved" -> if (en) "Unsaved layout changes" else "布局改动未保存"
            "saving" -> if (en) "Saving layout…" else "正在保存布局…"
            "failed" -> if (en) "Save failed. Open layouts to retry." else "保存失败，打开布局菜单重试"
            else -> if (LocalChartIcons.current) listOfNotNull(reviewText("布局管理", "Layouts"), linked ?: local).joinToString(" · ")
                else if (en) "Layout settings" else "布局设置"
        }
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
            { PlainTooltip { Text(hint) } }, rememberTooltipState(),focusable = false) {
            CompositionLocalProvider(LocalLayoutStatus provides status) {
                Box(Modifier.semantics { if (status.isNotEmpty()) stateDescription = hint }) {
                    content { if (actions.menu == null) cloud() else open = true }
                }
            }
        }
        if (open) actions.menu?.invoke(tab,{ open = false },{ open = false; cloud() })
    }
}
internal val LocalCommunity = staticCompositionLocalOf<CommunityActions?> { null }
