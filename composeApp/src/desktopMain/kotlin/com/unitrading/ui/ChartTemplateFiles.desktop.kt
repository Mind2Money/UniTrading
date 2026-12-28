package com.unitrading.ui

import com.unitrading.app.TEMPLATE_FILE_LIMIT

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.io.File

@Composable
internal actual fun rememberTemplateFiles(onRead: (Result<ByteArray>) -> Unit, onWrite: (Result<Unit>) -> Unit): TemplateFiles {
    val read by rememberUpdatedState(onRead)
    val write by rememberUpdatedState(onWrite)
    val scope = rememberCoroutineScope()
    val language = LocalLanguage.current
    val statement = LocalStatementPicker.current
    fun choose(mode: Int): File? {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        val title = language.render(if (mode == FileDialog.SAVE) "导出当前图表" else if (statement) "导入对账单 CSV" else "导入模板")
        val dialog = if (owner is Dialog) FileDialog(owner, title, mode) else FileDialog(owner as? Frame, title, mode)
        return try {
            if (mode == FileDialog.SAVE) dialog.file = "UniTrading-chart.json"
            dialog.isVisible = true
            dialog.file?.let { File(dialog.directory, it) }
        } finally { dialog.dispose() }
    }
    return TemplateFiles({
        choose(FileDialog.LOAD)?.let { file ->
            scope.launch { read(withContext(Dispatchers.IO) {
                runCatching { file.inputStream().use { it.readBoundedBytes(TEMPLATE_FILE_LIMIT) } }
            }) }
        }
    }, { bytes ->
        choose(FileDialog.SAVE)?.let { file ->
            scope.launch { write(withContext(Dispatchers.IO) {
                runCatching { file.writeBytes(bytes) }
            }) }
        }
    })
}
