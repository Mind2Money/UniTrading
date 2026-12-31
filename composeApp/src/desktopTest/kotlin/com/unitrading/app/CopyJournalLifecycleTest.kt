package com.unitrading.app

import com.unitrading.DesktopSnapshotStore
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class CopyJournalLifecycleTest {
    private val prefix = "desktop-copy-events-v2-"

    @Test fun delayedFinalPageCompletesBeforeReopenAndIsWrittenOnlyOnce() = runBlocking {
        val dir = Files.createTempDirectory("copy-restart")
        val lock = dir.resolve("copy.lock")
        val backing = DesktopSnapshotStore(dir)
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = object : SnapshotStore by backing {
            override fun write(key: String, value: String) {
                if (key.startsWith(prefix)) {
                    writing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                backing.write(key, value)
            }
        }
        try {
            val runtime = TradingRuntime(store)
            val expected = CopyController(runtime, store, lock).use { controller ->
                try {
                    controller.preferences(CopyPreferences(sound = false)).join()
                    val done = controller.closeAsync()
                    assertSame(done, controller.closeAsync())
                    assertTrue(writing.await(5, TimeUnit.SECONDS))
                    assertFalse(done.isCompleted)
                    release.countDown()
                    withTimeout(5000) { done.join() }
                    controller.state.value.logs.single()
                } finally { release.countDown() }
            }
            CopyController(runtime, store, lock).use { reopened ->
                val restored = reopened.state.value
                assertEquals(expected, restored.logs.single())
                assertEquals(expected, restored.events.single().line)
                assertTrue(restored.active.isEmpty())
                reopened.preferences(CopyPreferences(sound = true)).join()
                assertTrue(reopened.state.value.preferences.sound)
            }
            val archive = CopyJournal(backing)
            archive.load(emptyList(), 1000)
            assertEquals(2, archive.snapshot.size)
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun newestPageIsVisibleWhileOlderPagesAreStillLoading() = runBlocking {
        val dir = Files.createTempDirectory("copy-preview")
        val backing = DesktopSnapshotStore(dir)
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = object : SnapshotStore by backing {
            override fun read(key: String): String? {
                if (key == prefix + "1") {
                    loading.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return backing.read(key)
            }
        }
        try {
            val now = System.currentTimeMillis()
            val journal = CopyJournal(backing)
            repeat(260) { journal.add(CopyEvent(now, "event $it", group = "A")) }
            journal.sync(true, emptyList(), 1000)
            CopyController(TradingRuntime(store), store, dir.resolve("copy.lock")).use { controller ->
                try {
                    assertTrue(loading.await(5, TimeUnit.SECONDS))
                    val preview = controller.state.value
                    assertTrue(preview.archiveLoading)
                    assertEquals(4, preview.events.size)
                    assertEquals("event 259", preview.events.first().message)
                    assertEquals("A", preview.events.first().group)
                    release.countDown()
                    val full = withTimeout(5000) { controller.state.first { it.events.size == 260 } }
                    assertEquals(full.events.take(250).map { it.line }, full.logs)
                    assertFalse(full.archiveLoading)
                    assertFalse(full.archiveError)
                } finally { release.countDown() }
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun failedFirstWritePreservesBothDirtyPagesAndNewArrivals() {
        val backing = MemorySnapshotStore()
        var fail = true
        val store = object : SnapshotStore by backing {
            override fun write(key: String, value: String) {
                if (fail && key == prefix + "2") {
                    fail = false
                    throw IOException("page temporarily in use")
                }
                backing.write(key, value)
            }
        }
        val journal = CopyJournal(store)
        val now = System.currentTimeMillis()
        journal.sync(false, emptyList(), 1000)
        repeat(129) { journal.add(CopyEvent(now, "event $it")) }
        assertFailsWith<IOException> { journal.sync(true, emptyList(), 1000) }
        journal.add(CopyEvent(now, "event 129"))
        assertEquals(130, journal.preview().size)
        journal.sync(true, emptyList(), 1000)
        val reopened = CopyJournal(backing)
        reopened.load(emptyList(), 1000)
        assertEquals((129 downTo 0).map { "event $it" }, reopened.snapshot.map { it.message })
    }

    @Test fun persistentFailureReportsErrorAndReleasesLock() = runBlocking {
        val dir = Files.createTempDirectory("copy-write-failure")
        try {
            val lock = dir.resolve("copy.lock")
            val backing = DesktopSnapshotStore(dir)
            val store = object : SnapshotStore by backing {
                override fun write(key: String, value: String) {
                    if (key.startsWith(prefix)) throw IOException("disk full")
                    backing.write(key, value)
                }
            }
            val controller = CopyController(TradingRuntime(store), store, lock)
            controller.use { it.preferences(CopyPreferences(sound = false)).join() }
            assertTrue(controller.state.value.archiveError)
            FileChannel.open(lock, WRITE).use { assertNotNull(it.tryLock()).release() }
        } finally { dir.toFile().deleteRecursively() }
    }
}
