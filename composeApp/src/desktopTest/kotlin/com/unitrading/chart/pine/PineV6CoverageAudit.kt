package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import kotlin.time.Instant

/** Export the registries the compiler actually consumes, and run reference-derived calls with local fixtures. */
internal object PineV6CoverageAudit {
    private val arrays = pineArraySignatures
    private val registrySources = linkedMapOf(
        "script" to mapOf("indicator" to indicatorSignature, "library" to pineLibrarySignature),
        "visual" to visualSignatures,
        "input" to pineInputSignatures,
        "function" to pineFunctionSignatures,
        "request" to pineRequestSignatures,
        "array" to arrays,
        "collection" to pineCollectionSignatures,
        "drawing" to pineObjectSignatures,
        "chart.point" to pineChartPointSignatures,
        "table" to pineTableSignatures,
        "footprint" to pineFootprintSignatures,
        "generic" to mapOf("array.new<type>" to pineGenericArraySignature, "map.new<type,type>" to pineGenericMapSignature,
            "matrix.new<type>" to pineGenericMatrixSignature),
        "parser alias" to arrays.filterKeys { it.startsWith("array.new<") }.mapKeys {
            "array.new_" + it.key.substringAfter('<').substringBefore('>')
        },
    )
    private val alternates = mapOf(
        "fill" to listOf(pineGradientFillSignature),
        "input.int" to listOf(numericInputOptionsSignature),
        "input.float" to listOf(numericInputOptionsSignature),
        "time" to listOf(pineTimeOffsetSignature, pineTimeSessionOffsetSignature),
        "time_close" to listOf(pineTimeOffsetSignature, pineTimeSessionOffsetSignature),
        "array.get" to listOf(pineArrayGetMatrixSignature),
        "array.set" to listOf(pineArraySetMatrixSignature),
    ) + pinePointDrawingSignatures.mapValues { listOf(it.value) } + pineLogLevels.keys.associateWith { listOf(pineLogFormatSignature) }

    private fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))

    private fun signature(name: String, source: String, signature: PineSignature, method: Boolean = false) = buildJsonObject {
        put("name", name)
        put("source", source)
        put("required", (signature.required - if (method) 1 else 0).coerceAtLeast(0))
        put("parameters", strings(if (method) signature.parameters.drop(1) else signature.parameters))
        put("unsupported", strings(signature.unsupported))
        signature.positionalVararg?.let { put("vararg", it) }
    }

    private fun methodNamespace(name: String) = name.substringBeforeLast('.')

    private fun registeredMethod(name: String, signature: PineSignature): Boolean = when (methodNamespace(name)) {
        "array", "line", "box", "label", "polyline", "linefill", "chart.point" -> signature.parameters.firstOrNull() == "id"
        "table" -> signature.parameters.firstOrNull() == "table_id"
        "map", "matrix", "footprint", "volume_row" -> signature.parameters.firstOrNull() == "id"
        else -> false
    }

    private fun registry() = buildJsonObject {
        put("signatures", buildJsonArray {
            for ((source, table) in registrySources) for ((name, signature) in table) add(signature(name, source, signature))
            for ((name, variants) in alternates) for (variant in variants) add(signature(name, "overload", variant))
        })
        put("methods", buildJsonArray {
            for ((source, table) in registrySources) for ((name, signature) in table) {
                if (registeredMethod(name, signature)) add(signature(name, source, signature, method = true))
            }
        })
        put("variables", strings((pineMarketNames + pineDrawingEnumerations + "na").sorted()))
        put("constants", strings((pineConstants.keys + listOf("true", "false")).sorted()))
        put("types", strings((declarationTypes + listOf("array", "map", "matrix", "const", "simple", "series")).sorted()))
        put("fields", strings(listOf("chart.point.index", "chart.point.time", "chart.point.price")))
        put("argumentAliases", buildJsonObject {
            for ((api, aliases) in pineArgumentAliases) put(api, buildJsonObject {
                for ((official, native) in aliases) put(official, native)
            })
        })
        put("taProbes", strings(pineTaProbes.map { it.api }))
    }

    private val instrument = Instrument("MESZ6", "Synthetic MES fixture", "Futures", 2, 25, 1)
    private val beginning = Instant.parse("2026-12-01T15:00:00Z").toEpochMilliseconds()
    private fun candles(frame: Timeframe, count: Int = 72) = List(count) { index ->
        val open = 550_000L + ((index * 11) % 53) * 25
        val close = open + ((index * 19) % 17 - 8) * 25
        Candle(beginning + index * frame.millis, open, maxOf(open, close) + 100, minOf(open, close) - 100, close, 50L + index)
    }

    private fun auditProbes(plan: JsonArray): JsonArray = buildJsonArray {
        val minutes = candles(Timeframe.M1, 360)
        val bars = aggregateCmeElectronicBars(minutes, Timeframe.M5, beginning)
        val data = mapOf(Timeframe.M1 to minutes, Timeframe.M5 to bars,
            Timeframe.M15 to aggregateCmeElectronicBars(minutes, Timeframe.M15, beginning), Timeframe.D1 to candles(Timeframe.D1))
        for (query in plan) {
            val row = query.jsonObject
            fun read(name: String) = row.getValue(name).jsonPrimitive.content
            fun error(phase: String, failure: Exception): JsonObject = buildJsonObject {
                put("id", read("id"))
                put("compile", if (phase == "compile") "failed" else "passed")
                put("execute", if (phase == "compile") "not_run" else if (failure is PineSecurityPending) "data_unavailable" else "failed")
                put("detail", (failure.message ?: failure.javaClass.simpleName).take(280))
            }
            val script = try {
                compilePine(read("source"))
            } catch (failure: Exception) {
                add(error("compile", failure))
                continue
            }
            try {
                runPine(script, bars, instrument, Timeframe.M5, security = PineSecurityContext(data))
                add(buildJsonObject { put("id", read("id")); put("compile", "passed"); put("execute", "passed") })
            } catch (failure: Exception) {
                add(error("execute", failure))
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "pineV6Coverage <probe plan JSON> <output directory>" }
        val plan = Json.parseToJsonElement(File(args[0]).readText()).jsonArray
        val output = File(args[1]).also { it.mkdirs() }
        fun save(name: String, json: JsonElement) { File(output, name).writeText(json.toString() + "\n") }
        save("registry.json", registry())
        save("probes.json", auditProbes(plan))
        val captures = System.getenv("UNITRADING_TA_TRADINGVIEW_LOG").orEmpty()
            .split(File.pathSeparator).map(String::trim).filter(String::isNotEmpty)
        val frame = Timeframe.ofMinutes(System.getenv("UNITRADING_TA_CHART_MINUTES")?.toInt() ?: 1_440)
        save("tradingview.json", buildJsonArray {
            for (path in captures) {
                val file = File(path)
                val capture = PineTaTradingViewAudit.compare(file, frame)
                val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
                add(buildJsonObject {
                    put("sha256", hash)
                    put("mode", capture.mode)
                    put("confirmed", capture.confirmed)
                    put("intrabar", capture.intrabar)
                    put("apis", buildJsonObject {
                        for (probe in pineTaProbes) {
                            val errors = capture.failures[probe.api]
                            put(probe.api, strings(errors.orEmpty()))
                        }
                    })
                })
            }
        })
    }
}
