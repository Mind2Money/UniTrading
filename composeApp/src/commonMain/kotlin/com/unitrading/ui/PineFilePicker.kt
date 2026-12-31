package com.unitrading.ui

import androidx.compose.runtime.Composable
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH

internal const val MAX_PINE_FILE_BYTES = MAX_PINE_SOURCE_LENGTH * 4 + 3

internal fun isPineTextFile(name: String): Boolean =
    name.endsWith(".pine", ignoreCase = true) || name.endsWith(".txt", ignoreCase = true)

internal fun decodePineFile(name: String, bytes: ByteArray): String {
    require(isPineTextFile(name)) { "请选择 .pine 或 .txt 文本文件。" }
    require(bytes.size <= MAX_PINE_FILE_BYTES) { "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。" }
    val first = bytes.getOrNull(0)?.toInt()?.and(255)
    val second = bytes.getOrNull(1)?.toInt()?.and(255)
    val littleEndian = first == 255 && second == 254
    val bigEndian = first == 254 && second == 255
    val text = if (littleEndian || bigEndian) {
        require(bytes.size % 2 == 0) { "文件中的 UTF-16 文本不完整。" }
        buildString(bytes.size / 2 - 1) {
            for (offset in 2 until bytes.size step 2) {
                val a = bytes[offset].toInt() and 255
                val b = bytes[offset + 1].toInt() and 255
                append((if (littleEndian) a or (b shl 8) else (a shl 8) or b).toChar())
            }
        }
    } else {
        runCatching { bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF") }
            .getOrElse { throw IllegalArgumentException("请使用 UTF-8 或带 BOM 的 UTF-16 文本。") }
    }
    require(text.length <= MAX_PINE_SOURCE_LENGTH) { "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。" }
    require(text.isNotBlank()) { "文件中没有 Pine 源码。" }
    require('\u0000' !in text) { "请选择 Pine 文本文件。" }
    return text
}

@Composable
internal expect fun rememberPineFilePicker(onResult: (Result<String>) -> Unit): () -> Unit

internal data class PineImportFile(val name: String, val text: String = "", val error: String? = null) {
    companion object {
        fun read(name: String, result: Result<String>) = result.fold(
            { PineImportFile(name, it) },
            { PineImportFile(name, error = (it as? IllegalArgumentException)?.message ?: "无法读取该文件。") })
    }
}

internal class PineImportFiles(val choose: () -> Unit, val drop: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier)

@Composable
internal expect fun rememberPineImportFiles(multiple: Boolean, enabled: Boolean, hover: (Boolean) -> Unit,
                                            receive: (List<PineImportFile>) -> Unit): PineImportFiles
