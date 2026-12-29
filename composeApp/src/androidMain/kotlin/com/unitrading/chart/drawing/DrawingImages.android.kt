package com.unitrading.chart.drawing

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberDrawingImagePicker(onResult: (ByteArray?) -> Unit): () -> Unit {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) current(null) else scope.launch {
            // Providers can return very large files without reporting a length.
            // Bound the stream itself and keep all reads off the UI thread.
            val data = withContext(Dispatchers.IO) {
                runCatching {
                    resolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0 || n > MAX_DRAWING_IMAGE_BYTES - out.size()) return@use null
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray().takeIf { it.isNotEmpty() }
                    }
                }.getOrNull()
            }
            current(data)
        }
    }
    return remember(launcher) { { launcher.launch("image/*") } }
}
