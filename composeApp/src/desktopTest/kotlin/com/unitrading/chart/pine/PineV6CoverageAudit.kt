package com.unitrading.chart.pine

import com.unitrading.broker.Timeframe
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
import java.nio.charset.StandardCharsets.UTF_8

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
        "fill" to listOf(pineHlineFillSignature, pineGradientFillSignature),
        "input.int" to listOf(numericInputOptionsSignature),
        "input.float" to listOf(numericInputOptionsSignature),
        "time" to listOf(pineTimeOffsetSignature, pineTimeSessionOffsetSignature),
        "time_close" to listOf(pineTimeOffsetSignature, pineTimeSessionOffsetSignature),
        "timestamp" to pineTimestampSignatures.filter { it !== pineTimestampCalendar },
        "ticker.kagi" to pineKagiSignatures.drop(1),
        "array.get" to listOf(pineArrayGetMatrixSignature),
        "array.set" to listOf(pineArraySetMatrixSignature),
    ) + pinePointDrawingSignatures.mapValues { listOf(it.value) } + pineLogLevels.keys.associateWith { listOf(pineLogFormatSignature) }

    private fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))

    private fun signature(name: String, source: String, signature: PineSignature, method: Boolean = false) = buildJsonObject {
        put("name", name)
        put("source", source)
        put("required", (signature.required - if (method) 1 else 0).coerceAtLeast(0))
        val parameters = if (method) signature.fixedParameters.drop(1) else signature.fixedParameters
        put("parameters", strings(parameters))
        put("required_names", strings(signature.requiredNames.filter { it in parameters }))
        put("unsupported", strings(signature.unsupported))
        if (method) put("receiver", name.substringBeforeLast('.'))
        (signature.positionalVararg ?: signature.namedVararg)?.let { put("vararg", it) }
        if (signature.namedVararg != null) put("variadic_limit", signature.varargLimit)
    }

    private fun registry() = buildJsonObject {
        put("schema", 3)
        put("signature_contract", "Declared binding shapes. Type and qualifier evidence comes from compiler observations.")
        put("signatures", buildJsonArray {
            for ((source, table) in registrySources) for ((name, signature) in table) add(signature(name, source, signature))
            for ((name, variants) in alternates) for (variant in variants) add(signature(name, "overload", variant))
        })
        put("methods", buildJsonArray {
            for ((source, table) in registrySources) for ((name, signature) in table) {
                if (pineBuiltinMethodSignature(name.substringBeforeLast('.'), name) === signature)
                    add(signature(name, source, signature, method = true))
            }
        })
        put("variables", strings((pineMarketNames + pineDrawingEnumerations + "na").sorted()))
        put("constants", strings((pineConstants.keys + listOf("true", "false")).sorted()))
        put("types", strings((declarationTypes + listOf("array", "map", "matrix", "const", "simple", "series")).sorted()))
        put("fields", strings(pineChartPointFields.map { "chart.point.${it.name}" }))
        put("argumentAliases", buildJsonObject {
            for ((api, aliases) in pineArgumentAliases) put(api, buildJsonObject {
                for ((official, native) in aliases) put(official, native)
            })
        })
        put("taProbes", strings(pineTaProbes.map { it.api }))
        put("taReferenceProbes", pineTaReferenceManifest())
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "pineV6Coverage <probe plan JSON> <output directory>" }
        val planBytes = File(args[0]).readBytes()
        val plan = Json.parseToJsonElement(planBytes.toString(UTF_8)).jsonObject
        require(plan.getValue("schema").jsonPrimitive.content == "3")
        val output = File(args[1]).also { it.mkdirs() }
        fun save(name: String, json: JsonElement) { File(output, name).writeText(json.toString() + "\n") }
        val fixture = plan["external_fixture"]?.jsonPrimitive?.content
        require(fixture == null || fixture == "synthetic-v1") { "Unknown external data fixture: $fixture" }
        val runner = PineV6ProbeExecution(includeExternal = fixture != null)
        save("registry.json", registry())
        save("probes.json", buildJsonArray {
            for (probe in plan.getValue("probes").jsonArray) add(runner.execute(probe.jsonObject))
        })
        save("run.json", buildJsonObject {
            put("schema", 3)
            put("plan_sha256", pineAuditHash(planBytes))
            put("fixture_sha256", runner.fixtureHash)
            if (fixture != null) put("external_fixture", fixture)
            put("environment", buildJsonObject {
                for (property in listOf("os.name", "os.arch", "os.version", "java.version", "java.vendor"))
                    put(property, System.getProperty(property))
                put("kotlin.version", KotlinVersion.CURRENT.toString())
            })
        })
        val captures = System.getenv("UNITRADING_TA_TRADINGVIEW_LOG").orEmpty()
            .split(File.pathSeparator).map(String::trim).filter(String::isNotEmpty)
        val frame = Timeframe.ofMinutes(System.getenv("UNITRADING_TA_CHART_MINUTES")?.toInt() ?: 1_440)
        save("tradingview.json", buildJsonObject {
            val math = javaClass.getResourceAsStream(pineMathGoldenResource)?.use { it.readBytes() }
            put("math", buildJsonObject {
                put("reference", pineMathGoldenResource)
                put("availability", if (math == null) "no_reference" else "available")
                math?.let { put("sha256", pineAuditHash(it)) }
                put("expressions", strings(pineMathGoldenExpressions))
                put("test", "com.unitrading.chart.pine.PineMathConformanceTest#allMathBuiltinsMatchTradingViewPineLogs")
            })
            put("ta", buildJsonObject {
                put("availability", if (captures.isEmpty()) "no_reference" else "provided")
                put("captures", buildJsonArray {
                    for (path in captures) add(taEvidence(File(path), frame))
                })
            })
        })
    }

    private fun taEvidence(file: File, frame: Timeframe) = buildJsonObject {
        try {
            val hash = pineAuditHash(file.readBytes())
            put("sha256", hash)
            val capture = PineTaTradingViewAudit.compare(file, frame)
            check(hash == pineAuditHash(file.readBytes())) { "Reference changed during the comparison" }
            put("status", if (capture.failures.isEmpty()) "passed" else "failed")
            put("mode", capture.mode)
            put("confirmed", capture.confirmed)
            put("intrabar", capture.intrabar)
            put("apis", buildJsonObject {
                for (probe in pineTaProbes) put(probe.api, strings(capture.failures[probe.api].orEmpty()))
            })
        } catch (error: Exception) {
            put("status", "failed")
            put("diagnostic", error.message?.replace(file.path, file.name)?.take(280) ?: error.javaClass.simpleName)
        }
    }
}
