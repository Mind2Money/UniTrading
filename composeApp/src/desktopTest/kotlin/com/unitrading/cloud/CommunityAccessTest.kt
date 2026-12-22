package com.unitrading.cloud

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.ui.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CommunityAccessTest {
    @Test fun temporaryPasswordDoesNotCreateSessionAndNoRegistrationIsSent() {
        val requests = mutableListOf<String>()
        val client = CommunityClient { op,key,data ->
            requests.add(op)
            assertNull(key)
            assertTrue(data.decodeToString().contains("platform=android"))
            when (op) {
                "login" -> "CHANGE_REQUIRED".encodeToByteArray()
                "activate" -> {
                    assertTrue(data.decodeToString().contains("new_password="))
                    "v".repeat(43).encodeToByteArray()
                }
                else -> error(op)
            }
        }
        assertFailsWith<IllegalArgumentException> { client.authenticate("alpha","temp",true) }
        assertFailsWith<ChangeRequired> { client.authenticate("alpha","temp") }
        assertTrue(client.user.isEmpty())
        assertFailsWith<IllegalStateException> { client.list() }
        client.authenticate("alpha","temp",replacement = "mock-changed-password")
        assertEquals("alpha",client.user)
        assertEquals(listOf("login","activate"),requests)
    }

    @Test fun sharedImportExcludesGlobalDataAndUsesVersionedMutations() {
        val code = "k".repeat(32)
        val rev = "c".repeat(24)
        val prior = "f".repeat(24)
        val payload = CloudArchive(3,listOf("chart-v1","chart-drawings-v1","chart-views-v1","theme-v1",
            "market-watch-v1","indicator-library-v1","chart-templates-v1").associate { "$it.json" to "{}" })
        val client = CommunityClient { op,key,data ->
            if (op != "login") assertNotNull(key)
            if (op.contains('?')) assertTrue(op.contains("name=ES&rev=$rev"))
            when (op.substringBefore("?")) {
                "login" -> "k".repeat(43).encodeToByteArray()
                "layout-index" -> "UT4\nES\t$rev\t1000\t120\tES\t$code\t1\t1\n".encodeToByteArray()
                "layout-favorite" -> { assertTrue(op.endsWith("&on=0")); "0".encodeToByteArray() }
                "layout-unshare" -> "OFF".encodeToByteArray()
                "layout-share" -> code.encodeToByteArray()
                "layout-import" -> { assertEquals(code,data.decodeToString()); payload.encode() }
                "layout-history" -> "UTH1\n$prior\t50\t111\n".encodeToByteArray()
                "layout-restore" -> { assertTrue(op.endsWith("&source=$prior")); throw CloudFailure(409) }
                else -> error("Unexpected request")
            }
        }
        client.authenticate("alpha","mock")
        val item = client.list().single()
        assertTrue(item.favorite)
        assertFalse(client.favorite(item).favorite)
        assertEquals(code,client.share(client.share(item)).code)
        assertFailsWith<IllegalArgumentException> { client.importShared("invalid") }
        val filtered = client.importShared(code)
        assertEquals(0,filtered.flags)
        assertEquals(setOf("chart-v1.json","chart-drawings-v1.json"),filtered.files.keys)
        val version = client.history(item).single()
        assertEquals(409,assertFailsWith<CloudFailure> { client.restore(item,version) }.status)
    }

    @Test fun phoneLoginChangeFavoriteShareAndDeviceRevocation() = runDesktopComposeUiTest(width=360,height=780) {
        val store = MobileLayoutStore(MemorySnapshotStore())
        val broker = OfflineOrderBroker(true)
        val runtime = TradingRuntime(store,listOf(broker),includeDemoBrokers=false).apply { paused.value = true }
        val rev = "a".repeat(24)
        val device = "b".repeat(24)
        var starred = false
        var revoked = false
        val client = CommunityClient { op,_,body ->
            when (op.substringBefore("?")) {
                "login" -> "CHANGE_REQUIRED"
                "activate" -> "a".repeat(43)
                "layout-index" -> "UT4\nES\t$rev\t1000\t120\tES, 5\t\t0\t0\n"
                "layout-favorite" -> { starred = true; "1" }
                "layout-share" -> "k".repeat(32)
                "devices" -> "UTD1\n$rev\tandroid\t10\t20\t1\n$device\twindows\t10\t20\t0\n"
                "device-revoke" -> { revoked = body.decodeToString() == "id=$device"; "OK" }
                else -> error("Unexpected operation")
            }.encodeToByteArray()
        }
        val bindings = mutableMapOf<String, Pair<String,String>>()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingTheme { CloudDialog(runtime,store,client,bindings,"main") {} }
            }
        }
        fun await(tag:String) {
            waitUntil(timeoutMillis=6000) { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        }
        fun click(tag:String) { await(tag); onNodeWithTag(tag).performClick() }
        onNodeWithTag("cloud-user").performTextInput("member")
        onNodeWithTag("cloud-password").performTextInput("temporary-test")
        click("cloud-login")
        await("cloud-repeat")
        onNodeWithTag("cloud-password").performTextInput("new-test-password")
        onNodeWithTag("cloud-repeat").performTextInput("new-test-password")
        click("cloud-login")
        click("cloud-star-0")
        click("cloud-options-0")
        assertTrue(starred)
        click("cloud-share")
        click("cloud-accept")
        await("cloud-code")
        click("cloud-close")
        click("cloud-devices")
        onNodeWithTag("cloud-revoke-0").assertDoesNotExist()
        click("cloud-revoke-1")
        click("cloud-accept")
        waitUntil(timeoutMillis=6000) { onAllNodesWithTag("cloud-revoke-1").fetchSemanticsNodes().isEmpty() }
        assertTrue(revoked)
        assertTrue(broker.placed.isEmpty())
    }
}
