package com.unitrading.license

import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.cloud.*
import com.unitrading.ui.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CloudDownloadUiTest {
    @Test fun slowDownloadShowsConfirmationBeforeReplyAndBackKeepsCurrentChart() = runDesktopComposeUiTest(width=390,height=820) {
        val store = MobileLayoutStore(MemorySnapshotStore())
        val original = """{"lastTimeframeSeconds":300}"""
        store.write("chart-v1",original)
        val runtime = TradingRuntime(store,includeDemoBrokers=true).apply {
            paused.value=true
            desktopLayoutTarget={"main"}
            desktopWorkspaceSaver={true}
        }
        val calls = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val sent = CountDownLatch(1)
        val client = CommunityClient { path,_,_ ->
            val op = path.substringBefore("?")
            calls.add(op)
            when (op) {
                "login" -> "m".repeat(43).encodeToByteArray()
                "layout-index" -> "UT4\nfib\t${"a".repeat(24)}\t123\t500\n".encodeToByteArray()
                "layout-get" -> {
                    sent.countDown()
                    check(gate.await(20,TimeUnit.SECONDS))
                    CloudArchive(0,mapOf(CloudArchive.PREF to """{"lastTimeframeSeconds":60}""")).encode()
                }
                else -> error("Unexpected operation")
            }
        }
        client.authenticate("tester","offline")
        try {
            setContent { TradingTheme { CloudDialog(runtime,store,client,mutableMapOf(),"main") {} } }
            waitUntil(timeoutMillis=5000) { onAllNodesWithTag("cloud-open-0").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("cloud-open-0").performScrollTo().performClick()
            waitUntil(timeoutMillis=5000) { sent.count==0L }
            onNodeWithTag("cloud-confirm").assertExists().assertIsNotEnabled()
            onNodeWithTag("cloud-close").assertIsEnabled().performClick()
            gate.countDown()
            waitForIdle()
            onNodeWithTag("cloud-confirm").assertDoesNotExist()
            assertEquals(original,store.read("chart-v1"))
            assertEquals(listOf("login","layout-index","layout-get"),calls.toList())
        } finally { gate.countDown() }
    }
}
