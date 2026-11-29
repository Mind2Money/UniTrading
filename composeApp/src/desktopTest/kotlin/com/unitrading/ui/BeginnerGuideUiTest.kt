package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.app.BeginnerGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

class BeginnerGuideUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun workspaceShowsGuideAndSettingsReopensIt() {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) }
        }
        compose.onNodeWithTag("beginner-guide").assertExists()
        compose.onNodeWithTag("beginner-guide-skip").performClick()
        compose.onNodeWithTag("beginner-guide").assertDoesNotExist()
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-beginner-guide").performScrollTo().performClick()
        compose.onNodeWithTag("beginner-guide").assertExists()
        compose.onNodeWithText("1 / 6").assertExists()
        compose.onNodeWithTag("beginner-guide-skip").performClick()
    }

    @Test fun firstUseCanSkipAndSettingsCanReopen() {
        val store = MemorySnapshotStore()
        val guide = BeginnerGuide(store)
        val page = mutableStateOf("")
        compose.setContent {
            Box(Modifier.size(375.dp, 740.dp)) {
                GuideWorkspace(guide, { page.value = it }) {
                    Text("图表", Modifier.guideAnchor("chart"))
                }
            }
        }
        compose.onNodeWithTag("beginner-guide").assertExists()
        compose.onNodeWithText("1 / 6").assertExists()
        compose.onNodeWithTag("beginner-guide-next").performClick()
        compose.onNodeWithText("行情与品种").assertExists()
        assertEquals("market", page.value)
        compose.onNodeWithTag("beginner-guide-previous").performClick()
        compose.onNodeWithText("图表与周期").assertExists()
        compose.onNodeWithTag("beginner-guide-skip").performClick()
        compose.onNodeWithTag("beginner-guide").assertDoesNotExist()
        assertEquals("completed", store.read("beginner-guide-v1"))

        val reopened = BeginnerGuide(store)
        reopened.showFirstTime()
        assertEquals(false, reopened.showing.value)
        compose.runOnIdle { guide.open() }
        compose.onNodeWithText("1 / 6").assertExists()
        repeat(5) { compose.onNodeWithTag("beginner-guide-next").performClick() }
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("beginner-guide").assertDoesNotExist()
    }
}
