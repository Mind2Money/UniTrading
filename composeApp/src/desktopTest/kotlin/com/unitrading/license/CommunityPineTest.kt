package com.unitrading.license

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.*
import com.unitrading.*
import com.unitrading.app.*
import com.unitrading.cloud.*
import com.unitrading.ui.*
import java.io.File
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CommunityPineTest {
    private val script = "//@version=6\nindicator(\"Trend\", overlay=true)\nplot(close)"
    private val entry = Listing(1,"Trend",true,"open")
    private val sent = CopyOnWriteArrayList<String>()
    private var session: Long? = 7L
    private val api = CommunityPine({session}) { _, op, _ ->
        sent.add(op)
        when (op) {
            "pine-index" -> Json.encodeToString(PinePage(if ("pine-publish" in sent) listOf(entry) else emptyList(), false))
            "pine-publish" -> Json.encodeToString(entry)
            "pine-get" -> script
            "pine-delete" -> "OK"
            else -> error(op)
        }.encodeToByteArray()
    }

    @Test fun sessionRestoreAndExplicitClose() {
        val files = MemorySnapshotStore()
        val store = DesktopWorkspaceSessionStore(files,files::delete)
        fun broker(id: String) {
            val prefs = ChartPreferences(extraCharts=listOf(SavedChart("c1",mapOf(id to "@MES"),300)),
                workspaceOrder=listOf("main","c1"))
            store.write("chart-v1",Json.encodeToString(prefs))
        }
        fun restart(user: String, test: () -> Unit) {
            val app = WindowsCommunity(TradingRuntime(store),store)
            Community.account=user
            Community.token="offline"
            app.start()
            try { test() } finally { app.stop() }
        }
        SwingUtilities.invokeAndWait {
            broker("tdv")
            val item = Layouts.Item("Trend","a".repeat(24),"",0)
            restart("alpha") { LayoutTabs.attach("c1",item,3,true) }
            restart("beta") { assertTrue(Layouts.bound.isEmpty()) }
            restart("alpha") {
                assertEquals(Layouts.Binding(item,3,false),Layouts.bound["c1"])
                broker("rithmic")
                Live.restoreLinks()
                assertEquals(item,Layouts.bound["c1"]?.item())
            }
            restart("alpha") {
                assertFalse(Layouts.bound.getValue("c1").auto())
                assertFalse(Layouts.timer.isRunning)
                LayoutTabs.closed("c1")
            }
            restart("alpha") { assertTrue(Layouts.bound.isEmpty()) }
        }
        val key = LocalLayoutLinks.KEY + ".json"
        assertFalse(CloudArchive.allowed(key,3))
        assertFalse(Snapshot.allowed(key,3))
    }

    @Test fun staleOrReplacedLinksCannotResume() {
        val disk = MemorySnapshotStore()
        val links = LocalLayoutLinks(disk)
        disk.write("chart-v1",Json.encodeToString(ChartPreferences()))
        val record = LocalLink("Trend","1".repeat(24),3,true)
        links.save("a",mapOf("main" to record,"c2" to record))
        assertEquals(mapOf("main" to record),links.load("a"))
        links.save("b",mapOf("main" to record))
        assertTrue(links.load("a").isEmpty())
        disk.write("chart-v1","invalid")
        assertTrue(links.load("b").isEmpty())
    }

    @Test fun compilationGuardsEveryPublication() = runBlocking<Unit> {
        assertFails { api.publish(7,"//@version=6\nindicator(\"Broken\")\nplot(") }
        assertFails { api.publish(7," ") }
        assertFails { api.publish(7,script+"\u0000") }
        assertFails { api.source(7,entry.copy(access="protected")) }
        assertFails { api.remove(7,entry.copy(mine=false)) }
        assertFailsWith<PineHttpError> { api.publish(5,script) }
        assertTrue(sent.isEmpty())
        assertEquals(entry,api.publish(7,script))
        assertEquals(script,api.source(7,entry))
        api.remove(7,entry)
        assertEquals(listOf("pine-publish","pine-get","pine-delete"),sent.toList())
    }

    @Test fun sessionChangeAndMismatchedDownloadAreRejected() = runBlocking<Unit> {
        val changing = CommunityPine({session}) { _,_,_ -> session=null; script.encodeToByteArray() }
        assertFailsWith<PineHttpError> { changing.source(7,entry) }
        session=7
        assertFails { api.source(7,entry.copy(title="Different")) }
    }

    @Test fun publishAndApplyFromPicker() = runDesktopComposeUiTest(width=880,height=660) {
        val disk = MemorySnapshotStore()
        val chart = IndicatorController(disk)
        val library = IndicatorLibrary(disk)
        val community = CommunityActions({},{ }).apply { pine=api }
        setContent {
            CompositionLocalProvider(LocalCommunity provides community) {
                TradingTheme { IndicatorPickerDialog(chart,library) {} }
            }
        }
        fun ready(tag: String) {
            waitUntil(timeoutMillis=8000) { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        }
        onNodeWithTag("indicator-section-mine").assertIsSelected()
        onNodeWithTag("indicator-section-community").performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
        ready("pine-upload")
        onNodeWithTag("pine-upload").performClick()
        waitUntil(timeoutMillis = 8_000) {
            onAllNodes(hasTestTag("pine-source") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("pine-source").performTextReplacement(script)
        ready("pine-verify")
        onNodeWithTag("pine-verify").performClick()
        ready("pine-mode-open")
        onNodeWithTag("pine-publish").assertIsNotEnabled()
        onNodeWithTag("pine-mode-open").performScrollTo().performClick()
        ready("pine-publish")
        assertFalse("pine-publish" in sent)
        onNodeWithTag("pine-publish").performScrollTo().performClick()
        ready("pine-entry-1")
        onNodeWithTag("pine-entry-1").performClick()
        ready("pine-use")
        System.getProperty("unitrading.capture.pine")?.let {
            ImageIO.write(onNodeWithTag("indicator-picker").captureToImage().toAwtImage(),"png",File(it))
        }
        onNodeWithTag("pine-use").performClick()
        waitUntil(timeoutMillis=8000) { chart.settings.value.indicators.size == 1 }
        assertEquals(script,chart.settings.value.indicators.single().pineSource)
        assertEquals(1,sent.count { it=="pine-publish" })
    }
}
