package com.unitrading

import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import java.io.IOException
import javax.swing.SwingUtilities
import kotlin.test.*

class WindowsCommunityTest {
    private val files = MemorySnapshotStore()
    private val store = DesktopWorkspaceSessionStore(files, files::delete)
    private val runtime = TradingRuntime(store)
    private val bridge = WindowsCommunity(runtime, store)
    private val rules = "account-risk-v1"
    private val key = "chart-v1"
    private val old = """{"lastTimeframeSeconds":300}"""
    private val next = """{"lastTimeframeSeconds":60}"""
    private fun layout(json: String) = mapOf("chart-v1.json" to json.encodeToByteArray())

    @BeforeTest fun prepare() {
        files.write(key, old)
        files.write(rules, "not-a-layout")
        runtime.desktopLayoutTarget = { "main" }
    }

    @Test fun switchingLayoutDoesNotRecreateTheTradingRuntime() {
        val registry = runtime.registry
        val risk = runtime.accountRisk
        val previous = runtime.chartPreferences
        val stale = store.chartStoreView()
        SwingUtilities.invokeAndWait { bridge.install("main", layout(old), layout(next)) }
        stale.write(key, old)
        assertEquals(next, files.read(key))
        assertNotSame(previous, runtime.chartPreferences)
        assertEquals(60, runtime.chartPreferences.preferences.value.lastTimeframeSeconds)
        assertSame(registry, runtime.registry)
        assertSame(risk, runtime.accountRisk)
        assertEquals(1L, runtime.workspaceRevision.value)
        assertEquals("not-a-layout", files.read(rules))
        assertTrue(store.hasChanges())
        store.discard()
        assertEquals(old, files.read(key))
        assertEquals("not-a-layout", files.read(rules))
    }

    @Test fun failedImportRestoresOriginalDataAndCanBeRetried() {
        val previous = runtime.chartPreferences
        SwingUtilities.invokeAndWait {
            assertFailsWith<IOException> { bridge.install("main", layout(old), layout("{")) }
            assertEquals(old, files.read(key))
            assertSame(previous, runtime.chartPreferences)
            assertEquals(0L, runtime.workspaceRevision.value)
            bridge.install("main", layout(old), layout(next))
        }
        assertEquals(next, files.read(key))
    }

    @Test fun rejectsPendingTransactionChangedTabAndModifiedFile() {
        SwingUtilities.invokeAndWait {
            runtime.desktopLayoutTarget = { null }
            assertFailsWith<IOException> { bridge.install("main", layout(old), layout(next)) }
            runtime.desktopLayoutTarget = { "other" }
            assertFailsWith<IOException> { bridge.install("main", layout(old), layout(next)) }
            runtime.desktopLayoutTarget = { "main" }
            files.write(key,"{}")
            assertFailsWith<IOException> { bridge.install("main", layout(old), layout(next)) }
        }
        assertEquals("{}", files.read(key))
        assertEquals(0L, runtime.workspaceRevision.value)
    }

    @Test fun workerFlushRequiresSuccessfulSaveAndStableWorkspace() {
        assertFailsWith<IOException> { bridge.save() }
        runtime.desktopWorkspaceSaver = { false }
        assertFailsWith<IOException> { bridge.save() }
        runtime.desktopWorkspaceSaver = { runtime.desktopLayoutTarget = { "other" }; true }
        assertFailsWith<IOException> { bridge.save() }
        runtime.desktopWorkspaceSaver = { SwingUtilities.isEventDispatchThread() }
        bridge.save()
    }
}
