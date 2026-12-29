package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

/** The actual worker, view, controls and analytics merger run offline. Only the HTTP peer is a fixture. */
@OptIn(ExperimentalTestApi::class)
class AnalyticsPrivateSyncUiTest {
    private val broker = BrokerDescriptor("tdv-private-login", "TDV", "", environment = BrokerEnvironment.REMOTE_DEMO)
    private val account = AccountInfo("private-child", "Evaluation")
    private val scope = LedgerAccount(broker, "login-alias", account.id)
    private val accountRef = checkNotNull(calendarAccount(broker, account.id, account.currency))
    private val store = MemorySnapshotStore()
    private val fixedClock = object : Clock { override fun now() = Instant.parse("2026-12-17T15:00:00Z") }
    private val cache = AnalyticsTradeCache(store, fixedClock)
    private val snapshot = AccountSnapshot(account.id, 50_000_000_000L, 50_000_000_000L)
    private val calls = CopyOnWriteArrayList<String>()
    private val day = LocalDate(2026, 12, 15)
    private val remote = run {
        val at = Instant.parse("2026-12-14T23:10:00Z").toEpochMilliseconds()
        val entry = Execution("201", "MNQH7", Side.BUY, 100, 2100000, at - 60_000L, "101")
        val exit = Execution("202", "MNQH7", Side.SELL, 100, 2100100, at, "102", tradingDay = day.toString())
        CalendarClose(day, ClosedTrade("pair-42", "position-42", entry.symbol, Side.BUY, 100,
            entry.price, exit.price, entry.timeMs, exit.timeMs, 1_500_000L, "private", 2_000_000L, 500_000L,
            evidence = TradeEvidence(entry, exit, TradeMatch.TDV_PAIR)))
    }
    @Volatile private var epoch: Long? = null
    @Volatile private var owner = ""
    @Volatile private var generation = 1L

    private val api = CommunityPine({ epoch }) { session, path, bytes ->
        assertEquals(1L, session, "The next community member must not read the first member's account")
        assertEquals("pine-social", path)
        val body = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals("privateCalendar", body.getValue("op").jsonPrimitive.content)
        assertEquals(accountRef.key, body.getValue("key").jsonPrimitive.content)
        val action = body.getValue("action").jsonPrimitive.content
        calls.add(action)
        buildJsonObject {
            put("ok", true)
            when (action) {
                "pull" -> {
                    val include = generation == 1L
                    val after = body.getValue("after").jsonPrimitive.long
                    put("first", "2026-11-01")
                    put("last", "2026-12-31")
                    put("blockedMs", if (include) 0L else fixedClock.now().toEpochMilliseconds())
                    put("after", if (include) 1L else 0L)
                    put("more", false)
                    put("rows", buildJsonArray { if (include && after == 0L) add(remote.wire()) })
                    put("days", buildJsonArray {
                        if (include) add(buildJsonArray { add(day.toString()); add(1); add(1_500_000L); add(0) })
                    })
                }
                "erase" -> {
                    assertEquals(generation, body.getValue("generation").jsonPrimitive.long)
                    generation++
                }
                else -> fail("A cloud-only close must never be pushed back or published")
            }
            put("generation", generation)
        }.toString().encodeToByteArray()
    }
    private val manager = PersonalCalendar(cache, api, { owner }, { listOf(accountRef) }, fixedClock, spacingMs = 0L)

    private fun ComposeUiTest.awaitText(tag: String, value: String) {
        waitUntil(timeoutMillis = 15_000) {
            onAllNodes(hasTestTag(tag) and hasText(value, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun checkReadOnly() {
        assertEquals(AccountSnapshot(account.id, 50_000_000_000L, 50_000_000_000L), snapshot)
        assertTrue(cache.rows.value.isEmpty())
        assertTrue(cache.history.books.value.isEmpty())
        assertNull(store.read("analytics-trades-v1"))
        assertNull(store.read("analytics-history-v1"))
        assertFalse(calls.any { it != "pull" && it != "erase" })
    }

    private fun ComposeUiTest.openAndSignIn(tablet: Boolean) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides tablet,
                LocalPersonalCalendar provides manager,
                LocalChartPlatform provides if (tablet) ChartPlatform.ANDROID else ChartPlatform.DESKTOP) {
                TradingTheme {
                    PersonalCalendarWorker(manager, broker.id, account.id)
                    AccountAnalyticsPage(account, snapshot.trades, Modifier.requiredSize(if (tablet) 420.dp else 1020.dp, 940.dp),
                        showHeading = false, ledgerAccount = scope, snapshot = snapshot, historyStore = cache.history)
                }
            }
        }
        // Show all loaded dates so this fixed CME fixture works even when the test clock moves on.
        onNodeWithTag("analytics-filter-range").performClick()
        onNodeWithTag("analytics-range-all").performClick()
        onNodeWithTag("analytics-value-net").assertTextEquals("—")
        onNodeWithTag("analytics-tab-review").performClick()
        awaitText("calendar-cloud-state", "登录社区后自动同步")
        onNodeWithTag("calendar-cloud-toggle").assertDoesNotExist()
        assertTrue(calls.isEmpty())
        onNodeWithTag("analytics-tab-overview").performClick()
        // Session changes are deliberately ordinary callbacks, not observable Compose state.
        owner = "member-one"
        epoch = 1L
        awaitText("analytics-value-net", "+1.50")
        assertEquals(listOf("pull"), calls.toList())
        checkReadOnly()
        onNodeWithTag("analytics-tab-review").performClick()
        awaitText("calendar-cloud-state", "已同步")
        onNodeWithTag("calendar-cloud-state").assertTextContains("1 天 · 1 笔", substring = true)
        onNodeWithText("仅自己可见", substring = true).assertExists()
    }

    @Test fun desktopAutomaticallyRestoresOnlyWhileSignedInToTheBoundCommunityAccount() =
        runDesktopComposeUiTest(width = 1080, height = 990) {
            openAndSignIn(tablet = false)
            onNodeWithTag("analytics-tab-overview").performClick()
            epoch = null
            owner = ""
            awaitText("analytics-value-net", "—")
            onNodeWithTag("analytics-tab-review").performClick()
            awaitText("calendar-cloud-state", "登录社区后自动同步")
            owner = "member-two"
            epoch = 2L
            awaitText("calendar-cloud-state", "绑定其他社区用户")
            onNodeWithTag("calendar-cloud-delete").assertDoesNotExist()
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals("—")
            assertEquals(listOf("pull"), calls.toList())
            checkReadOnly()
        }

    @Test fun tabletPauseResumeAndExplicitCloudEraseDoNotAffectTheBrokerOrLocalHistory() =
        runDesktopComposeUiTest(width = 760, height = 990) {
            openAndSignIn(tablet = true)
            onNodeWithTag("calendar-cloud-toggle").performScrollTo().performClick()
            awaitText("calendar-cloud-state", "已暂停")
            onNodeWithTag("calendar-cloud-delete").assertDoesNotExist()
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals("—")
            onNodeWithTag("analytics-tab-review").performClick()
            onNodeWithTag("calendar-cloud-toggle").performScrollTo().performClick()
            awaitText("calendar-cloud-state", "1 天 · 1 笔")
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals("+1.50")
            onNodeWithTag("analytics-tab-review").performClick()
            onNodeWithTag("calendar-cloud-delete").performScrollTo().performClick()
            onNodeWithTag("calendar-cloud-confirm").assertIsDisplayed()
            assertEquals(1L, generation)
            assertFalse("erase" in calls)
            onNodeWithTag("calendar-cloud-confirm").performClick()
            awaitText("calendar-cloud-state", "0 天 · 0 笔")
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals("—")
            assertEquals(2L, generation)
            assertEquals(listOf("pull", "pull", "erase", "pull"), calls.toList())
            checkReadOnly()
        }
}
