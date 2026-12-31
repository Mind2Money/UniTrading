package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.app.HelpManual
import com.unitrading.app.HelpProgress
import com.unitrading.app.HelpTopic
import com.unitrading.app.readHelpManual
import kotlinx.coroutines.CancellationException

/** Transient navigation per workspace. Never changes the saved market, order or chart layout. */
internal class WorkspaceHelpState(
    val progress: HelpProgress,
    val load: suspend () -> HelpManual = ::readHelpManual,
) {
    var visible by mutableStateOf(false)
        private set
    var mounted = false
    var expanded by mutableStateOf(false)
    var focusSearch by mutableStateOf(false)
    var book by mutableStateOf<HelpManual?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var last by mutableStateOf<String?>(null)
        private set
    var current by mutableStateOf<String?>(null)
        private set
    // Only an explicit navigation request resets the article scroll position.
    var navigation by mutableIntStateOf(0)
        private set
    var contents by mutableStateOf(false)
    var query by mutableStateOf("")
        private set
    var returnQuery by mutableStateOf("")
        private set

    private val relatedPath = mutableStateListOf<String>()
    val hasPreviousTopic get() = relatedPath.isNotEmpty()

    fun follow(id: String) {
        if (book?.find(id) == null || id == current) return
        current?.let { relatedPath.add(it) }
        read(id)
    }

    suspend fun ensureBook() {
        if (book != null) return
        failed = false
        try {
            val manual = load()
            last = manual.find(progress.read())?.id
            book = manual
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }

    fun close() {
        visible = false
        focusSearch = false
        expanded = false
    }
    fun toggle() { if (visible) close() else visible = true }
    fun home() = search("")
    fun search(text: String) {
        relatedPath.clear()
        current = null
        query = text
        returnQuery = ""
        contents = false
    }
    fun read(id: String, linked: Boolean = false) {
        if (linked) {
            relatedPath.clear()
            returnQuery = ""
        } else if (query.isNotBlank()) returnQuery = query
        query = ""
        current = id
        navigation++
        contents = false
        visible = true
    }
    suspend fun record(topic: HelpTopic) {
        if (current?.substringBefore("-") == topic.chapter.id) current = topic.id
        last = topic.id
        progress.save(topic.id)
    }
    fun back() {
        when {
            contents -> contents = false
            hasPreviousTopic -> read(relatedPath.removeAt(relatedPath.lastIndex))
            current != null -> search(returnQuery)
            query.isNotEmpty() -> home()
            expanded -> expanded = false
            else -> close()
        }
    }
    fun key(event: KeyEvent): Boolean {
        if (!mounted || event.type != KeyEventType.KeyDown || event.isCtrlPressed ||
            event.isAltPressed || event.isMetaPressed || event.isShiftPressed) return false
        when {
            event.key == Key.F1 -> { visible = true; focusSearch = true }
            visible && event.key == Key.Escape -> back()
            else -> return false
        }
        return true
    }
}

internal val LocalWorkspaceHelp = staticCompositionLocalOf<WorkspaceHelpState?> { null }

internal data class HelpPlacement(val width: Dp, val docked: Boolean)

internal fun helpPlacement(
    available: Dp, orderWidth: Dp, tablet: Boolean, drawer: Boolean, flow: Boolean, expanded: Boolean,
): HelpPlacement {
    val reserve = if (tablet || flow) 488.dp else 380.dp
    val preferred = if (tablet) 360.dp else 400.dp
    val room = available - orderWidth - reserve
    val dock = !drawer && !expanded && room >= 320.dp
    val width = when {
        dock -> minOf(preferred, room)
        expanded -> 820.dp
        else -> preferred
    }
    return HelpPlacement(width.coerceIn(0.dp, available.coerceAtLeast(0.dp)), dock)
}

@Composable
internal fun HelpShortcut(id: String, tag: String, size: Dp, title: String) {
    val state = LocalWorkspaceHelp.current ?: return
    ActionIcon(WorkspaceIcons.help, title, tag, Modifier.size(size), iconSize = 18.dp,
        tint = TradingColors.Muted) { state.read(id, linked = true) }
}

/** Leave the badge's original protection editor untouched. The separate action is read-only. */
@Composable
internal fun ProtectionHelp(status: ExitState) {
    val state = LocalWorkspaceHelp.current ?: return
    val topic = when (status) {
        ExitState.SIZE -> "09-13"
        ExitState.VERIFY -> "09-14"
        else -> return
    }
    TextButton({ state.read(topic, linked = true) }, Modifier.testTag("help-protection-$topic")) {
        Text(if (status == ExitState.SIZE) reviewText("查看帮助 · 排查数量不符", "Help · Size mismatch")
            else reviewText("查看帮助 · 核对保护状态", "Help · Verify protection"))
    }
}

internal val LocalManualProgress = staticCompositionLocalOf<HelpProgress?> { null }

/** A modal tool owns its focus, so show the reader above the tool and keep its unsaved fields mounted. */
@Composable
internal fun ModalHelpButton(id: String, tag: String, title: String, label: String? = null) {
    ModalHelp(id) { tablet, show ->
        if (label != null) {
            TextButton({ show() }, Modifier.height(34.dp).testTag(tag), contentPadding = PaddingValues(horizontal = 6.dp)) {
                Icon(WorkspaceIcons.help, title, Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text(label, style = MaterialTheme.typography.labelMedium)
            }
        } else ActionIcon(WorkspaceIcons.help, title, tag, Modifier.size(if (tablet) 44.dp else 36.dp),
            iconSize = 18.dp, tint = TradingColors.Muted) { show() }
    }
}

@Composable
internal fun ModalHelp(id: String, trigger: @Composable (tablet: Boolean, show: () -> Unit) -> Unit) {
    val progress = LocalManualProgress.current ?: return
    val tablet = LocalTabletWorkspace.current
    if (!desktopReview && !tablet) return
    var open by remember { mutableStateOf(false) }
    trigger(tablet) { open = true }
    if (open) {
        val help = remember(progress, id) { WorkspaceHelpState(progress).apply { read(id, linked = true) } }
        if (!help.visible) {
            LaunchedEffect(help) { open = false }
            return
        }
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.padding(12.dp).widthIn(max = if (help.expanded) 820.dp else 480.dp)
                .heightIn(max = 780.dp).fillMaxSize().testTag("modal-help-center"),
                shape = RoundedCornerShape(14.dp), color = TradingColors.Surface) {
                HelpCenter(help, tablet, Modifier.fillMaxSize())
            }
        }
    }
}
