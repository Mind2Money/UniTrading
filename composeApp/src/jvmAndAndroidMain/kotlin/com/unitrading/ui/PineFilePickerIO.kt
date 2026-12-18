package com.unitrading.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal fun InputStream.readPineFileBytes() = readBoundedBytes(MAX_PINE_FILE_BYTES)

internal fun InputStream.readBoundedBytes(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (output.size() <= limit) {
        val count = read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
        if (count <= 0) break
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
