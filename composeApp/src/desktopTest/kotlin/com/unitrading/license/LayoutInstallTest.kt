package com.unitrading.license

import com.unitrading.DesktopWorkspaceSessionStore
import com.unitrading.WindowsCommunity
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import javax.swing.SwingUtilities
import kotlin.test.*

class LayoutInstallTest {
    @Test fun appendedCloudTabLoadsThroughDesktopStoreAndRollbackRestoresOriginal() {
        val files = MemorySnapshotStore()
        val original = """{"lastTimeframeSeconds":300,"lastSymbols":{"demo":"ES"}}"""
        files.write("chart-v1", original)
        val store = DesktopWorkspaceSessionStore(files, files::delete)
        val runtime = TradingRuntime(store)
        runtime.desktopLayoutTarget = { "main" }
        val bridge = WindowsCommunity(runtime, store)
        val before = mapOf("chart-v1.json" to original.encodeToByteArray())
        val remote = """{"lastTimeframeSeconds":60,"lastSymbols":{"demo":"NQ"},"priceAxis":{"inverted":true}}"""
        val after = Tab.append(mapOf("chart-v1.json" to remote.encodeToByteArray()), before, "c1")
        val previousRegistry = runtime.registry
        SwingUtilities.invokeAndWait { bridge.install("main", before, after) }
        val loaded = runtime.chartPreferences.preferences.value
        assertEquals("c1",loaded.selectedWorkspace)
        assertEquals(listOf("main","c1"),loaded.workspaceOrder)
        assertEquals(300,loaded.lastTimeframeSeconds)
        assertEquals("ES",loaded.lastSymbols["demo"])
        assertEquals(60,loaded.extraCharts.single().timeframeSeconds)
        assertEquals("NQ",loaded.extraCharts.single().symbols["demo"])
        assertTrue(loaded.workspaceAxes.getValue("c1").inverted)
        assertFalse(runtime.chartPreferences.priceAxis.value.inverted)
        assertSame(previousRegistry,runtime.registry)
        store.discard()
        assertEquals(original,files.read("chart-v1"))
    }
}
