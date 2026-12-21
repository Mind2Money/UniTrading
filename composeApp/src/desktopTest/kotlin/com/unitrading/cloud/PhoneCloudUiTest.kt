package com.unitrading.cloud

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.ui.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneCloudUiTest {
    @Test fun folderStaysBesideStyleWithConnectionStatusAndAccountsFolded() {
        for (width in listOf(360, 390, 412, 430, 448)) {
            runDesktopComposeUiTest(width = width, height = 810) {
                val broker = OfflineOrderBroker(replaySymbols = true)
                val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
                    .apply { paused.value = true }
                val opened = mutableListOf<String>()
                val actions = CommunityActions({}, { opened.add(it) }).apply { mobile = true }
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID,
                        LocalCommunity provides actions) { TradingScreen(runtime) }
                }
                fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                fun verify() {
                    val style = bounds("chart-style-menu")
                    val folder = bounds("chart-layout-settings")
                    assertTrue(folder.left - style.right in 0f..8f && folder.width >= 35f, "width=$width, folder=$folder")
                    assertEquals(style.center.y, folder.center.y, 1f)
                    assertTrue(folder.right <= bounds("connection-status").left)
                }
                verify()
                val interval = bounds("interval-menu").left
                onNodeWithTag("collapse-chart-accounts").performClick()
                verify()
                assertEquals(interval, bounds("interval-menu").left)
                onNodeWithTag("chart-layout-settings").performClick()
                runOnIdle { assertEquals(listOf("main"), opened) }
                onNodeWithTag("expand-chart-accounts").performClick()
                verify()
                assertTrue(broker.placed.isEmpty())
            }
        }
    }

    @Test fun phoneSavesAndOpensTheSameWindowsTabWithExplicitConfirmation() =
        runDesktopComposeUiTest(width = 412, height = 836) {
            val storage = MobileLayoutStore(MemorySnapshotStore())
            val runtime = TradingRuntime(storage, includeDemoBrokers = true).apply { paused.value = true }
            var dialog by mutableStateOf(false)
            val revisions = mutableMapOf<String,Pair<String,String>>()
            var saved: ByteArray? = null
            val rev = "a".repeat(24)
            val calls = mutableListOf<String>()
            val client = CommunityClient { op, _, body ->
                calls += op.substringBefore("?")
                when (op.substringBefore("?")) {
                    "login" -> "m".repeat(43).encodeToByteArray()
                    "layout-index" -> ("UT4\n" + if (saved == null) "" else "Mobile\t$rev\t123\t500\n").encodeToByteArray()
                    "layout-save" -> { saved = body; rev.encodeToByteArray() }
                    "layout-get" -> checkNotNull(saved)
                    else -> error("Unexpected operation")
                }
            }
            client.authenticate("Demo","offline",false)
            val actions = CommunityActions({}, { dialog = true }).apply { mobile = true }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID,
                    LocalCommunity provides actions) {
                    TradingScreen(runtime)
                    if (dialog) TradingTheme { CloudDialog(runtime,storage,client,revisions,"main") { dialog = false } }
                }
            }
            fun verifyToolbar() {
                val toolbar = onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot
                val style = onNodeWithTag("chart-style-menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val folder = onNodeWithTag("chart-layout-settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(folder.left - style.right in 0f..8f)
                assertTrue(folder.width >= 40f && folder.right <= toolbar.right)
                assertEquals(style.center.y, folder.center.y, 1f)
            }
            verifyToolbar()
            onNodeWithTag("collapse-chart-accounts").performClick()
            verifyToolbar()
            onNodeWithTag("expand-chart-accounts").performClick()
            onNodeWithTag("chart-layout-settings").performClick()
            fun awaitButton(tag: String) {
                waitUntil(timeoutMillis = 5000) {
                    onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() ||
                        onAllNodesWithTag("cloud-notice").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag(tag).assertIsEnabled()
            }
            awaitButton("cloud-new")
            onNodeWithTag("cloud-new").performClick()
            onNodeWithTag("cloud-title").performTextInput("Mobile")
            onNodeWithTag("cloud-confirm").performClick()
            waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("cloud-open-0").fetchSemanticsNodes().isNotEmpty() }
            val archive = CloudArchive.decode(checkNotNull(saved))
            assertTrue(archive.files.containsKey(CloudArchive.PREF))
            assertEquals(0, archive.flags)
            onNodeWithTag("cloud-open-0").performClick()
            awaitButton("cloud-confirm")
            onNodeWithTag("cloud-confirm").performClick()
            waitUntil(timeoutMillis = 5000) { !dialog }
            onNodeWithTag("interval-menu").assertIsDisplayed()
            assertEquals(listOf("login","layout-index","layout-save","layout-index","layout-get"),calls)
        }
}
