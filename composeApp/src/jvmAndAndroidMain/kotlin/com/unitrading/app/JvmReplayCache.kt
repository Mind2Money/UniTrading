package com.unitrading.app

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.SingleXZInputStream
import org.tukaani.xz.XZ
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

fun jvmReplayCache(directory: File, legacy: SnapshotStore): SnapshotStore =
    KxzReplayCacheStore(legacy, JvmReplayCacheFiles(directory), JvmKxzCompression)

internal object JvmKxzCompression : KxzCompression {
    override fun compress(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        XZOutputStream(output, LZMA2Options(3), XZ.CHECK_CRC32).use { it.write(bytes) }
        return output.toByteArray()
    }

    override fun decompress(bytes: ByteArray, size: Int): ByteArray {
        val raw = ByteArray(size)
        val compressed = ByteArrayInputStream(bytes)
        DataInputStream(SingleXZInputStream(compressed, 64 * 1024)).use {
            it.readFully(raw)
            require(it.read() == -1 && compressed.available() == 0)
        }
        return raw
    }
}

private class JvmReplayCacheFiles(private val directory: File) : ReplayCacheFiles {
    private fun file(key: String) = directory.resolve("$key.kxz")

    override fun keys(): List<String> = directory.list().orEmpty()
        .filter { it.endsWith(".kxz") }.map { it.removeSuffix(".kxz") }
    override fun size(key: String): Long? = file(key).takeIf { it.isFile }?.length()
    override fun read(key: String): ByteArray? = file(key).takeIf { it.isFile }?.readBytes()
    override fun delete(key: String) { Files.deleteIfExists(file(key).toPath()) }

    override fun write(key: String, value: ByteArray) {
        val target = file(key).toPath()
        Files.createDirectories(target.parent)
        val staging = Files.createTempFile(target.parent, "replay-", ".tmp")
        try {
            Files.write(staging, value)
            try {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staging)
        }
    }
}
