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

    @Test fun shallowCopiesKeepTheSameNewMapAndMatrixDuringRollback() {
        val live = session("""
            type Book
                map<string, int> bids
                matrix<int> sizes
            type PairOfBooks
                Book firstBook
                Book secondBook
            varip PairOfBooks pair = na
            int bid = 0
            int size = 0
            if barstate.isrealtime
                if na(pair)
                    bids = map.new<string, int>()
                    bids.put("active", 10)
                    sizes = matrix.new<int>(1, 1, 20)
                    book = Book.new(bids, sizes)
                    pair := PairOfBooks.new(book, book.copy())
                Book mainBook = pair.firstBook
                Book shadow = pair.secondBook
                mainBook.bids.put("active", mainBook.bids.get("active") + 1)
                mainBook.sizes.set(0, 0, mainBook.sizes.get(0, 0) + 1)
                bid := shadow.bids.get("active")
                size := shadow.sizes.get(0, 0)
            plot(bid)
            plot(size)
        """)
        assertEquals(listOf(11.0, 21.0), live.tick(2, 102).current())
        assertEquals(listOf(11.0, 21.0), live.tick(2, 103).current())
        assertEquals(listOf(11.0, 21.0), live.tick(2, 104, confirmed = true).current())
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(12.0, 22.0), next.current())
    }

    @Test fun eligibleReferenceCollectionsRetainCycleAndIndependentOrdinaryFields() {
        val live = session("""
            type Node
                array<int> weights
                int ordinary = 0
                varip int ticks = 0
                varip Node peer
            varip array<Node> kept = array.new<Node>()
            varip map<string, Node> byKey = map.new<string, Node>()
            varip matrix<Node> byCell = matrix.new<Node>(1, 1)
            int arrayValue = 0
            int mapValue = 0
            int matrixValue = 0
            int ordinaryValue = 0
            int weight = 0
            if barstate.isrealtime
                if kept.size() == 0
                    item = Node.new(array.from(7))
                    peer = Node.new()
                    item.peer := peer
                    peer.peer := item
                    kept.push(item)
                    byKey.put("root", item)
                    byCell.set(0, 0, item)
                item = kept.first()
                peer = item.peer
                peer.peer.ticks += 1
                item.ordinary += 1
                item.weights.set(0, item.weights.get(0) + 1)
                spare = Node.new()
                spare.ticks := 99
                arrayValue := item.ticks
                mapValue := byKey.get("root").ticks
                matrixValue := byCell.get(0, 0).ticks
                ordinaryValue := item.ordinary
                weight := item.weights.get(0)
            plot(arrayValue)
            plot(mapValue)
            plot(matrixValue)
            plot(ordinaryValue)
            plot(weight)
        """)
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0, 8.0), live.tick(2, 102).current())
        assertEquals(listOf(2.0, 2.0, 2.0, 1.0, 8.0), live.tick(2, 103).current())
        assertEquals(listOf(3.0, 3.0, 3.0, 1.0, 8.0), live.tick(2, 104, confirmed = true).current())
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(4.0, 4.0, 4.0, 2.0, 9.0), next.current())
    }

    @Test fun collectionEligibilityDistinguishesPointAndMarketRowsFromDrawings() {
        val live = session("""
            varip array<chart.point> points = array.new<chart.point>()
            varip map<string, footprint> footprints = map.new<string, footprint>()
            varip matrix<volume_row> rows = matrix.new<volume_row>(1, 1)
            float price = 0.0
            if barstate.isrealtime
                if points.size() == 0
                    points.push(chart.point.from_index(bar_index, close))
                price := points.first().price
            plot(price)
            plot(footprints.size() + rows.rows())
        """)
        assertEquals(listOf(102.0, 1.0), live.tick(2, 102).current())
        assertEquals(listOf(102.0, 1.0), live.tick(2, 103).current())
        assertEquals(listOf(102.0, 1.0), live.tick(2, 104, confirmed = true).current())

        val bad = assertFailsWith<PineException> { compile("""
            type DrawingHolder
                array<box> boxes
            varip map<string, DrawingHolder> bad = map.new<string, DrawingHolder>()
            plot(0)
        """) }
        assertTrue(bad.detail.contains("varip") && bad.detail.contains("DrawingHolder"))
        compile("""
            type DrawingHolder
                array<box> boxes
            varip DrawingHolder direct = na
            plot(na(direct) ? 1 : 0)
        """)
    }

    @Test fun structuralSliceEditsUseARetainedBackingOrExplainTheRestriction() {
        val source = """
            var array<int> sourceArray = array.from(1, 2, 3, 4)
            varip array<int> firstSlice = na
            varip array<int> secondSlice = na
            int shared = 0
            if barstate.isrealtime
                if na(firstSlice)
                    firstSlice := sourceArray.slice(0, 2)
                    secondSlice := sourceArray.slice(1, 3)
                firstSlice.push(9)
                shared := secondSlice.get(1)
            plot(sourceArray.size())
            plot(shared)
        """
        val unsupported = assertFailsWith<PineException> { session(source).tick(2, 102) }
        assertTrue(unsupported.detail.contains("同一源数组") && unsupported.detail.contains("修改长度"))

        val live = session(source.replace("var array<int> sourceArray", "varip array<int> sourceArray"))
        assertEquals(listOf(5.0, 9.0), live.tick(2, 102).current())
        assertEquals(listOf(6.0, 9.0), live.tick(2, 103).current())
        assertEquals(listOf(7.0, 9.0), live.tick(2, 104, confirmed = true).current())
    }

    @Test fun nestedVaripSliceRetainsSharedIntermediateWindowSize() {
        val live = session("""
            varip array<int> backing = array.from(1, 2, 3, 4)
            var array<int> middle = backing.slice(1, 3)
            varip array<int> child = na
            int shared = 0
            if barstate.isrealtime
                if na(child)
                    child := middle.slice(1, 2)
                if child.size() > 1
                    shared := middle.get(2)
                child.push(9)
            plot(backing.size())
            plot(middle.size())
            plot(na(child) ? 0 : child.size())
            plot(shared)
        """)
        assertEquals(listOf(5.0, 3.0, 2.0, 0.0), live.tick(2, 102).current())
        assertEquals(listOf(6.0, 4.0, 3.0, 9.0), live.tick(2, 103).current())
        assertEquals(listOf(7.0, 5.0, 4.0, 9.0), live.tick(2, 104, confirmed = true).current())
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(8.0, 6.0, 5.0, 9.0), next.current())
    }

    @Test fun historicalVaripCollectionRestoresNewElementsOnTheFirstOpenBar() {
        assertFirstOpenBarCollectionRollback("varip array<Node> kept = array.new<Node>()", "kept")
    }

    @Test fun historicalVaripFieldCollectionRestoresNewElementsOnTheFirstOpenBar() {
        assertFirstOpenBarCollectionRollback("""
            type Holder
                varip array<Node> elements
            var Holder holder = Holder.new(array.new<Node>())
        """.trimIndent(), "holder.elements")
    }

    private fun assertFirstOpenBarCollectionRollback(declaration: String, retained: String) {
        val script = """
            type Node
                array<int> weights
            @declaration@
            int weight = 0
            if barstate.isrealtime
                if @retained@.size() == 0
                    node = Node.new(array.from(7))
                    @retained@.push(node)
                node = @retained@.first()
                node.weights.set(0, node.weights.get(0) + 1)
                weight := node.weights.get(0)
            plot(weight)
        """.trimIndent().replace("@declaration@", declaration).replace("@retained@", retained)
        val live = session(script)
        assertEquals(listOf(8.0), live.tick(2, 102).current())
        assertEquals(listOf(8.0), live.tick(2, 103).current())
        assertEquals(listOf(8.0), live.tick(2, 104, confirmed = true).current())
        val next = assertNotNull(live.update(history + bar(2, 104) + bar(3, 105), realtime = true, lastConfirmed = false))
        assertEquals(listOf(9.0), next.current())
    }
}
