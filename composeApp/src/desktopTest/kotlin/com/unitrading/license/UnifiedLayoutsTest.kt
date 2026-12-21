package com.unitrading.license

import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.cloud.*
import com.unitrading.ui.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class UnifiedLayoutsTest {
    @Test fun guestOpensLocalListWithoutNetwork() = checkPicker(false)
    @Test fun slowCloudIndexDoesNotBlockLocalListOrMixNames() = checkPicker(true)

    private fun checkPicker(signedIn:Boolean) = runDesktopComposeUiTest(width=412,height=836) {
        val disk=MemorySnapshotStore()
        val store=MobileLayoutStore(disk)
        disk.write("chart-v1",Json.encodeToString(ChartPreferences(lastTimeframeSeconds=300)))
        DeviceLayouts(store).save("main","TEST",false,false)
        val runtime=TradingRuntime(store,includeDemoBrokers=true).apply {
            paused.value=true
            desktopLayoutTarget={"main"}
            desktopWorkspaceSaver={true}
        }
        val calls=CopyOnWriteArrayList<String>()
        val gate=CountDownLatch(1)
        val client=CommunityClient { path,_,_ ->
            calls.add(path.substringBefore("?"))
            when (path.substringBefore("?")) {
                "login" -> "m".repeat(43).encodeToByteArray()
                "layout-index" -> {
                    check(gate.await(10,TimeUnit.SECONDS))
                    "UT4\nTEST\t${"1".repeat(24)}\t123\t500\n".encodeToByteArray()
                }
                else -> error("Unexpected request")
            }
        }
        if(signedIn) client.authenticate("tester","offline")
        try {
            setContent { TradingTheme { CloudDialog(runtime,store,client,mutableMapOf(),"main",true) {} } }
            if(signedIn) waitUntil(timeoutMillis = 5000) { "layout-index" in calls }
            onNodeWithTag("device-save").assertDoesNotExist()
            onNodeWithTag("open-layouts").assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("device-item-TEST").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("device-item-TEST").assertIsEnabled()
            onNodeWithTag("device-save").assertIsEnabled()
            if(signedIn) {
                onNodeWithTag("cloud-open-0").assertDoesNotExist()
                gate.countDown()
                waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("cloud-open-0").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithTag("device-item-TEST").assertIsEnabled()
                onNodeWithTag("cloud-open-0").assertIsEnabled()
                assertEquals(listOf("login","layout-index"),calls.toList())
            } else {
                onNodeWithTag("login-for-layouts").assertExists()
                assertTrue(calls.isEmpty())
            }
        } finally { gate.countDown() }
    }
}
