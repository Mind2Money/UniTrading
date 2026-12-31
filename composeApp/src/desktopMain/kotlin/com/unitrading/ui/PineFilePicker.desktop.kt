package com.unitrading.ui

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.datatransfer.DataFlavor
import java.io.File

private fun selectPineFiles(multiple: Boolean): List<File> {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
    val title = "导入 Pine 源码"
    val dialog = if (owner is Dialog) FileDialog(owner, title, FileDialog.LOAD)
        else FileDialog(owner as? Frame, title, FileDialog.LOAD)
    return try {
        dialog.setFilenameFilter { _, name -> isPineTextFile(name) }
        dialog.isMultipleMode = multiple
        dialog.isVisible = true
        dialog.files.toList().ifEmpty { dialog.file?.let { listOf(File(dialog.directory, it)) }.orEmpty() }
    } finally {
        dialog.dispose()
    }
}

private fun readLocalPine(file: File): Result<String> = runCatching {
    require(isPineTextFile(file.name) && file.isFile) { "请选择 .pine 或 .txt 文本文件。" }
    decodePineFile(file.name, file.inputStream().use { it.readPineFileBytes() })
}

@Composable
internal actual fun rememberPineFilePicker(onResult: (Result<String>) -> Unit): () -> Unit {
    val current by rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    return remember {
        pick@{
            val file = selectPineFiles(false).firstOrNull() ?: return@pick
            scope.launch { current(withContext(Dispatchers.IO) { readLocalPine(file) }) }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal actual fun rememberPineImportFiles(multiple: Boolean, enabled: Boolean, hover: (Boolean) -> Unit,
                                            receive: (List<PineImportFile>) -> Unit): PineImportFiles {
    val accept by rememberUpdatedState(enabled)
    val onHover by rememberUpdatedState(hover)
    val onFiles by rememberUpdatedState(receive)
    val scope = rememberCoroutineScope()
    return remember(multiple) {
        fun load(files: List<File>) {
            if (files.isEmpty() || !accept) return
            val selected = if (multiple) files else files.take(1)
            scope.launch {
                val rows = withContext(Dispatchers.IO) { selected.map { PineImportFile.read(it.name, readLocalPine(it)) } }
                if (accept) onFiles(rows)
            }
        }
        val flavor = DataFlavor.javaFileListFlavor
        val target = object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = onHover(true)
            override fun onExited(event: DragAndDropEvent) = onHover(false)
            override fun onEnded(event: DragAndDropEvent) = onHover(false)
            override fun onDrop(event: DragAndDropEvent): Boolean {
                onHover(false)
                if (!accept) return false
                // Obtain the native transferable before AWT ends the drag. File IO runs off the UI thread.
                val files = runCatching { event.awtTransferable.getTransferData(flavor) as? List<*> }
                    .getOrNull()?.filterIsInstance<File>().orEmpty()
                load(files)
                return files.isNotEmpty()
            }
        }
        PineImportFiles({ load(selectPineFiles(multiple)) }, Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { accept && it.awtTransferable.isDataFlavorSupported(flavor) }, target = target))
    }
}
