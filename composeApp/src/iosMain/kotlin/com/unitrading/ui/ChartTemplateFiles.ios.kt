package com.unitrading.ui

import com.unitrading.app.TEMPLATE_FILE_LIMIT

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.uikit.LocalUIViewController
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileHandle
import platform.Foundation.NSURL
import platform.Foundation.closeFile
import platform.Foundation.fileHandleForReadingFromURL
import platform.Foundation.readDataOfLength
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import platform.posix.memcpy

import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
@Composable
internal actual fun rememberTemplateFiles(onRead: (Result<ByteArray>) -> Unit, onWrite: (Result<Unit>) -> Unit): TemplateFiles {
    val read by rememberUpdatedState(onRead)
    val write by rememberUpdatedState(onWrite)
    val scope = rememberCoroutineScope()
    val presenter = LocalUIViewController.current
    var delegate by remember { mutableStateOf<UIDocumentPickerDelegateProtocol?>(null) }
    fun choose(path: String?) {
        val picker = if (path == null)
            UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeData), asCopy = true)
        else UIDocumentPickerViewController(forExportingURLs = listOf(NSURL.fileURLWithPath(path)), asCopy = true)
        fun finish() {
            delegate = null
            if (path != null) NSFileManager.defaultManager.removeItemAtPath(path, error = null)
        }
        val handler = object : NSObject(), UIDocumentPickerDelegateProtocol {
            override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                finish()
                if (path != null) { write(Result.success(Unit)); return }
                val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL ?: return
                scope.launch { read(withContext(Dispatchers.Default) { runCatching { readChartDocument(url) } }) }
            }
            override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = finish()
        }
        delegate = handler
        picker.delegate = handler
        generateSequence(presenter) { it.presentedViewController }.last()
            .presentViewController(picker, animated = true, completion = null)
    }
    return TemplateFiles({ if (delegate == null) choose(null) }, { bytes ->
        if (delegate == null) scope.launch {
            val path = NSTemporaryDirectory() + "/UniTrading-" + NSUUID().UUIDString + ".json"
            val result = withContext(Dispatchers.Default) { runCatching {
                val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
                check(data.writeToFile(path, atomically = true))
            } }
            if (result.isSuccess) choose(path) else write(result)
        }
    })
}

@OptIn(ExperimentalForeignApi::class)
private fun readChartDocument(url: NSURL): ByteArray {
    val file = NSFileHandle.fileHandleForReadingFromURL(url, error = null) ?: error("无法读取该文件。")
    try {
        val data = file.readDataOfLength((TEMPLATE_FILE_LIMIT + 1).toULong())
        val bytes = ByteArray(data.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return bytes
    } finally {
        file.closeFile()
    }
}
