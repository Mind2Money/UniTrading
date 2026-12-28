package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*
import kotlin.time.Clock

@OptIn(ExperimentalTestApi::class)
class CommunityShareTest {
    @Test fun existingPostsAndNewUsersHaveSeparateDefaults() {
        assertEquals(CommunityShareOptions(false, false), initialShareOptions(null, null))
        val old = SocialPost("d1", "first", origin = "Tradovate", board = "eval", amount = 50_000_000, rank = false)
        assertEquals(CommunityShareOptions(true, false), initialShareOptions(null, old))
        assertFalse(initialShareOptions(null, old.copy(public = false)).public)
        assertTrue(initialShareOptions(null, old.copy(rank = true)).rank)
        assertTrue(initialShareOptions(null, old.copy(amount = -1)).rank)
        assertTrue(initialShareOptions(null, old.copy(origin = "Demo", board = "demo")).rank)
        assertEquals(CommunityShareOptions(false, false),
            initialShareOptions(CommunityShareOptions(false, false), old.copy(rank = true)))
    }

    @Test fun preferencesSurviveRecreationWithoutStoringLoginOrAccountData() = runBlocking {
        val store = MemorySnapshotStore()
        val prefs = TradingPreferencesController(store)
        val key = assertNotNull(communityShareKey("Some_User"))
        assertEquals(key, communityShareKey("some_user"))
        assertNull(communityShareKey(" "))
        for (public in listOf(true, false)) for (rank in listOf(true, false)) {
            val value = CommunityShareOptions(public, rank)
            assertTrue(prefs.setCommunityShare(key, value))
            val reopened = TradingPreferencesController(store).preferences.value.communityShares
            assertEquals(value, reopened[key])
            assertNull(reopened[communityShareKey("other")!!])
            assertFalse(store.read(TradingPreferencesController.KEY)!!.contains("some_user", ignoreCase = true))
        }
    }

    @Test fun reopeningAndReplacingTodayPreserveBothSwitches() =
        runDesktopComposeUiTest(width = 1180, height = 840) {
            val base = OfflineOrderBroker()
            val session = base.openSession("100")
            val snapshot = MutableStateFlow(session.state.value.copy(
                dailyPnl = DailyPnl(65_000_000, 65_000_000, 0, updatedAtMs = Clock.System.now().toEpochMilliseconds())))
            val loss = MutableStateFlow(snapshot.value.copy(
                accountId = "101", dailyPnl = snapshot.value.dailyPnl!!.copy(realizedMicros = -10_000_000)))
            val broker = object : BrokerPlugin by base {
                override val accounts = base.accounts + AccountInfo("101", "第二个测试子账户")
                override val catalog = MutableStateFlow(BrokerCatalog(base.instruments, accounts))
                override fun openSession(accountId: String) = object : AccountSession by session {
                    override val account = accounts.single { it.id == accountId }
                    override val state = if (accountId == "100") snapshot else loss
                }
            }
            val store = MemorySnapshotStore()
            val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
            val posts = mutableListOf<JsonObject>()
            val api = CommunityActions({}, {}).apply {
                authorName = { "tester" }
                pine = CommunityPine({ 9L }) { _, op, bytes ->
                    check(op == "pine-social")
                    val body = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    when (body.getValue("op").jsonPrimitive.content) {
                        "read" -> buildJsonObject {
                            putJsonObject("me") { put("name", "tester") }
                            posts.lastOrNull()?.let { last ->
                                putJsonObject("mine") {
                                    put("item", "d1"); put("author", "tester")
                                    listOf("public", "rank", "amount", "origin", "board").forEach { put(it, last.getValue(it)) }
                                }
                            }
                        }.toString().encodeToByteArray()
                        "publish" -> { posts.add(body); """{"ok":true}""".encodeToByteArray() }
                        else -> error("Unexpected request")
                    }
                }
            }
            setContent { TradingTheme { CommunityWorkspace(api, runtime, broker, "100", Modifier.fillMaxSize(), {}, {}) } }
            fun open() {
                onNodeWithTag("community-share").performClick()
                waitUntil(timeoutMillis = 5000) {
                    onAllNodes(hasTestTag("social-publish") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
            }
            fun toggle(tag: String) = onNodeWithTag(tag).performScrollTo().performClick()
            fun post() {
                onNodeWithTag("social-publish").performClick()
                waitUntil(timeoutMillis = 5000) {
                    onAllNodesWithTag("social-publish").fetchSemanticsNodes().isEmpty() &&
                        onAllNodesWithText("管理分享").fetchSemanticsNodes().isNotEmpty()
                }
            }
            val visible = onNodeWithTag("social-public")
            val rank = onNodeWithTag("social-rank")
            open()
            visible.assertIsOff()
            rank.assertIsOff().assertIsNotEnabled()
            toggle("social-public")
            rank.assertIsOff().assertIsEnabled()
            toggle("social-rank")
            visible.assertIsOn()
            rank.assertIsOn()
            onNodeWithTag("social-account").performClick()
            onNodeWithText("第二个测试子账户", substring = true).performClick()
            rank.assertIsNotEnabled().assertIsOff()
            onNodeWithTag("social-account").performClick()
            onNodeWithText(base.accounts.first().name, substring = true).performClick()
            rank.assertIsEnabled().assertIsOn()
            assertTrue(posts.isEmpty())
            post()
            assertTrue(posts.single().getValue("public").jsonPrimitive.boolean)
            assertTrue(posts.single().getValue("rank").jsonPrimitive.boolean)

            open()
            rank.assertIsOn()
            toggle("social-rank")
            onNodeWithContentDescription("关闭").performClick()
            open()
            visible.assertIsOn()
            rank.assertIsOff()
            assertEquals(1, posts.size)
            toggle("social-public")
            rank.assertIsOff().assertIsNotEnabled()
            post()
            assertFalse(posts.last().getValue("public").jsonPrimitive.boolean)
            assertFalse(posts.last().getValue("rank").jsonPrimitive.boolean)

            open()
            visible.assertIsOff()
            toggle("social-public")
            rank.assertIsOff().assertIsEnabled()
            toggle("social-rank")
            toggle("social-public")
            rank.assertIsOff().assertIsNotEnabled()
            toggle("social-public")
            rank.assertIsOn()
            post()
            assertTrue(posts.last().getValue("rank").jsonPrimitive.boolean)
            assertTrue(base.placed.isEmpty())
            waitUntil(timeoutMillis = 5000) {
                runtime.tradingPreferences.preferences.value.communityShares[communityShareKey("tester")!!] == CommunityShareOptions()
            }
            assertEquals(CommunityShareOptions(),
                TradingPreferencesController(store).preferences.value.communityShares[communityShareKey("tester")!!])
        }
}
