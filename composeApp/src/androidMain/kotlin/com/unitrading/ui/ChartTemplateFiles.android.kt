package com.unitrading.ui

import com.unitrading.app.TEMPLATE_FILE_LIMIT

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
internal actual fun rememberTemplateFiles(onRead: (Result<ByteArray>) -> Unit, onWrite: (Result<Unit>) -> Unit): TemplateFiles {
    val read by rememberUpdatedState(onRead)
    val write by rememberUpdatedState(onWrite)
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { read(withContext(Dispatchers.IO) {
            runCatching { checkNotNull(resolver.openInputStream(uri)).use { it.readBoundedBytes(TEMPLATE_FILE_LIMIT) } }
        }) }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val bytes = pending
        pending = null
        if (uri != null) scope.launch { write(withContext(Dispatchers.IO) {
            runCatching {
                checkNotNull(bytes)
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            }
        }) }
    }
    return TemplateFiles({ open.launch(arrayOf("*/*")) }, { bytes ->
        pending = bytes
        save.launch("UniTrading-chart.json")
    })
}
