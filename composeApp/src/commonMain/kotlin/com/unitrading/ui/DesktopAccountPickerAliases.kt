package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.AccountAliases
import com.unitrading.app.AccountAliasesController
import com.unitrading.broker.BrokerPlugin
import kotlinx.coroutines.*

internal class PickerEdit(val login: BrokerPlugin, val child: String?, val original: String, current: String?) {
    var text by mutableStateOf(TextFieldValue(current.orEmpty(), TextRange(0, current.orEmpty().length)))
}

/** Kept by the toolbar, not the popup. Closing the popup cannot cancel a pending cloud write. */
internal class PickerAliases(
    val controller: AccountAliasesController,
    private val community: CommunityActions?,
    private val scope: CoroutineScope,
    private val en: Boolean,
) {
    private fun t(zh: String, english: String) = if (en) english else zh
    var edit by mutableStateOf<PickerEdit?>(null)
    var busy by mutableStateOf(false)
        private set
    var note by mutableStateOf("")
        private set
    var isError by mutableStateOf(false)
        private set
    var dirty by mutableStateOf(false)
        private set
    var signIn by mutableStateOf(false)
        private set
    private var restore by mutableStateOf<(suspend () -> Boolean)?>(null)
    val canUndo get() = restore != null
    private var timeout: Job? = null
    fun dismissNote() {
        timeout?.cancel()
        restore = null
        signIn = false
        note = ""
    }
    private fun message(text: String, error: Boolean = false, undo: (suspend () -> Boolean)? = null) {
        dismissNote()
        isError = error
        note = text
        restore = undo
        if (!error) timeout = scope.launch {
            delay(if (undo != null) 10000 else 2800)
            dismissNote()
        }
    }
    fun start(login: BrokerPlugin, child: String?, original: String) {
        if (busy) return
        dismissNote()
        val names = controller.aliases.value
        val id = login.descriptor.id
        edit = PickerEdit(login, child, original, if (child == null) names.logins[id] else names.accounts[id]?.get(child))
    }
    private suspend fun commit(): Boolean {
        val pending = edit ?: return true
        val id = pending.login.descriptor.id
        val name = pending.text.text.trim()
        val ok = if (pending.child == null) controller.setLogin(id, name)
            else controller.setAccount(id, pending.child, name)
        if (!ok) {
            message(t("账户别名保存失败，别名未变更。", "Could not save alias. Try again."), true)
            return false
        }
        if (pending.child != null && name.isNotEmpty()) dirty = true
        edit = null
        return true
    }
    private fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        dismissNote()
        scope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message(t("同步失败，请检查社区登录和网络后重试", "Sync failed. Check your sign-in and connection."), true) }
            finally { busy = false }
        }
    }
    fun saveEdit() = runAction { commit() }
    fun undo() {
        val action = restore ?: return
        runAction {
            if (action()) message(t("已撤销加载", "Load undone"))
            else message(t("别名或登录状态已变化，未覆盖当前别名", "Aliases or sign-in changed. No names were overwritten."), true)
        }
    }
    fun sync(save: Boolean) = runAction {
        // A single click on Upload also commits an unfinished row edit to local storage first.
        if (!commit()) return@runAction
        val sync = community?.aliasSync
        val session = community?.drawingTemplates?.session
        val epoch = session?.invoke()
        if (sync == null || session == null || epoch == null) {
            message(t("登录社区后可同步子账户别名", "Sign in to sync subaccount aliases"), true)
            signIn = community != null
            return@runAction
        }
        val before = dirty
        var changes = emptyList<AliasChange>()
        val count = sync(epoch, save) { rows ->
            changes = rows.toList()
            rows.map { it.key }.toSet()
        }
        if (session() != epoch || count < 0) {
            message(t("登录状态已变化，请重新同步", "Session changed. Please sync again."), true)
            return@runAction
        }
        when {
            count == 0 -> message(if (save) t("没有可上传的非空子账户别名", "No non-empty subaccount aliases to save")
                else t("没有需要更新的匹配别名", "No matching aliases need updating"))
            save -> {
                dirty = false
                message(t("已保存 $count 个子账户别名到云端", "Saved $count aliases to the cloud"))
            }
            else -> {
                val undoItems = changes.associate { it.key to (it.local to it.cloud) }
                message(t("已从云端加载 $count 个别名", "Loaded $count aliases from the cloud"), undo = {
                    val ok = undoItems.size == count && controller.undoLoad(undoItems) { session() == epoch }
                    if (ok) dirty = before
                    ok
                })
            }
        }
    }
    fun login() { community?.account?.invoke() }
    fun preference(update: suspend () -> Boolean) {
        scope.launch { if (!update()) message(t("快捷栏设置保存失败", "Could not save picker settings"), true) }
    }
}

@Composable
internal fun PickerAliasInput(state: PickerAliases, edit: PickerEdit, modifier: Modifier) {
    val colors = TradingColors
    val focus = remember(edit) { FocusRequester() }
    LaunchedEffect(edit) { focus.requestFocus() }
    BasicTextField(edit.text, { field ->
        if (field.text.length <= AccountAliases.MAX_LENGTH && field.text.none { it.isISOControl() }) edit.text = field
    }, modifier.height(29.dp).focusRequester(focus).testTag("alias-field")
        .border(1.dp, colors.Accent, RoundedCornerShape(6.dp))
        .background(colors.Surface, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp),
        enabled = !state.busy, singleLine = true, cursorBrush = SolidColor(colors.Accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { state.saveEdit() }),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.Ink, fontWeight = FontWeight.Medium),
        decorationBox = { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (edit.text.text.isEmpty()) Text(edit.original, color = colors.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                input()
            }
        })
}

@Composable
internal fun PickerEditActions(state: PickerAliases) {
    val colors = TradingColors
    Box(Modifier.size(30.dp).clip(RoundedCornerShape(7.dp)).background(colors.Accent).testTag("alias-save")
        .clickable(enabled = !state.busy, role = Role.Button, onClick = state::saveEdit), contentAlignment = Alignment.Center) {
        Icon(AppIcons.Check, reviewText("保存到本机", "Save locally"), Modifier.size(17.dp), tint = colors.Surface)
    }
    Box(Modifier.size(29.dp).clip(RoundedCornerShape(7.dp)).testTag("alias-cancel")
        .clickable(enabled = !state.busy, role = Role.Button) { state.edit = null }, contentAlignment = Alignment.Center) {
        Icon(AppIcons.Close, reviewText("取消", "Cancel"), Modifier.size(16.dp), tint = colors.Muted)
    }
}

@Composable
internal fun PickerSyncStatus(state: PickerAliases, close: () -> Unit) {
    val colors = TradingColors
    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = colors.Accent)
    if (state.note.isEmpty()) return
    Row(Modifier.fillMaxWidth().background(colors.Shell).padding(horizontal = 13.dp, vertical = 5.dp)
        .testTag("picker-alias-status"), verticalAlignment = Alignment.CenterVertically) {
        Text(state.note, Modifier.weight(1f), color = if (state.isError) colors.Loss else colors.Ink, fontSize = 13.sp, lineHeight = 18.sp)
        if (state.signIn || state.canUndo) Text(
            if (state.signIn) reviewText("登录社区", "Sign in") else reviewText("撤销", "Undo"),
            Modifier.testTag("picker-alias-action").clickable(enabled = !state.busy) {
                if (state.signIn) { close(); state.dismissNote(); state.login() } else state.undo()
            }.padding(horizontal = 8.dp, vertical = 4.dp), fontSize = 13.sp, color = colors.Accent, fontWeight = FontWeight.SemiBold)
        IconButton(state::dismissNote, Modifier.size(26.dp)) {
            Icon(AppIcons.Close, reviewText("关闭提示", "Dismiss"), Modifier.size(15.dp), tint = colors.Muted)
        }
    }
}
