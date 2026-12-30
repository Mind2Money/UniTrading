package com.unitrading

import com.unitrading.app.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.test.*

class DesktopDeltaTest {
    private fun InputStream.sha() = use {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        md.digest().toHexString()
    }
    private fun ByteArray.sha() = inputStream().sha()
    private fun temporary(test: (File) -> Unit) {
        val root = Files.createTempDirectory("ut-update").toFile()
        try { test(root) } finally { root.deleteRecursively() }
    }

    private val name = "UniTrading-1.2.3-windows-x64.zip"
    private val content = ByteArray(8192) { it.toByte() }
    private val changed = "fresh".encodeToByteArray()
    private val full = content + changed
    private fun index(path: String = "app/main.jar") = """
        {"format":1,"archive":"$name","sha256":"${full.sha()}","files":[
        {"path":"UniTrading.exe","offset":0,"packed":8192,"size":8192,"method":0,"executable":false,"sha256":"${content.sha()}"},
        {"path":"$path","offset":8192,"packed":5,"size":5,"method":0,"executable":false,"sha256":"${changed.sha()}"}]}
    """.trimIndent().encodeToByteArray()
    private fun target(data: ByteArray) = ReleasePackage("v1.2.3", name, emptyList(), full.size.toLong(), full.sha(),
        ReleasePackage("v1.2.3", "$name.index.json", emptyList(), data.size.toLong(), data.sha()))
    private fun layout(root: File) = UpdateLayout.locate(root.resolve("UniTrading.exe").path)!!.also {
        it.staging.mkdirs()
        root.resolve("runtime").mkdirs()
        root.resolve("runtime/old-name.dll").writeBytes(content)
        root.resolve("app").mkdirs()
        root.resolve("app/main.jar").writeText("stale")
    }

    @Test fun renamedFilesAreReusedAndSameSizeCorruptionIsReplaced() = temporary { root ->
        val l = layout(root)
        val spans = mutableListOf<LongRange>()
        val bytes = DesktopDelta.prepare(l, target(index()), l.staging.resolve("index"), { index().inputStream() },
            { _, span -> spans.add(span); changed.inputStream() }, { true }) {}
        assertEquals(listOf(8192L..8196L), spans)
        assertEquals(index().size + 5L, bytes)
        assertContentEquals(content, l.payload.resolve("UniTrading.exe").readBytes())
        assertEquals("fresh", l.payload.resolve("app/main.jar").readText())
        assertEquals("stale", root.resolve("app/main.jar").readText())
    }

    @Test fun untrustedPathsAndBadRangesAreRejected() = temporary { root ->
        val l = layout(root)
        for (path in listOf("app/../../outside", "/bad", "app/CON", "app/run:evil", "update-staging/a")) {
            val data = index(path)
            assertFailsWith<IllegalArgumentException> {
                DesktopDelta.prepare(l, target(data), l.staging.resolve("index"), { data.inputStream() },
                    { _, _ -> fail("No ranges expected") }, { true }) {}
            }
        }
        assertFalse(l.payload.exists())
        assertTrue(ReleaseTransfer.matchesRange(206, "bytes 1-3/5", 3, 1L..3L, 5))
        assertFalse(ReleaseTransfer.matchesRange(206, "bytes 2-4/5", 3, 1L..3L, 5))
        assertFalse(ReleaseTransfer.matchesRange(206, "bytes 1-3/6", 3, 1L..3L, 5))
        assertFalse(ReleaseTransfer.matchesRange(200, null, 5, 1L..3L, 5))
    }

    @Test fun fallbackUsesOnlyAVerifiedFullDownloadAndCancellationDoesNotRetry() {
        for (scenario in listOf("unsupported", "damaged", "badIndex", "cancel")) temporary { root ->
            val l = layout(root)
            var requests = 0
            val desktop = DesktopUpdateTarget(l, unpack = { archive, _ ->
                assertFalse(l.payload.exists())
                assertContentEquals(full, archive.readBytes())
            }, verify = { _, _ -> }, ranges = { _, _ ->
                when (scenario) {
                    "unsupported" -> throw IOException("No HTTP 206")
                    "cancel" -> throw CancellationException()
                    else -> "wrong".byteInputStream()
                }
            })
            val updater = ReleaseUpdater("1.2.2", desktop, { null }, open = { file ->
                if (file.name == name) { requests++; full.inputStream() }
                else if (scenario == "badIndex") "corrupt".byteInputStream() else index().inputStream()
            })
            try {
                updater.start(target(index()))
                val end = runBlocking { withTimeout(10_000) {
                    updater.progress.first { it !is UpdateProgress.Downloading && it !is UpdateProgress.Preparing }
                } }
                if (scenario == "cancel") {
                    assertEquals(UpdateProgress.Idle, end)
                    assertEquals(0, requests)
                } else {
                    assertEquals(UpdateProgress.Ready("v1.2.3"), end)
                    assertEquals(1, requests)
                }
            } finally { updater.close() }
        }
    }

    @Test fun macBundleIsReplacedAsAUnitAndRestoredIfMovingOrLaunchingFails() = temporary { root ->
        val app = root.resolve("My UniTrading.app")
        val l = UpdateLayout.macBundle(app.path)!!
        assertEquals(l, UpdateLayout.macBundle(l.program.path))
        assertNull(UpdateLayout.macBundle(root.resolve("Contents/MacOS/UniTrading").path))
        assertEquals(root, l.staging.parentFile)
        l.target.mkdirs()
        l.target.resolve("old").writeText("original")
        l.payload.mkdirs()
        l.payload.resolve("new").writeText("new version")
        l.helper.mkdirs()
        SelfUpdate.writeJob(l, "v1.2.3", 99999999)
        assertEquals(l.job, SelfUpdate.pendingJob(l.helperLauncher))
        assertFailsWith<IOException> {
            SelfUpdate.replace(l) { a, b ->
                if (a == l.payload) throw IOException("Cannot rename")
                Files.move(a.toPath(), b.toPath())
            }
        }
        assertTrue(l.target.resolve("old").isFile)
        assertEquals(1, SelfUpdate.install(l.job, open = { throw IOException("Cannot launch") }))
        assertTrue(l.target.resolve("old").isFile)
        assertTrue(l.payload.resolve("new").isFile)
        assertEquals(0, SelfUpdate.install(l.job, open = {}))
        assertTrue(l.target.resolve("new").isFile)
        assertFalse(l.target.resolve("old").exists())
    }

    @Test fun macUpdatesMatchTheRunningArchitecture() {
        for (cpu in listOf("arm64", "aarch64")) assertEquals("macos-arm64", MacBundle.platform(cpu))
        for (cpu in listOf("x86_64", "amd64")) assertEquals("macos-x64", MacBundle.platform(cpu))
        assertNull(MacBundle.platform("i386"))
        temporary { root ->
            val layout = UpdateLayout.macBundle(root.resolve("UniTrading.app").path)!!
            val match = DesktopUpdateTarget(layout).assetName("2.2.0")
            for (platform in listOf("macos-arm64", "macos-x64", "windows-x64")) {
                assertEquals(platform == MacBundle.platform(), match.matches("UniTrading-2.2.0-$platform.zip"))
            }
        }
    }

    /** CI runs this on the native platform, on disposable copies, without installing or opening a UI. */
    @Test fun verifyNativePackage() {
        val zip = System.getenv("UT_NATIVE_UPDATE_ZIP")?.let(::File) ?: return
        val idx = File(zip.path + ".index.json")
        val version = "v" + zip.name.removePrefix("UniTrading-").substringBefore('-')
        fun asset(file: File) = ReleasePackage(version, file.name, emptyList(), file.length(), file.inputStream().sha())
        val pkg = asset(zip).copy(index = asset(idx))
        temporary { root ->
            val l = if (isMacOs) UpdateLayout.macBundle(root.resolve("UniTrading.app").path)!!
                else UpdateLayout.locate(root.resolve("UniTrading/UniTrading.exe").path)!!
            val target = DesktopUpdateTarget(l, ranges = { _, span ->
                zip.inputStream().use {
                    it.channel.position(span.first)
                    it.readNBytes((span.last - span.first + 1).toInt()).inputStream()
                }
            })
            assertTrue(target.assetName(version.removePrefix("v")).matches(zip.name))
            // Full package must survive the real platform-specific copy, signature and launcher checks.
            target.prepare(zip.copyTo(target.archive(pkg)), pkg)
            if (l.mac) Files.move(l.payload.toPath(), l.target.toPath()) else SelfUpdate.replace(l)
            assertTrue(target.clear())
            assertTrue(l.program.delete())
            // Redownload only the missing launcher. The reconstructed application must also pass preflight.
            val bytes = target.prepareIncremental(pkg, { idx.inputStream() }, { true }) {}
            assertTrue(assertNotNull(bytes) < zip.length())
            assertTrue(l.helperLauncher.isFile)
            assertFalse(l.program.exists())
        }
    }

    /** Optional, offline end-to-end verification against a pair of published desktop ZIPs. */
    @Test fun releaseFixturesMatchEveryFile() {
        val dir = System.getenv("UT_DELTA_FIXTURES")?.let(::File) ?: return
        for (platform in listOf("windows-x64", "macos-arm64")) temporary { root ->
            val windows = platform.startsWith("windows")
            val l = if (windows) UpdateLayout.locate(root.resolve("UniTrading/UniTrading.exe").path)!!
                else UpdateLayout.macBundle(root.resolve("UniTrading.app").path)!!
            fun archive(v: Int) = dir.resolve("UniTrading-1.9.$v-$platform.zip")
            val zip = archive(7)
            val idx = dir.resolve(zip.name + ".index.json")
            fun fileAsset(f: File) = ReleasePackage("v1.9.7", f.name, emptyList(), f.length(), f.inputStream().sha())
            val pkg = fileAsset(zip).copy(index = fileAsset(idx))
            ZipFile(archive(6)).use { old ->
                for (entry in old.entries()) if (!entry.isDirectory) {
                    val f = root.resolve(entry.name).normalize()
                    require(f.startsWith(l.target))
                    f.parentFile.mkdirs()
                    f.outputStream().use { out -> old.getInputStream(entry).use { it.copyTo(out) } }
                }
            }
            l.staging.mkdirs()
            val spans = mutableListOf<LongRange>()
            val bytes = DesktopDelta.prepare(l, pkg, l.staging.resolve(idx.name), { idx.inputStream() }, { _, span ->
                spans.add(span)
                zip.inputStream().use { it.channel.position(span.first); it.readNBytes((span.last - span.first + 1).toInt()).inputStream() }
            }, { true }) {}
            assertEquals(idx.length() + spans.sumOf { it.last - it.first + 1 }, bytes)
            var files = 0
            ZipFile(zip).use { expected ->
                for (entry in expected.entries()) if (!entry.isDirectory) {
                    val f = l.payload.resolve(entry.name.substringAfter('/')).normalize()
                    require(f.startsWith(l.payload))
                    assertEquals(expected.getInputStream(entry).sha(), f.inputStream().sha(), entry.name)
                    files++
                }
            }
            assertEquals(files, l.payload.walk().count { it.isFile })
            if (!windows) assertTrue(l.payload.resolve("Contents/MacOS/UniTrading").canExecute())
            println("Verified $platform files=$files delta=$bytes full=${pkg.bytes} ranges=$spans")
        }
    }
}
