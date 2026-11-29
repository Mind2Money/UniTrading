package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.app.BeginnerGuide
import com.unitrading.app.MemorySnapshotStore
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

class BeginnerGuideUiTest {
    @get:Rule val compose = createComposeRule()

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
