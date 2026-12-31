package com.unitrading.app

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class TradingPreferencesTest {
    @Test fun modifierOnlyBindingsCannotReplaceOrTriggerTradingOrReplayShortcuts() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        val original = TradingShortcuts(mapOf(TradingAction.BUY to "B"), replayHoldKey = "F8")
        assertTrue(controller.setShortcuts(original))
        for (chord in listOf("Shift", "Alt", "Win", "Ctrl", "Meta", "Ctrl+Alt", "Shift+Meta", "Ctrl+Alt+Shift+Meta")) {
            for (action in TradingAction.entries) {
                val invalid = original.copy(bindings = mapOf(action to chord))
                assertNull(invalid.actionFor(chord))
                assertFalse(controller.setShortcuts(invalid))
            }
            assertFalse(controller.setShortcuts(original.copy(replayHoldEnabled = true, replayHoldKey = chord)))
        }
        assertEquals(original, controller.preferences.value.effectiveShortcuts)
        assertEquals(original, TradingPreferencesController(store).preferences.value.effectiveShortcuts)
    }

    @Test fun boundedTextScaleMigratesAndRestoresWithoutChangingHotkeys() = runTest {
        val store = MemorySnapshotStore()
        for (raw in listOf("{}", """{"fontPercent":-1}""", """{"fontPercent":111}""", """{"fontPercent":150}""")) {
            store.write(TradingPreferencesController.KEY, raw)
            assertEquals(UiFontSize.STANDARD, TradingPreferencesController(store).preferences.value.fontSize)
        }
        val controller = TradingPreferencesController(store)
        assertEquals(listOf(95, 100, 105, 110), UiFontSize.entries.map { it.percent })
        controller.setTradingKeys(TradingKeys.ARROWS)
        for (size in UiFontSize.entries) {
            assertTrue(controller.setFontSize(size))
            val restored = TradingPreferencesController(store).preferences.value
            assertEquals(size, restored.fontSize)
            assertEquals(TradingKeys.ARROWS, restored.tradingKeys)
            assertFalse(restored.keyboardTrading)
        }
    }

    @Test fun customKeysSurviveRestartWithoutArmingTheMasterSwitch() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"tradingKeys":"ARROWS"}""") }
        val controller = TradingPreferencesController(store)
        val arrows = TradingShortcuts.from(TradingKeys.ARROWS)
        assertEquals(arrows, controller.preferences.value.effectiveShortcuts)
        val custom = TradingShortcuts(mapOf(TradingAction.BID to "B", TradingAction.ASK to "F4"),
            listOf("0.15", "2", "5", "12"))
        assertTrue(controller.setShortcuts(custom))
        val restored = TradingPreferencesController(store)
        assertEquals(custom, restored.preferences.value.shortcuts)
        assertFalse(restored.preferences.value.keyboardTrading)
        assertTrue(restored.setShortcuts(TradingShortcuts(emptyMap())))
        assertTrue(TradingPreferencesController(store).preferences.value.effectiveShortcuts.bindings.isEmpty())
        assertTrue(restored.setShortcuts(arrows))
        assertNull(restored.preferences.value.shortcuts)
    }

    @Test fun everyActionAndReplayRejectNewModifiedKeysWithoutReplacingExistingSettings() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        val plain = TradingShortcuts(mapOf(TradingAction.BUY to "B"), replayHoldKey = "F8")
        assertTrue(controller.setShortcuts(plain))
        val stored = store.read(TradingPreferencesController.KEY)
        for (key in listOf("Shift+B", "Ctrl+B", "Alt+B", "Meta+B", "Ctrl+Alt+Shift+Meta+F8", "Alt+Shift+S")) {
            assertTrue(availableTradingKey(key)) // Valid in an older profile, never a new assignment.
            for (action in TradingAction.entries) {
                assertFalse(controller.setShortcuts(plain.copy(bindings = mapOf(action to key))))
            }
            for (enabled in listOf(true, false)) {
                assertFalse(controller.setShortcuts(plain.copy(replayHoldEnabled = enabled, replayHoldKey = key)))
            }
        }
        assertEquals(stored, store.read(TradingPreferencesController.KEY))
        assertEquals(plain, controller.preferences.value.effectiveShortcuts)
        assertNull(plain.actionFor("Ctrl+B"))
        assertTrue(controller.setShortcuts(plain.copy(bindings = mapOf(TradingAction.INCREASE to "NumAdd"))))
    }

    @Test fun savedChordsSurviveUnrelatedEditsButCannotMoveOrReturnAfterRemoval() = runTest {
        val store = MemorySnapshotStore()
        store.write(TradingPreferencesController.KEY,
            """{"keyboardTrading":true,"shortcuts":{"bindings":{"BUY":"Ctrl+B","LATEST":"Alt+Shift+S"},"replayHoldKey":"Meta+F8"}}""")
        val controller = TradingPreferencesController(store)
        val old = assertNotNull(controller.preferences.value.shortcuts)
        assertEquals(TradingAction.BUY, old.actionFor("Ctrl+B"))
        assertEquals(TradingAction.LATEST, old.actionFor("Alt+Shift+S"))
        assertNull(old.actionFor("B"))
        assertFalse(controller.setShortcuts(old.copy(bindings = mapOf(TradingAction.SELL to "Ctrl+B"))))
        assertFalse(controller.setShortcuts(old.copy(bindings = mapOf(TradingAction.BUY to "Alt+B"))))
        assertFalse(controller.setShortcuts(old.copy(bindings = mapOf(TradingAction.SELL to "Meta+F8"))))
        assertFalse(controller.setShortcuts(old.copy(replayHoldKey = "Ctrl+B")))
        val edited = old.copy(bindings = old.bindings + (TradingAction.SELL to "S"),
            quantities = listOf("2", "3", "4", "5"), replayHoldEnabled = true)
        assertTrue(controller.setShortcuts(edited))
        val restored = TradingPreferencesController(store)
        assertTrue(restored.preferences.value.keyboardTrading)
        assertEquals(edited, restored.preferences.value.effectiveShortcuts)
        val singleKeys = edited.copy(bindings = mapOf(TradingAction.BUY to "B"), replayHoldKey = "Space")
        assertTrue(restored.setShortcuts(singleKeys))
        assertFalse(restored.setShortcuts(edited))
        assertFalse(restored.setShortcuts(singleKeys.copy(replayHoldKey = "Meta+F8")))
        assertEquals(singleKeys, TradingPreferencesController(store).preferences.value.effectiveShortcuts)
    }

    @Test fun duplicateReservedAndInvalidBindingsAreNeverActivated() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        for (chord in listOf("W", "Alt+H", "Ctrl+Z", "Shift+T", "Enter", "F13", "Ctrl+Ctrl+X")) {
            assertFalse(controller.setShortcuts(TradingShortcuts(mapOf(TradingAction.BUY to "W", TradingAction.SELL to chord))))
        }
        for (value in listOf("", "0.00", "0.0001", "-1", "1/2"))
            assertFalse(controller.setShortcuts(TradingShortcuts(emptyMap(), List(4) { value })))
        store.write(TradingPreferencesController.KEY,
            """{"keyboardTrading":true,"skipConfirmation":true,"shortcuts":{"bindings":{"BUY":"B","SELL":"B"}}}""")
        val restored = TradingPreferencesController(store)
        assertEquals(TradingPreferences(), restored.preferences.value)
        assertNotNull(restored.error.value)
    }

    @Test fun everyActionRejectsDuplicatesAndReservedKeysAtSaveAndDispatch() = runTest {
        val controller = TradingPreferencesController(MemorySnapshotStore())
        val original = TradingShortcuts(mapOf(TradingAction.CLOSE to "Y"))
        assertTrue(controller.setShortcuts(original))
        for (action in TradingAction.entries) {
            val other = if (action == TradingAction.BUY) TradingAction.SELL else TradingAction.BUY
            val duplicate = TradingShortcuts(mapOf(action to "Ctrl+Shift+F8", other to "Ctrl+Shift+F8"))
            assertNull(duplicate.actionFor("Ctrl+Shift+F8"))
            assertFalse(controller.setShortcuts(duplicate))
            for (key in listOf("Alt+T", "Alt+Shift+H", "Alt+J", "Alt+V", "Alt+C", "Alt+F", "Alt+R", "Alt+Shift+R",
                "Ctrl+Shift+Z", "Meta+V", "Ctrl+F4", "Alt+Shift+F4", "Meta+L", "Shift+T")) {
                val profile = TradingShortcuts(mapOf(action to key))
                assertNull(profile.actionFor(key))
                assertFalse(controller.setShortcuts(profile))
            }
        }
        assertEquals(original, controller.preferences.value.shortcuts)
        val editable = mutableMapOf(TradingAction.CLOSE to "K", TradingAction.SELL to "F9")
        assertTrue(controller.setShortcuts(TradingShortcuts(editable)))
        editable[TradingAction.CLOSE] = "F9"
        val saved = assertNotNull(controller.preferences.value.shortcuts)
        assertEquals(TradingAction.CLOSE, saved.actionFor("K"))
        assertEquals(TradingAction.SELL, saved.actionFor("F9"))
        assertNull(saved.actionFor("Shift+K"))
    }

    @Test fun displaySettingsMigrateAndDoNotChangeTradingPermissions() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"tradeSounds":false}""") }
        val controller = TradingPreferencesController(store)
        val initial = controller.preferences.value
        assertEquals(UiLanguage.CHINESE, initial.language)
        assertEquals(FloatingUnit.MONEY, initial.floatingUnit)
        assertTrue(controller.setLanguage(UiLanguage.ENGLISH))
        assertTrue(controller.setFloatingUnit(FloatingUnit.TICKS))
        assertEquals(initial.copy(language = UiLanguage.ENGLISH, floatingUnit = FloatingUnit.TICKS),
            TradingPreferencesController(store).preferences.value)
    }

    @Test fun workspaceAndReplayGuidesAreSavedIndependently() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"skipConfirmation":true}""") }
        val controller = TradingPreferencesController(store)
        assertTrue(controller.preferences.value.viewedGuides.isEmpty())
        assertTrue(controller.finishGuide(InterfaceGuide.WORKSPACE))
        assertEquals(setOf(InterfaceGuide.WORKSPACE), TradingPreferencesController(store).preferences.value.viewedGuides)
        assertTrue(controller.finishGuide(InterfaceGuide.REPLAY_SETUP))
        val restored = TradingPreferencesController(store).preferences.value
        assertEquals(setOf(InterfaceGuide.WORKSPACE, InterfaceGuide.REPLAY_SETUP), restored.viewedGuides)
        assertTrue(restored.skipConfirmation)
    }

    @Test fun exitSavingDefaultsOnForNewAndExistingSettingsAndSurvivesRestart() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"skipConfirmation":true}""") }
        val controller = TradingPreferencesController(store)
        assertTrue(controller.preferences.value.saveWorkspaceOnExit)
        assertTrue(controller.setSaveWorkspaceOnExit(false))
        assertFalse(TradingPreferencesController(store).preferences.value.saveWorkspaceOnExit)
        assertTrue(TradingPreferencesController(store).preferences.value.skipConfirmation)
        assertTrue(controller.setSaveWorkspaceOnExit(true))
        assertTrue(TradingPreferencesController(store).preferences.value.saveWorkspaceOnExit)
    }

    @Test fun confirmationDefaultsOnAndSettingSurvivesRestart() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        assertFalse(controller.preferences.value.skipConfirmation)
        assertTrue(controller.setSkipConfirmation(true))
        assertTrue(TradingPreferencesController(store).preferences.value.skipConfirmation)
        assertTrue(controller.setSkipConfirmation(false))
        assertFalse(TradingPreferencesController(store).preferences.value.skipConfirmation)
    }

    @Test fun damagedSettingsRestoreConfirmation() {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, "broken") }
        val controller = TradingPreferencesController(store)
        assertFalse(controller.preferences.value.skipConfirmation)
        assertFalse(controller.preferences.value.keyboardTrading)
        assertFalse(controller.preferences.value.tradeSounds)
        assertNotNull(controller.error.value)
    }

    @Test fun tradeSoundsRequireOptInAndBothChoicesSurviveRestart() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"skipConfirmation":true,"keyboardTrading":true}""") }
        val controller = TradingPreferencesController(store)
        assertFalse(TradingPreferences().tradeSounds)
        assertFalse(controller.preferences.value.tradeSounds, "a missing preference keeps fills silent")
        assertTrue(controller.setTradeSounds(true))
        assertTrue(TradingPreferencesController(store).preferences.value.tradeSounds)
        assertNull(controller.error.value)
        assertTrue(controller.setTradeSounds(false))
        val expected = TradingPreferences(skipConfirmation = true, keyboardTrading = true, tradeSounds = false)
        assertEquals(expected, controller.preferences.value, "the other settings stay as they were")
        assertEquals(expected, TradingPreferencesController(store).preferences.value)
        assertTrue(controller.setTradeSounds(true))
        assertTrue(TradingPreferencesController(store).preferences.value.tradeSounds)
    }

    @Test fun orderPageStartsAsTheSheetAndTheChosenPageSurvivesRestart() = runTest {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"skipConfirmation":true,"tradeSounds":false}""") }
        val controller = TradingPreferencesController(store)
        assertEquals(OrderPanelLayout.SHEET, TradingPreferences().orderPanelLayout)
        assertEquals(OrderPanelLayout.SHEET, controller.preferences.value.orderPanelLayout, "settings saved before there was a choice open the sheet")
        assertNull(controller.error.value)
        assertEquals(listOf("上滑面板", "停靠下单栏", "独立弹窗"), OrderPanelLayout.entries.map { it.label })
        for (layout in listOf(OrderPanelLayout.DOCKED, OrderPanelLayout.POPUP, OrderPanelLayout.SHEET, OrderPanelLayout.POPUP)) {
            assertTrue(controller.setOrderPanelLayout(layout))
            val expected = TradingPreferences(skipConfirmation = true, tradeSounds = false, orderPanelLayout = layout)
            assertEquals(expected, controller.preferences.value, "the other settings stay as they were")
            assertEquals(expected, TradingPreferencesController(store).preferences.value)
        }
    }

    @Test fun aDockChosenBeforeTheSheetCameBackIsKept() {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"orderPanelLayout":"DOCKED"}""") }
        val controller = TradingPreferencesController(store)
        assertEquals(TradingPreferences(orderPanelLayout = OrderPanelLayout.DOCKED), controller.preferences.value)
        assertNull(controller.error.value)
    }

    @Test fun moreSettingsOfTheDockStartFoldedAndTheirStateSurvivesRestart() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        assertFalse(controller.preferences.value.orderMoreSettings)
        assertTrue(controller.setOrderPanelLayout(OrderPanelLayout.DOCKED))
        assertTrue(controller.setOrderMoreSettings(true))
        val expected = TradingPreferences(orderPanelLayout = OrderPanelLayout.DOCKED, orderMoreSettings = true)
        assertEquals(expected, controller.preferences.value)
        assertEquals(expected, TradingPreferencesController(store).preferences.value)
        assertTrue(controller.setOrderMoreSettings(false))
        assertEquals(expected.copy(orderMoreSettings = false), TradingPreferencesController(store).preferences.value)
    }

    @Test fun keyboardTradingStartsOffWithTheLetterKeysAndEachSettingKeepsTheOthers() = runTest {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        assertEquals(TradingPreferences(skipConfirmation = false, keyboardTrading = false, tradingKeys = TradingKeys.LETTERS), controller.preferences.value)
        assertTrue(controller.setKeyboardTrading(true))
        assertTrue(controller.setTradingKeys(TradingKeys.ARROWS))
        assertTrue(controller.setSkipConfirmation(true))
        val expected = TradingPreferences(skipConfirmation = true, keyboardTrading = true, tradingKeys = TradingKeys.ARROWS)
        assertEquals(expected, controller.preferences.value, "changing one setting leaves the others")
        assertEquals(expected, TradingPreferencesController(store).preferences.value, "and all of them survive a restart")
        assertTrue(controller.setKeyboardTrading(false))
        assertEquals(expected.copy(keyboardTrading = false), TradingPreferencesController(store).preferences.value)
    }

    @Test fun settingsSavedBeforeKeyboardTradingExistedLoadWithItOff() {
        val store = MemorySnapshotStore().apply { write(TradingPreferencesController.KEY, """{"skipConfirmation":true}""") }
        val controller = TradingPreferencesController(store)
        assertEquals(TradingPreferences(skipConfirmation = true), controller.preferences.value)
        assertNull(controller.error.value)
    }

    @Test fun failedSaveDoesNotSilentlyChangeTheSwitch() = runTest {
        val controller = TradingPreferencesController(object : SnapshotStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) { error("disk full") }
        })
        assertFalse(controller.setSkipConfirmation(true))
        assertFalse(controller.preferences.value.skipConfirmation)
        assertFalse(controller.saving.value)
        assertNotNull(controller.error.value)
        assertFalse(controller.setKeyboardTrading(true))
        assertFalse(controller.setTradingKeys(TradingKeys.ARROWS))
        assertFalse(controller.setTradeSounds(false))
        assertFalse(controller.setOrderPanelLayout(OrderPanelLayout.DOCKED))
        assertFalse(controller.setOrderMoreSettings(true))
        assertFalse(controller.setSaveWorkspaceOnExit(false))
        assertEquals(TradingPreferences(), controller.preferences.value, "keyboard trading never turns on without being saved")
    }
}
