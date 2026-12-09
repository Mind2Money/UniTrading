package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineIntrabarConformanceTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val history = listOf(bar(0, 100), bar(1, 101))

    private fun bar(index: Int, close: Int): Candle {
        val value = close * 100L
        return Candle(index * 60_000L, value, value, value, value, 1)
    }

    private fun compile(source: String) = compilePine("//@version=6\nindicator(\"Intrabar conformance\")\n${source.trimIndent()}")
    private fun session(source: String) = PineRealtimeSession(compile(source), instrument, Timeframe.M1, 0, 0, emptyMap())
    private fun PineRealtimeSession.tick(index: Int, close: Int, confirmed: Boolean = false) =
        assertNotNull(update(history + bar(index, close), realtime = true, lastConfirmed = confirmed))
    private fun PineResult.current() = plots.map { it.values.last() }

    @Test fun onceCommitsOnlyOnAClosingTickAndRetainsLogSideEffects() {
        val live = session("""
            var int normal = 0
            varip int ticks = 0
            varip int closes = 0
            if barstate.isrealtime
                once close > 101
                    normal += 1
                    ticks += 1
                    log.info("once tick")
                once barstate.isconfirmed
                    closes += 1
            plot(normal)
            plot(ticks)
            plot(closes)
        """)
        assertEquals(listOf(1.0, 1.0, 0.0), live.tick(2, 102).current())
        assertEquals(listOf(1.0, 2.0, 0.0), live.tick(2, 103).current())
        assertEquals(listOf(0.0, 2.0, 0.0), live.tick(2, 100).current())
        val close = live.tick(2, 104, confirmed = true)
        assertEquals(listOf(1.0, 3.0, 1.0), close.current())
        assertEquals(3, close.logs.count { it.message == "once tick" })
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(1.0, 3.0, 1.0), next.current())
    }

    @Test fun aliasesSeeVaripArrayEditsBeforeTheVaripDeclarationExecutesAgain() {
        val live = session("""
            var array<int> shared = array.new<int>(1, 0)
            before = shared.get(0)
            varip array<int> liveArray = shared
            liveArray.set(0, liveArray.get(0) + 1)
            plot(before)
            plot(shared.get(0))
        """)
        assertEquals(listOf(2.0, 3.0), live.tick(2, 102).current())
        assertEquals(listOf(3.0, 4.0), live.tick(2, 103).current())
        assertEquals(listOf(4.0, 5.0), live.tick(2, 104, confirmed = true).current())
    }

    @Test fun eligibleVaripCollectionsPersistByReferenceAcrossRollback() {
        val source = """
            var map<string, int> book = map.new<string, int>()
            var matrix<int> grid = matrix.new<int>(1, 1, 0)
            varip map<string, int> liveMap = book
            varip matrix<int> liveMatrix = grid
            liveMap.put("count", nz(liveMap.get("count")) + 1)
            liveMatrix.set(0, 0, liveMatrix.get(0, 0) + 2)
            plot(book.get("count"))
            plot(grid.get(0, 0))
        """.trimIndent()
        val live = session(source)
        assertEquals(listOf(3.0, 6.0), live.tick(2, 102).current())
        assertEquals(listOf(4.0, 8.0), live.tick(2, 103).current())
        assertEquals(listOf(5.0, 10.0), live.tick(2, 104, confirmed = true).current())
        val wrong = assertFailsWith<PineException> { compile("varip matrix<box> invalid = matrix.new<box>(1, 1)\nplot(0)") }
        assertEquals(3, wrong.line)
        assertTrue(wrong.detail.contains("varip") && wrong.detail.contains("box"))
    }

    @Test fun varipRecordKeepsItsIdAndOnlyItsMarkedFieldKeepsInterimEdits() {
        val live = session("""
            type Counter
                int ordinary = 0
                varip int kept = 0
            int ordinary = 0
            int kept = 0
            if barstate.isrealtime
                varip Counter owned = Counter.new()
                alias = owned
                alias.ordinary += 1
                alias.kept += 1
                ordinary := owned.ordinary
                kept := owned.kept
            plot(ordinary)
            plot(kept)
        """)
        assertEquals(listOf(1.0, 1.0), live.tick(2, 102).current())
        assertEquals(listOf(1.0, 2.0), live.tick(2, 103).current())
        assertEquals(listOf(1.0, 3.0), live.tick(2, 104, confirmed = true).current())
    }

    @Test fun newVaripObjectRestoresNestedRecordsAndShallowCollectionAliases() {
        val live = session("""
            type Leaf
                array<int> samples
                int ordinary = 0
                varip int ticks = 0
            type Tree
                Leaf left
                Leaf right
            varip Tree tree = na
            int shared = 0
            int separate = 0
            int kept = 0
            if barstate.isrealtime
                if na(tree)
                    leaf = Leaf.new(array.from(10))
                    tree := Tree.new(leaf, leaf.copy())
                Leaf left = tree.left
                Leaf right = tree.right
                left.samples.set(0, left.samples.get(0) + 1)
                left.ordinary += 1
                left.ticks += 1
                shared := right.samples.get(0)
                separate := left.ordinary * 10 + right.ordinary
                kept := left.ticks * 10 + right.ticks
            plot(shared)
            plot(separate)
            plot(kept)
        """)
        assertEquals(listOf(11.0, 10.0, 10.0), live.tick(2, 102).current())
        assertEquals(listOf(11.0, 10.0, 20.0), live.tick(2, 103).current())
        assertEquals(listOf(11.0, 10.0, 30.0), live.tick(2, 104, confirmed = true).current())
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(12.0, 20.0, 40.0), next.current())
    }

    @Test fun newlyCreatedVaripSliceStillWritesThroughTheOriginalAlias() {
        val live = session("""
            var array<int> original = array.from(0, 10, 20)
            varip array<int> retained = na
            int localValue = 0
            if barstate.isrealtime
                if na(retained)
                    retained := original.slice(1, 2)
                retained.set(0, retained.get(0) + 1)
                localValue := retained.get(0)
            plot(original.get(1))
            plot(localValue)
            plot(original.get(2))
        """)
        assertEquals(listOf(11.0, 11.0, 20.0), live.tick(2, 102).current())
        assertEquals(listOf(12.0, 12.0, 20.0), live.tick(2, 103).current())
        assertEquals(listOf(13.0, 13.0, 20.0), live.tick(2, 104, confirmed = true).current())
    }

    @Test fun skippedScopeKeepsVaripValueFromThePreviousTick() {
        val live = session("""
            int result = -1
            if close > 100
                varip int count = 0
                count += 1
                result := count
            plot(result)
        """)
        assertEquals(listOf(2.0), live.tick(2, 102).current())
        assertEquals(listOf(-1.0), live.tick(2, 99).current())
        assertEquals(listOf(3.0), live.tick(2, 103).current())
        assertEquals(listOf(4.0), live.tick(2, 104, confirmed = true).current())
    }
}
