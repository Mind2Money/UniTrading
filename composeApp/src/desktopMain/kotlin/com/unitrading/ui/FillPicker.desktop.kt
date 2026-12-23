package com.unitrading.ui

import com.unitrading.app.ImportedClip
import com.unitrading.app.MAX_FILL_BYTES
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
internal actual fun rememberFillPicker(onResult: (Result<ImportedClip>) -> Unit): () -> Unit {
    val current by rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    return remember {
        pick@{
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            val title = "成交音效 · WAV / MP3"
            val dialog = if (owner is Dialog) FileDialog(owner, title, FileDialog.LOAD)
                else FileDialog(owner as? Frame, title, FileDialog.LOAD)
            val file = try {
                dialog.setFilenameFilter { _, name -> name.endsWith(".wav", true) || name.endsWith(".mp3", true) }
                dialog.isVisible = true
                dialog.file?.let { File(dialog.directory, it) }
            } finally {
                dialog.dispose()
            } ?: return@pick
            scope.launch {
                current(withContext(Dispatchers.IO) {
                    runCatching { ImportedClip(file.name, file.inputStream().use { it.readBoundedBytes(MAX_FILL_BYTES) }) }
                })
            }
        }
    }
}
