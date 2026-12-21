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
