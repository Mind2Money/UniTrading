package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.cloud.*
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TabletCloudLayoutTest {
    @Test fun openingInANewTabKeepsTheOriginalAndIgnoresGlobalFiles() {
        val local = mapOf(CloudArchive.PREF to """{"favoriteMinutes":[1,5],"workspaceOrder":["main"]}""",
            "indicators-v1.json" to "first")
        val source = CloudArchive(3, mapOf(
            CloudArchive.PREF to """{"favoriteMinutes":[15],"lastTimeframeSeconds":300}""",
            "indicators-v1.json" to "second", "theme-v1.json" to "private", "indicator-library-v1.json" to "private"))
        val result = source.appendTab(local, "main", "c1")
        val prefs = Json.parseToJsonElement(result.getValue(CloudArchive.PREF)).jsonObject
        assertEquals("c1", prefs.getValue("selectedWorkspace").jsonPrimitive.content)
        assertEquals(listOf("main", "c1"), prefs.getValue("workspaceOrder").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("[1,5]", prefs["favoriteMinutes"].toString())
        assertEquals("first", result["indicators-v1.json"])
        assertEquals("second", result["chart-6331-indicators-v1.json"])
        assertFalse("theme-v1.json" in result || "indicator-library-v1.json" in result)
        assertFailsWith<IllegalArgumentException> { source.appendTab(result, "c1", "c1") }
        assertFailsWith<IllegalArgumentException> { source.appendTab(result, "main", "c2") }
    }

    @Test fun recentOrderDoesNotCrossLogins() {
        val recent = RecentTabletLayouts()
        val entries = listOf("A", "B", "C", "D").mapIndexed { i, name ->
            RemoteLayout(name, "", i.toLong(), 0, "", favorite = i == 1)
        }
        recent.opened(1L, "A")
        assertEquals("CBAD", recent.ordered(1L, entries, "C").joinToString("") { it.title })
        assertEquals("BDCA", recent.ordered(2L, entries).joinToString("") { it.title })
    }

    @Test fun tabletOpensCompactLayoutActionsAtTheChartButton() =
        runDesktopComposeUiTest(width = 1024, height = 768) {
            val layouts = AndroidLayouts(MemorySnapshotStore())
            val runtime = TradingRuntime(layouts.snapshots, includeDemoBrokers = true).apply { paused.value = true }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID,
                    LocalTabletWorkspace provides true) {
                    AndroidLayoutHost(runtime, layouts) {
                        TradingTheme {
                            Box(Modifier.requiredSize(1024.dp, 768.dp)) {
                                CommunityLayoutButton(checkNotNull(LocalCommunity.current), "main")
                            }
                        }
                    }
                }
            }
            onNodeWithTag("chart-layout-settings").performClick()
            onNodeWithTag("cloud-auto").assertIsDisplayed()
            assertTrue(onNodeWithTag("community-dialog").fetchSemanticsNode().boundsInRoot.width in 246f..250f)
            onNodeWithTag("open-layouts").performClick()
            onNodeWithTag("device-save").performScrollTo().assertIsDisplayed()
            assertTrue(onNodeWithTag("community-dialog").fetchSemanticsNode().boundsInRoot.width in 573f..579f)
        }
}
