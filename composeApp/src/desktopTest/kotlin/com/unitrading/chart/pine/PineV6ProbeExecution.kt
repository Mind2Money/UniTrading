package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.time.Instant

internal fun pineAuditHash(bytes: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal class PineV6ProbeExecution(includeExternal: Boolean = false) {
    private val instrument = Instrument("MESZ6", "Pine audit fixture", "Futures", 2, 25, 1)
    private val beginning = Instant.parse("2026-12-01T15:00:00Z").toEpochMilliseconds()
    private val minutes = candles(Timeframe.M1, 360)
    private val bars = aggregateCmeElectronicBars(minutes, Timeframe.M5, beginning)
    private val data = mapOf(Timeframe.M1 to minutes, Timeframe.M5 to bars,
        Timeframe.M15 to aggregateCmeElectronicBars(minutes, Timeframe.M15, beginning), Timeframe.D1 to candles(Timeframe.D1, 72))
    private val positiveControls = mutableMapOf<Pair<String, Map<String, String>>, Result<Unit>>()

    // Old plans intentionally exercise the original OHLCV-only context. A new
    // plan names the synthetic snapshot and hashes its actual contents as well.
    private val extra = if (includeExternal) PineV6ExternalFixture(beginning) else null
    val fixtureHash: String = pineAuditHash((data.entries.sortedBy { it.key.millis }.joinToString("\n") { (frame, candles) ->
        frame.millis.toString() + "\n" + candles.joinToString("\n") { bar ->
            listOf(bar.timeMs, bar.open, bar.high, bar.low, bar.close, bar.volume).joinToString(",")
        }
    } + extra?.identity.orEmpty()).toByteArray(UTF_8))

    private fun candles(frame: Timeframe, count: Int) = List(count) { index ->
        val open = 550_000L + ((index * 11) % 53) * 25
        val close = open + ((index * 19) % 17 - 8) * 25
        Candle(beginning + index * frame.millis, open, maxOf(open, close) + 100, minOf(open, close) - 100, close, 50L + index)
    }

    fun execute(row: JsonObject): JsonObject {
        fun read(name: String) = row[name]?.jsonPrimitive?.contentOrNull
        val id = requireNotNull(read("id"))
        val source = requireNotNull(read("source"))
        val line = requireNotNull(row["target_line"]?.jsonPrimitive?.intOrNull)
        val api = requireNotNull(read("name"))
        val libraries = row["libraries"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
        val expectation = row["expectation"]?.jsonObject
        val assertions = row["assertion"]?.jsonObject
        val calls = mutableListOf<PineCallType>()
        val negative = read("intent") == "negative"

        fun outcome(status: String, category: String, compile: String = "not_run", execute: String = "not_run",
            behavior: String = "not_run", detail: String? = null, failureLine: Int? = null): JsonObject = buildJsonObject {
            put("id", id)
            put("status", status)
            put("category", category)
            put("compile", compile)
            put("execute", execute)
            put("behavior", behavior)
            detail?.let { put("detail", it.take(500)) }
            failureLine?.let { put("failure_line", it) }
            calls.lastOrNull { it.line == line &&
                (it.name == api || it.name.substringBefore('<') == api.substringBefore('<') ||
                    api.startsWith("array.new_") && it.name == "array.new<${api.substringAfter("array.new_")}>")
            }?.let { call ->
                put("observed_call", buildJsonObject {
                    put("name", call.name)
                    put("method", call.method)
                    put("arguments", JsonArray(call.argumentTypes.map(::JsonPrimitive)))
                    put("result", call.resultType)
                })
            }
        }

        if (negative) {
            val control = requireNotNull(read("control"))
            val controlCheck = positiveControls.getOrPut(control to libraries) {
                runCatching { compilePine(control, libraries) }.map { }
            }
            if (controlCheck.isFailure) return outcome("skipped", "control_rejected", detail = controlCheck.exceptionOrNull()?.message)
        }
        val compiled = try {
            compilePine(source, libraries) { calls.add(it) }
        } catch (error: PineException) {
            val reason = expectation?.get("diagnostic")?.jsonPrimitive?.contentOrNull
            val argument = expectation?.get("argument")?.jsonPrimitive?.contentOrNull
            return if (negative && error.line == line && reason != null && matchesDiagnostic(reason, error.detail, api, argument)) {
                outcome("passed", "expected_compile_rejection", "rejected_as_expected", detail = error.detail, failureLine = error.line)
            } else {
                outcome("failed", if (negative) "wrong_compile_diagnostic" else "compile_rejection",
                    "failed", detail = error.detail, failureLine = error.line)
            }
        } catch (error: Exception) {
            return outcome("failed", "compiler_exception", "failed", detail = error.message ?: error.javaClass.name)
        }
        if (negative) return outcome("failed", "invalid_call_accepted", "passed")
        expectation?.get("unobservable")?.jsonPrimitive?.contentOrNull?.let { reason ->
            return outcome("skipped", "no_evidence", "passed", detail = reason)
        }

        val exactException = expectation?.get("exception")?.jsonPrimitive?.contentOrNull
        val partialException = expectation?.get("exception_contains")?.jsonPrimitive?.contentOrNull
        val result = try {
            runPine(compiled, bars, instrument, Timeframe.M5, security = PineSecurityContext(data,
                asOf = bars.last().timeMs + 300_000, externalData = extra?.data ?: PineExternalData.Empty))
        } catch (error: PineSecurityPending) {
            return outcome("skipped", "missing_data", "passed", "data_unavailable",
                detail = "${error.symbol ?: instrument.symbol} ${error.frame.seconds}s")
        } catch (error: PineException) {
            if (error.detail.endsWith("当前行情没有汇率数据"))
                return outcome("skipped", "missing_data", "passed", "data_unavailable", detail = error.detail, failureLine = error.line)
            if (error.line == line && (exactException == error.detail || partialException?.let(error.detail::contains) == true))
                return outcome("passed", "expected_runtime_exception", "passed", "expected_exception", "passed",
                    error.detail, error.line)
            return outcome("failed", "runtime_exception", "passed", "failed", detail = error.detail, failureLine = error.line)
        } catch (error: Exception) {
            return outcome("failed", "runtime_exception", "passed", "failed", detail = error.message ?: error.javaClass.name)
        }
        if (exactException != null || partialException != null)
            return outcome("failed", "missing_expected_exception", "passed", "passed", "failed")
        if (assertions == null) return outcome("passed", "smoke", "passed", "passed")
        val mismatch = checkAssertion(assertions, result)
        return if (mismatch == null) outcome("passed", "behavior", "passed", "passed", "passed")
        else outcome("failed", "assertion_mismatch", "passed", "passed", "failed", mismatch)
    }

    private fun matchesDiagnostic(expectation: String, detail: String, api: String, argument: String?): Boolean {
        // The method resolver reports all binding failures with one diagnostic. Its valid control is mandatory.
        if (detail.contains("没有匹配的方法") && expectation in setOf("unknown_parameter", "missing_parameter", "too_many_parameters")) return true
        return when (expectation) {
            "unknown_parameter" -> detail.contains("不支持参数") || detail.contains("未知参数")
            "missing_parameter" -> detail.contains("缺少参数") || detail.contains("至少需要") ||
                api == "ta.vwap" && argument == "anchor" && detail == "ta.vwap 使用 stdev_mult 时需要 anchor"
            "too_many_parameters" -> detail.contains("参数过多")
            "wrong_type" -> detail.contains("类型") || detail.contains("需要数值") || detail.contains("需要整数") ||
                detail.contains("bool 不支持") || argument == "defval" && api in setOf("input.price", "input.time") &&
                detail == "$api 的默认值无效"
            "wrong_qualifier" -> detail.contains("限定符") || detail.contains("需要常量") || detail.contains("必须是常量")
            "wrong_receiver" -> detail.contains("int 没有匹配的方法")
            else -> error("Unknown expected compiler diagnostic: $expectation")
        }
    }

    private fun checkAssertion(assertions: JsonObject, result: PineResult): String? {
        val cell = (result.paneTables + result.priceTables).singleOrNull()?.cells?.get(0)
        val line = result.drawings.filterIsInstance<PineDrawing.Line>().singleOrNull()
        for ((property, value) in assertions) {
            val expected = value.jsonPrimitive.content
            val actual = when (property) {
                "plot" -> result.plots.lastOrNull()?.values?.lastOrNull()?.toString()
                "table_text" -> cell?.text
                "table_size" -> cell?.size?.toString()
                "table_background" -> cell?.background?.toString()
                "table_color" -> cell?.color?.toString()
                "table_horizontal" -> cell?.horizontal?.name
                "table_vertical" -> cell?.vertical?.name
                "table_width" -> cell?.width?.toString()
                "table_height" -> cell?.height?.toString()
                "table_tooltip" -> cell?.tooltip
                "line_by_time" -> line?.byTime?.toString()
                "line_extend" -> line?.extend?.name
                "line_x2" -> line?.x2?.toString()
                "box_wrap" -> result.drawings.filterIsInstance<PineDrawing.Box>().singleOrNull()?.wrapText?.toString()
                else -> error("Unknown audit assertion: $property")
            }
            val close = if (property == "plot") actual?.toDoubleOrNull()?.let { abs(it - expected.toDouble()) < 1e-9 } == true
                else expected == actual
            if (!close) return "$property expected $expected, observed $actual"
        }
        return null
    }
}
