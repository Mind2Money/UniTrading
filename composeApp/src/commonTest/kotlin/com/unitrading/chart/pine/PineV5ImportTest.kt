package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.*

class PineV5ImportTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
    private val bars = List(4) { Candle(it * 60_000L, 1, 3, 1, 2) }
    private fun importV5(body: String, declaration: String = """indicator("Legacy")"""): PineScript {
        val draft = preparePineV5Import("//@version=5\n$declaration\n" + body.trimIndent())
        return compilePine(draft.source)
    }

    private fun plots(script: PineScript) =
        runPine(script, bars, instrument, Timeframe.M1).plots.map { it.values.toList() }

    @Test fun plainDraftUsesV6AndDoesNotReplaceStringsCommentsOrLineEndings() {
        val original = "\uFEFF// sample //@version=5\r\n  //@version = 5 // demo\r\nindicator(\"and //@version=5\")\r\nplot(ta.sma(close, 2))"
        assertTrue(offersPineV5Import(original))
        val draft = preparePineV5Import(original)
        assertTrue(draft.nativeV6)
        assertEquals(original.replace("version = 5", "version = 6"), draft.source)
        assertFalse(offersPineV5Import(draft.source))
        assertEquals(6, compilePine(draft.source).program.version)
        assertFailsWith<PineException> { compilePine(original) }
    }

    @Test fun compileErrorsKeepOriginalLineNumbersAndUnsupportedInputsAreDiagnosed() {
        val source = "// license\n//@version=5\nindicator(\"x\")\nplot(unknown ? 1 : 0)"
        val staged = preparePineV5Import(source)
        assertFalse(staged.nativeV6)
        assertTrue(staged.notes.first().contains("4"))
        assertEquals(4, assertFailsWith<PineException> { compilePine(staged.source) }.line)
        for (bad in listOf("strategy(\"X\")", "library(\"X\")", "//@version=6", "import owner/Name/1", "plot(close, transp=10)")) {
            assertEquals(2, assertFailsWith<PineException> { preparePineV5Import("//@version=5\n$bad") }.line)
        }
        assertFalse(offersPineV5Import(staged.source))
        assertFailsWith<PineException> { preparePineV5Import(staged.source) }
        assertFailsWith<PineException> { preparePineV5Import("//@version=6\nindicator(\"x\")") }
    }

    @Test fun missingBooleanHistoryIsNotFalseAndNzUsesTheBooleanDefault() {
        val result = plots(importV5("""
            bool unknown = na
            flag = close > open
            prior = flag[1]
            plot(na(unknown) ? 1 : 0)
            plot(na(prior) ? 1 : 0)
            plot(nz(prior) == false ? 1 : 0)
            plot(nz(prior, true) ? 1 : 0)
            plot(na(close[1] > open) ? 1 : 0)
            plot(na(fixnan(prior)) ? 1 : 0)
        """))
        assertEquals(List(4) { 1.0 }, result[0])
        assertEquals(List(4) { 1.0 }, result[3])
        for (i in listOf(1, 2, 4, 5)) assertEquals(listOf(1.0, 0.0, 0.0, 0.0), result[i])
    }

    @Test fun numericConditionsAndEagerBooleanCallsRetainTheirSideEffects() {
        val script = importV5("""
            count(a) =>
                a.push(1)
                true
            a = array.new_int()
            p = false and count(a)
            q = true or count(a)
            bool enabled = bar_index
            if bar_index
                a.push(2)
            plot(a.size())
            plot(enabled ? 2 : 1)
            plot(bar_index ? 1 : 0)
        """)
        assertEquals(5, script.program.version)
        val values = plots(script)
        assertEquals(listOf(2.0, 3.0, 3.0, 3.0), values[0])
        assertEquals(listOf(1.0, 2.0, 2.0, 2.0), values[1])
        assertEquals(listOf(0.0, 1.0, 1.0, 1.0), values[2])
    }

    @Test fun fixedForBoundStillAdvancesOnContinueAndConstantDivisionTruncates() {
        val values = plots(importV5("""
            limit = 2
            n = 0
            for j = 0 to limit
                n += 1
                limit := 0
                continue
            half = 5 / 2
            plot(n)
            plot(half)
            plot(-5 / 2)
            plot(5.0 / 2)
            plot(bar_index / 2)
        """))
        assertEquals(listOf(3.0, 2.0, -2.0, 2.5, 1.5), values.map { it.last() })
    }

    @Test fun requestsDefaultToStaticAndDynamicRequiresExplicitOptIn() {
        val body = """plot(request.security("", "5", close))"""
        val static = importV5(body)
        assertFalse(static.dynamicRequests)
        assertTrue(static.settingsInputs.none { it.key == PINE_STRICT_REQUESTS_INPUT })
        val dynamic = importV5(body, """indicator("Requests", dynamic_requests=true)""")
        assertTrue(dynamic.dynamicRequests)
        assertEquals("false", dynamic.settingsInputs.single { it.key == PINE_STRICT_REQUESTS_INPUT }.defaultValue)
        assertFailsWith<PineException> { importV5("""
            if close > open
                a = request.security("", "5", close)
            plot(close)
        """) }
    }

    @Test fun convertedInputsRetainIntegerDefaultsAndTheOriginalTrailingComment() {
        val source = "//@version=5// copyright\nindicator(\"X\")\nx = 7\nn = input.int(x / 2)\nplot(n)"
        val draft = preparePineV5Import(source)
        assertTrue(draft.source.contains("// copyright"))
        val script = compilePine(draft.source)
        assertEquals("3", script.inputs.single().defaultValue)
        assertEquals(List(4) { 3.0 }, plots(script).single())
        assertFalse(offersPineV5Import("//@version=6\nindicator(\"x\")\ns=\"\"\"\n//@version=5\n\"\"\""))
    }

    @Test fun nativeV6DoesNotInheritTheCompatibilityRules() {
        for (body in listOf("bool x = na", "plot(na(true) ? 1 : 0)", "plot(bar_index ? 1 : 2)", "plot(nz(true) ? 1 : 2)"))
            assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"X\")\n$body") }
        assertEquals(2.5, plots(compilePine("//@version=6\nindicator(\"X\")\nplot(5 / 2)")).single().last())
    }
}
