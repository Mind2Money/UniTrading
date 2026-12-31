package com.unitrading.ui

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberPineFilePicker(onResult: (Result<String>) -> Unit): () -> Unit {
    val resolver = LocalContext.current.contentResolver
    val current by rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            current(withContext(Dispatchers.IO) {
                runCatching {
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        ?: uri.lastPathSegment.orEmpty()
                    val bytes = resolver.openInputStream(uri)?.use { it.readPineFileBytes() }
                        ?: error("无法读取该文件。")
                    decodePineFile(name, bytes)
                }
            })
        }
    }
    // File providers frequently label .pine as application/octet-stream.
    return remember(launcher) { { launcher.launch(arrayOf("*/*")) } }
}

@Composable
internal actual fun rememberPineImportFiles(multiple: Boolean, enabled: Boolean, hover: (Boolean) -> Unit,
                                            receive: (List<PineImportFile>) -> Unit): PineImportFiles =
    PineImportFiles(rememberPineFilePicker { if (enabled) receive(listOf(PineImportFile.read("Pine Script", it))) })
