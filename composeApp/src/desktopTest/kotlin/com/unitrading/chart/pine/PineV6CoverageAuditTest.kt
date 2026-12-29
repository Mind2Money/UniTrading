package com.unitrading.chart.pine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PineV6CoverageAuditTest {
    private val runner = PineV6ProbeExecution()
    private val header = "//@version=6\nindicator(\"Audit test\")\n"

    private fun evaluate(name: String, source: String, line: Int = 3, control: String? = null,
        expectation: JsonObject? = null, assertion: JsonObject? = null): JsonObject = runner.execute(buildJsonObject {
        put("id", "audit-test")
        put("name", name)
        put("source", header + source)
        put("target_line", line)
        put("intent", if (control != null) "negative" else "positive")
        control?.let { put("control", header + it) }
        expectation?.let { put("expectation", it) }
        assertion?.let { put("assertion", it) }
    })

    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content

    @Test fun expectedRuntimeErrorIsAnObservedPass() {
        val expected = buildJsonObject { put("exception", "expected error") }
        val result = evaluate("runtime.error", "runtime.error(\"expected error\")", expectation = expected)
        assertEquals("expected_exception", result.value("execute"))
        assertEquals("passed", result.value("behavior"))
        val different = evaluate("runtime.error", "runtime.error(\"different error\")", expectation = expected)
        assertEquals("runtime_exception", different.value("category"))
        assertEquals("failed", different.value("status"))
    }

    @Test fun negativeProbeOnlyPassesWhenItsControlCompiles() {
        val expected = buildJsonObject { put("diagnostic", "wrong_type") }
        val acceptedControl = evaluate("math.abs", "math.abs(true)", control = "math.abs(2)", expectation = expected)
        assertEquals("expected_compile_rejection", acceptedControl.value("category"))
        val badControl = evaluate("math.abs", "math.abs(true)", control = "unknown_audit_name()", expectation = expected)
        assertEquals("control_rejected", badControl.value("category"))
        assertEquals("skipped", badControl.value("status"))
    }

    @Test fun typeObservationRecordsTheResolvedMethodAndReceiver() {
        val result = evaluate("array.get", "a = array.from(1.0, 2.0)\nplot(a.get(0))", line = 4)
        val call = result.getValue("observed_call").jsonObject
        assertEquals("array.get", call.value("name"))
        assertEquals("true", call.value("method"))
        assertTrue(result.toString().contains("series array<float>"))
        assertEquals("smoke", result.value("category"))
    }

    @Test fun emittedPlotCanPassOrFailAnIndependentAssertion() {
        val program = "a = array.from(4.0, 6.0)\na.push(8.0)\nplot(a.get(2))"
        val pass = evaluate("array.push", program, line = 4, assertion = buildJsonObject { put("plot", 8) })
        val fail = evaluate("array.push", program, line = 4, assertion = buildJsonObject { put("plot", 9) })
        assertEquals("behavior", pass.value("category"))
        assertEquals("assertion_mismatch", fail.value("category"))
    }

    @Test fun namedExternalFixtureHasDistinctEvidenceAndIsNotAnImplicitFallback() {
        val supplied = PineV6ProbeExecution(includeExternal = true)
        assertTrue(supplied.fixtureHash != runner.fixtureHash)
        assertEquals(supplied.fixtureHash, PineV6ProbeExecution(includeExternal = true).fixtureHash)
        for ((expression, expected) in mapOf(
            """request.dividends("NASDAQ:AAPL")""" to 0.25,
            """request.splits("NASDAQ:AAPL", splits.numerator)""" to 2.0,
            """request.earnings("NASDAQ:AAPL")""" to 1.2,
            """request.financial("NASDAQ:AAPL", "TOTAL_REVENUE", "FY")""" to 12345.0,
            """request.economic("US", "GDPQQ")""" to -0.5,
            """request.currency_rate(currency.USD, currency.EUR)""" to 0.8,
            """request.quandl("CFTC/SB_FO_ALL")""" to 101.0,
            """fixnan(request.seed("seed_crypto_santiment", "BTC_SENTIMENT_POSITIVE_TOTAL", close))""" to 0.61,
        )) {
            val row = buildJsonObject {
                put("id", "numeric-audit")
                put("name", expression.substringBefore('('))
                put("source", header + "plot($expression)")
                put("target_line", 3)
                put("intent", "positive")
                put("assertion", buildJsonObject { put("plot", expected) })
            }
            assertEquals("runtime_exception", runner.execute(row).value("category"), expression)
            val result = supplied.execute(row)
            assertEquals("behavior", result.value("category"), "$expression $result")
            assertEquals("passed", result.value("behavior"))
        }
    }

    @Test fun absentSyntheticRequestFeedIsRecordedSeparately() {
        val result = evaluate("request.security", "plot(request.security(syminfo.tickerid, \"120\", close))")
        assertEquals("data_unavailable", result.value("execute"))
        assertEquals("skipped", result.value("status"))
    }
}
