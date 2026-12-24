package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.ui.spreadLabel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.*

class FillAudioTest {
    private val entry = TradeFill("a", "order", "fill", OrderRole.ENTRY, "MCLG7", Side.SELL, OrderKind.LIMIT, true, false)
    private val voice = FillAudio(FillMode.PRODUCT)
    private val mnq = Instrument("@MNQ", "Micro", "Futures", 2, 25, 500000, isContinuous = true, tradeSymbol = "MNQH7")

    @Test fun priceAndTicksAreExactAndDoNotRequirePositiveSpread() {
        val quote = Quote(2784550, 2784600, 100)
        assertEquals("0.50 点  ·  2 跳", spreadLabel(mnq, quote, SpreadDisplay.BOTH, false))
        assertEquals("1 tick", spreadLabel(mnq.copy(symbol = "MCLG7", tickSize = 1), Quote(8129,8130,100), SpreadDisplay.TICKS, true))
        assertEquals("0 跳", spreadLabel(mnq, quote.copy(bid = quote.ask), SpreadDisplay.TICKS, false))
        assertEquals("0.50 点", spreadLabel(mnq.copy(tickSize = 0), quote, SpreadDisplay.BOTH, false))
        assertEquals("0.49 点", spreadLabel(mnq, quote.copy(bid = 2784551), SpreadDisplay.TICKS, false))
        assertEquals("—", spreadLabel(mnq, quote.copy(bid = quote.ask + 1), SpreadDisplay.BOTH, false))
        assertEquals("—", spreadLabel(mnq, null, SpreadDisplay.BOTH, false))
        assertEquals("—", spreadLabel(mnq.copy(tradeSymbol = null), quote, SpreadDisplay.BOTH, false))
        assertNull(spreadLabel(mnq, quote, SpreadDisplay.OFF, true))
    }

    @Test fun fillSideOnlyNamesAPositionWhenTheEntryWasVerified() {
        assertEquals("微型轻质原油期货空单已成交。", fillPhrase(entry, voice, false))
        assertEquals("Micro WTI Crude Oil Futures. Short position opened.", fillPhrase(entry, voice, true))
        assertEquals("M C L. Short position opened.", fillPhrase(entry, voice.copy(useCode = true), true))
        assertFalse("空单" in fillPhrase(entry.copy(opensPosition = false), voice, false))
        assertNull(entry.copy(opensPosition = false).slot())
        assertTrue("部分成交" in fillPhrase(entry.copy(partial = true), voice, false))
        assertEquals("微型轻质原油期货止损单已成交。", fillPhrase(entry.copy(role = OrderRole.STOP_LOSS), voice, false))
        assertEquals("微型轻质原油期货止盈单已成交。", fillPhrase(entry.copy(role = OrderRole.TAKE_PROFIT), voice, false))
        assertTrue(fillPhrase(entry.copy(symbol = "@MNQ", side = Side.BUY), voice, true).endsWith("Long position opened."))
    }

    @Test fun preferencesAndCustomFilesSurviveRestartWithoutReplacingTheMasterSwitch() = runTest {
        val store = MemorySnapshotStore()
        store.write(TradingPreferencesController.KEY, """{"tradeSounds":true}""")
        val c = TradingPreferencesController(store)
        assertEquals(FillMode.ORIGINAL, c.preferences.value.fillAudio.mode)
        assertTrue(c.setFillAudio(voice.copy(volume = 55)))
        assertTrue(c.setSpreadDisplay(SpreadDisplay.TICKS))
        val bytes = "RIFF1234WAVEdata".encodeToByteArray()
        c.audioFiles.save(FillSlot.SHORT, ImportedClip("short.wav", bytes))
        val restored = TradingPreferencesController(store)
        assertTrue(restored.preferences.value.tradeSounds)
        assertEquals(voice.copy(volume = 55), restored.preferences.value.fillAudio)
        assertEquals(SpreadDisplay.TICKS, restored.preferences.value.spreadDisplay)
        assertContentEquals(bytes, restored.audioFiles.load(FillSlot.SHORT)?.bytes)
        assertNull(restored.audioFiles.load(FillSlot.LONG))
        restored.audioFiles.save(FillSlot.SHORT, null)
        assertNull(c.audioFiles.load(FillSlot.SHORT))
        assertFailsWith<IllegalArgumentException> { ImportedClip("x.mp3", ByteArray(100)) }
    }

    @Test fun missingVoiceFallsBackToOriginalAndZeroVolumeStaysSilent() = runTest {
        val events = mutableListOf<String>()
        val player = object : TradeSoundPlayer {
            override suspend fun play(resourcePath: String) { events.add(resourcePath) }
        }
        val files = FillAudioFiles(MemorySnapshotStore())
        val prefs = TradingPreferences(tradeSounds = true, fillAudio = voice)
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, prefs, files, entry))
        assertEquals(PlaybackResult.MUTED, playFillAudio(player, prefs.copy(fillAudio = voice.copy(volume = 0)), files, entry))
        assertEquals(listOf(TradeSounds.entry), events)
    }

    @Test fun retiredModesRestoreOriginalWithoutResettingOtherPreferences() = runTest {
        assertEquals(listOf(FillMode.ORIGINAL, FillMode.PRODUCT, FillMode.CUSTOM), FillMode.entries.toList())
        for (removed in listOf("TONE", "CLASSIC")) {
            val store = MemorySnapshotStore()
            store.write(TradingPreferencesController.KEY,
                """{"tradeSounds":true,"orderMoreSettings":true,"spreadDisplay":"TICKS","fillAudio":{"mode":"$removed","language":"ENGLISH","useCode":true,"volume":43}}""")
            val first = TradingPreferencesController(store)
            assertNull(first.error.value)
            val expected = TradingPreferences(tradeSounds = true, orderMoreSettings = true,
                spreadDisplay = SpreadDisplay.TICKS, fillAudio = FillAudio(FillMode.ORIGINAL, SpeechLanguage.ENGLISH, true, 43))
            assertEquals(expected, first.preferences.value)
            assertTrue(first.setLanguage(UiLanguage.ENGLISH))
            assertFalse(removed in store.read(TradingPreferencesController.KEY).orEmpty())
            assertEquals(expected.copy(language = UiLanguage.ENGLISH), TradingPreferencesController(store).preferences.value)
        }
    }

    @Test fun customSlotsAndFailedSpeechKeepTheOriginalFillRole() = runTest {
        val events = mutableListOf<String>()
        val player = object : TradeSoundPlayer {
            override suspend fun play(resourcePath: String) { events.add(resourcePath) }
            override suspend fun playClip(bytes: ByteArray, volume: Int) {
                check(bytes.last() != 0.toByte())
                events.add("custom/$volume")
            }
        }
        val files = FillAudioFiles(MemorySnapshotStore())
        val custom = TradingPreferences(fillAudio = FillAudio(FillMode.CUSTOM))
        val profit = entry.copy(role = OrderRole.TAKE_PROFIT)
        val stop = entry.copy(role = OrderRole.STOP_LOSS)
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, custom, files, profit))
        assertEquals(TradeSounds.takeProfit, events.single())
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, custom.copy(fillAudio = voice), files, stop))
        assertTrue(events.last() in TradeSounds.stopLoss)
        val bytes = "RIFF1234WAVEdata".encodeToByteArray()
        files.save(FillSlot.SHORT, ImportedClip("test.wav", bytes))
        // The clip loads on a real dispatcher. Use the same clock for the playback timeout.
        assertEquals(PlaybackResult.PLAYED, withContext(Dispatchers.Default) { playFillAudio(player, custom, files, entry) })
        assertEquals("custom/100", events.last())
        // Previewing a pending deletion must ignore the still-saved clip.
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, custom, files, entry) { null })
        assertEquals(TradeSounds.entry, events.last())
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, custom, files, profit) {
            ImportedClip("bad.wav", bytes + byteArrayOf(0))
        })
        assertEquals(TradeSounds.takeProfit, events.last())
        assertEquals(PlaybackResult.FALLBACK, playFillAudio(player, custom, files, entry.copy(opensPosition = false)))
        assertEquals(TradeSounds.entry, events.last())
    }
}
