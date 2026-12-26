package com.unitrading.cloud

import com.unitrading.app.LicenseController
import com.unitrading.app.LicenseStatus
import com.unitrading.broker.CmeSnapshot
import com.unitrading.broker.CmeTradingCalendars
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.random.Random

private const val PACKET_LIMIT = 2 * 1024 * 1024
private const val JSON_LIMIT = 6 * 1024 * 1024

internal class CmeCalendarCache(directory: File, private val transport: CommunityTransport) {
    private val file = File(directory, "cme-calendar-v1.bin")

    internal fun decode(bytes: ByteArray): CmeSnapshot {
        require(bytes.size in 66..PACKET_LIMIT && bytes[64] == 10.toByte())
        val body = ByteArrayOutputStream()
        GZIPInputStream(bytes.inputStream(65, bytes.size - 65)).use { stream ->
            val buffer = ByteArray(16384)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                require(n <= JSON_LIMIT - body.size())
                body.write(buffer, 0, n)
            }
        }
        val raw = body.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
        require(hash == bytes.decodeToString(0, 64))
        return CmeTradingCalendars.parse(hash, raw.decodeToString(throwOnInvalidSequence = true))
    }

    fun restore(): Boolean {
        if (!file.isFile || file.length() !in 66L..PACKET_LIMIT.toLong()) return false
        CmeTradingCalendars.install(decode(file.readBytes()))
        return true
    }

    suspend fun refresh(): Boolean {
        val version = CmeTradingCalendars.snapshots.value.revision.takeIf { file.isFile }.orEmpty()
        val bytes = transport.post("cme-calendar", null, version.encodeToByteArray())
        if (version.isNotEmpty() && bytes.contentEquals("SAME".encodeToByteArray())) return false
        val next = decode(bytes)
        currentCoroutineContext().ensureActive()
        val directory = file.absoluteFile.parentFile!!
        directory.mkdirs()
        val tmp = File.createTempFile("cme-calendar-", ".tmp", directory)
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            CmeTradingCalendars.install(next)
        } finally {
            tmp.delete()
        }
        return true
    }
}

/** One worker per application. No community session, broker identifiers or activation key leave the device. */
suspend fun syncCmeCalendar(license: LicenseController, directory: File) {
    license.state.first { it.status == LicenseStatus.ACTIVE }
    CmeTradingCalendars.checking()
    try {
        runCmeSync(license, directory)
    } finally {
        if (CmeTradingCalendars.syncStatus.value.checking) CmeTradingCalendars.checked(false)
    }
}

private suspend fun runCmeSync(license: LicenseController, directory: File) =
    withContext(Dispatchers.IO) {
        val cache = CmeCalendarCache(directory, CommunityHttp)
        try {
            cache.restore()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            System.err.println("CME calendar cache rejected. Will request a full copy.")
        }
        while (isActive && license.state.value.status == LicenseStatus.ACTIVE) {
            CmeTradingCalendars.checking()
            val minutes = try {
                if (cache.refresh()) System.err.println("CME calendar updated " + CmeTradingCalendars.snapshots.value.revision.take(12))
                CmeTradingCalendars.checked(true)
                60L
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                CmeTradingCalendars.checked(false)
                System.err.println("CME calendar unavailable. Keeping the previous schedule. " + e.javaClass.simpleName)
                10L
            }
            delay(minutes * 60_000 + Random.nextLong(30_000))
        }
    }
