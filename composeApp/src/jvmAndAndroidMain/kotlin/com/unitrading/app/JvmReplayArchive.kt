Collapse Folders in Explorer
package com.unitrading.app

import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

internal fun jvmReplayArchive(directory: File): KxzReplayArchive = jvmReplayArchive { name ->
    val file = directory.resolve(name).takeIf { it.isFile } ?: return@jvmReplayArchive null
    JvmReplayArchiveInput(FileInputStream(file), start = 0, length = file.length())
}

internal fun jvmReplayArchive(open: (String) -> KxzArchiveInput?): KxzReplayArchive =
    KxzReplayArchive({ name -> readArchiveIo { open(name) } }) { compressed, size ->
        readArchiveIo { JvmKxzCompression.decompress(compressed, size) }
    }

/** The window can be an entire desktop file or a stored, uncompressed Android APK asset. */
internal class JvmReplayArchiveInput(
    private val file: FileInputStream, private val start: Long, override val length: Long,
) : KxzArchiveInput {
    override fun read(offset: Long, size: Int): ByteArray = readArchiveIo {
        if (offset < 0 || size < 0 || offset > length - size) throw EOFException("Incomplete KXZ block")
        val data = ByteArray(size)
        val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) {
            if (file.channel.read(buffer, start + offset + buffer.position()) <= 0) throw EOFException("Incomplete KXZ block")
        }
        data
    }

    override fun close() = readArchiveIo { file.close() }
}

private inline fun <T> readArchiveIo(operation: () -> T): T = try {
    operation()
} catch (failure: IOException) {
    throw KxzArchiveIOException(failure)
}
