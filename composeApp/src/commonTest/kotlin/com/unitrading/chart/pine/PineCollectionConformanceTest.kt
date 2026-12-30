package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineCollectionConformanceTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val candle = Candle(0, 10000, 10000, 10000, 10000, 1)

    private fun compile(text: String) = compilePine("//@version=6\nindicator(\"Collection conformance\")\n${text.trimIndent()}")
    private fun plots(text: String) = runPine(compile(text), listOf(candle), instrument, Timeframe.M1).plots.map { it.values.single() }

    @Test fun matrixRowsUseArrayValuesAndRecheckMatrixSize() {
        val source = """
            rows = matrix.new<int>(1, 2, 0)
            rows.set(0, 1, 2)
            int sum = 0
            for [i, row] in rows
                if i == 0
                    rows.add_row(array_id=array.from(5, 7))
                sum += row.sum() * (i + 1)
            plot(sum)
        """.trimIndent()
        assertEquals(listOf(26.0), plots(source))
        val error = assertFailsWith<PineException> { compile(source.replace("row.sum()", "row + 1")) }
        assertEquals(9, error.line)
        assertTrue(error.detail.contains("数值") || error.detail.contains("array<int>"))
    }

    @Test fun rowsAndStridedColumnsRemainIndependentWhenTheMatrixChanges() {
        assertEquals(listOf(13.0, 2.0, 16.0, 18.0), plots("""
            m = matrix.new<int>(2, 3, 0)
            m.set(0, 1, 4)
            m.set(1, 1, 9)
            c = m.col(1)
            int total = 0
            for [i, row] in m
                m.set(i, 1, 10)
                total += row.get(1)
                row.set(1, 99)
            removed = m.remove_col(1)
            c.set(0, 7)
            removed.set(1, 8)
            plot(total)
            plot(m.columns())
            plot(c.sum())
            plot(removed.sum())
        """))
    }

    @Test fun mapDestructuringUsesKeyAndValueInInsertionOrder() {
        val source = """
            values = map.new<string, int>()
            values.put("B", 2)
            values.put("A", 1)
            string order = ""
            int total = 0
            for [key, value] in values
                order += key
                total := total * 10 + value
            plot(order == "BA" ? total : 0)
        """.trimIndent()
        assertEquals(listOf(21.0), plots(source))
        val invalid = source.replace("[key, value] in values", "value in values").replace("order += key", "order += \"B\"")
        val error = assertFailsWith<PineException> { compile(invalid) }
        assertEquals(8, error.line)
        assertTrue(error.detail.contains("映射") && error.detail.contains("[键, 值]"))
    }

    @Test fun collectionIdsCannotBeStoredDirectlyButUdtFieldsCanHoldThem() {
        val legal = """
            type Holder
                array<int> numbers
            item = Holder.new(array.from(4))
            items = array.from(item)
            copy = items.copy()
            copy.get(0).numbers.set(0, 7)
            plot(items.get(0).numbers.get(0))
        """
        assertEquals(listOf(7.0), plots(legal))
        for (inner in listOf("array.from(1)", "map.new<string, int>()", "matrix.new<float>(1, 1, 0.0)")) {
            val error = assertFailsWith<PineException> { compile("bad = array.from($inner)\nplot(1)") }
            assertEquals(3, error.line)
            assertTrue(error.detail.contains("集合") && error.detail.contains("元素"))
        }
    }

    @Test fun functionNamespaceAndMethodBothValidateTheActualCollectionReceiver() {
        val legal = """
            values = map.new<int, int>()
            values.put(1, 4)
            plot(map.get(values, 1))
            plot(values.get(1))
        """.trimIndent()
        assertEquals(listOf(4.0, 4.0), plots(legal))
        val wrongNamespace = assertFailsWith<PineException> { compile(legal.replace("map.get(values, 1)", "array.get(values, 1)")) }
        assertEquals(5, wrongNamespace.line)
        assertTrue(wrongNamespace.detail.contains("数组"))
        val wrongKey = assertFailsWith<PineException> { compile(legal.replace("values.get(1)", "values.get(\"1\")")) }
        assertEquals(6, wrongKey.line)
        assertTrue(wrongKey.detail.contains("映射键") && wrongKey.detail.contains("int"))
    }

    @Test fun typedRecordFieldDefaultsAllowBuiltinValuesButRejectExpressions() {
        val legal = """
            type Price
                float last = close
                bool touched
            sample = Price.new()
            plot(sample.touched ? 0.0 : sample.last)
        """.trimIndent()
        assertEquals(listOf(100.0), plots(legal))
        val error = assertFailsWith<PineException> { compile(legal.replace("last = close", "last = close + 1")) }
        assertEquals(4, error.line)
        assertTrue(error.detail.contains("字段") && error.detail.contains("默认值"))
    }
}
