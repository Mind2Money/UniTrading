package com.unitrading.chart.drawing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.uikit.LocalUIViewController
import kotlinx.cinterop.ExperimentalForeignApi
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
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.darwin.NSObject
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
@Composable
internal actual fun rememberDrawingImagePicker(onResult: (ByteArray?) -> Unit): () -> Unit {
    val presenter = LocalUIViewController.current
    val current by rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    // UIKit holds the picker delegate weakly.
    var delegate by remember { mutableStateOf<UIDocumentPickerDelegateProtocol?>(null) }
    return remember(presenter) {
        pick@{
            if (delegate != null) return@pick
            val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeImage), asCopy = true)
            val handler = object : NSObject(), UIDocumentPickerDelegateProtocol {
                override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                    delegate = null
                    val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL ?: return
                    scope.launch {
                        current(withContext(Dispatchers.Default) { runCatching { readCommunityImage(url) }.getOrNull() })
                    }
                }

                override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                    delegate = null
                    current(null)
                }
            }
            delegate = handler
            picker.delegate = handler
            val top = generateSequence(presenter) { it.presentedViewController }.last()
            top.presentViewController(picker, animated = true, completion = null)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readCommunityImage(url: NSURL): ByteArray {
    val file = NSFileHandle.fileHandleForReadingFromURL(url, error = null) ?: error("无法读取该文件。")
    try {
        val data = file.readDataOfLength((MAX_DRAWING_IMAGE_BYTES + 1).toULong())
        val bytes = ByteArray(data.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        require(bytes.size in 1..MAX_DRAWING_IMAGE_BYTES)
        return bytes
    } finally {
        file.closeFile()
    }
}
