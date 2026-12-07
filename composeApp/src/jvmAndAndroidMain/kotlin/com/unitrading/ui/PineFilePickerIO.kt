package com.unitrading.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal fun InputStream.readPineFileBytes(): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (output.size() <= MAX_PINE_FILE_BYTES) {
        val count = read(buffer, 0, minOf(buffer.size, MAX_PINE_FILE_BYTES + 1 - output.size()))
        if (count <= 0) break
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
