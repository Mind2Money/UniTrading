package com.unitrading.ui

import com.unitrading.app.InterfaceLanguage
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingPreferencesController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class InterfaceLanguageTest {
    @Test fun changingLanguagePersistsWithoutResettingTradingPreferences() = runTest {
        val store = MemorySnapshotStore()
        store.write(TradingPreferencesController.KEY, """{"tradeSounds":false,"skipConfirmation":true}""")
        val prefs = TradingPreferencesController(store)
        assertEquals(InterfaceLanguage.CHINESE, prefs.preferences.value.language)
        assertTrue(prefs.setLanguage(InterfaceLanguage.ENGLISH))
        val restored = TradingPreferencesController(store).preferences.value
        assertEquals(InterfaceLanguage.ENGLISH, restored.language)
        assertEquals(prefs.preferences.value, restored)
        assertTrue(restored.skipConfirmation)
        assertEquals(false, restored.tradeSounds)
        assertTrue(prefs.setLanguage(InterfaceLanguage.CHINESE))
        assertEquals(InterfaceLanguage.CHINESE, TradingPreferencesController(store).preferences.value.language)
    }

    @Test fun catalogLocalizesContractLabelsAndTradeWarningsWithTheirValues() {
        val english = InterfaceLanguage.ENGLISH
        assertEquals("Language", english.text("界面语言"))
        assertEquals("Current contract verified", english.text("当前主力已核实"))
        assertEquals("Next candidate", english.text("下一候选月份"))
        assertEquals("You can reduce this position by up to 2 contracts. Close it before reversing direction.",
            english.text("减仓数量不能超过持仓的 2 张；反手请先平仓"))
        assertEquals("Latest note from the broker", english.text("Latest note from the broker"))
        assertEquals("当前主力已核实", InterfaceLanguage.CHINESE.text("当前主力已核实"))
    }
}
