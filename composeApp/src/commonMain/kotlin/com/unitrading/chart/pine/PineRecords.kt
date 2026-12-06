package com.unitrading.chart.pine

private const val MAX_PINE_RECORDS = 10_000

/** Immutable IDs refer to fields held by the execution snapshot. */
internal data class PineRecordRef(val typeName: String, val id: Int)

internal val pineChartPointFields = listOf(
    PineTypeField("time", "int", null, 0), PineTypeField("index", "int", null, 0), PineTypeField("price", "float", null, 0),
)
internal val pineChartPointSignatures = mapOf(
    "chart.point.new" to pineSignature(3, "time", "index", "price"),
    "chart.point.now" to pineSignature(1, "price"),
    "chart.point.from_index" to pineSignature(2, "index", "price"),
    "chart.point.from_time" to pineSignature(2, "time", "price"),
    "chart.point.copy" to pineSignature(1, "id"),
)

internal class PineRecords {
    private val records = mutableMapOf<PineRecordRef, Map<String, Any?>>()
    private var nextId = 0

    fun create(typeName: String, fields: Map<String, Any?>, line: Int): PineRecordRef {
        if (records.size >= MAX_PINE_RECORDS) throw PineException("自定义对象数量超过限制", line)
        val ref = PineRecordRef(typeName, nextId++)
        records[ref] = fields
        return ref
    }

    fun get(reference: Any?, field: String, line: Int): Any? {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        val fields = records[ref] ?: throw PineException("自定义对象不存在", line)
        if (field !in fields) throw PineException("类型 ${ref.typeName} 没有字段 $field", line)
        return fields[field]
    }

    fun set(reference: Any?, field: String, value: Any?, line: Int) {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        val fields = records[ref] ?: throw PineException("自定义对象不存在", line)
        if (field !in fields) throw PineException("类型 ${ref.typeName} 没有字段 $field", line)
        records[ref] = fields + (field to value)
    }

    fun copy(reference: Any?, line: Int): PineRecordRef {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        return create(ref.typeName, records[ref] ?: throw PineException("自定义对象不存在", line), line)
    }

    fun point(name: String, args: PineArgs, time: Double, index: Int): PineRecordRef? {
        if (name == "chart.point.copy") return args["id"]?.takeUnless { pineNa(it) }?.let {
            if (it !is PineRecordRef || it.typeName != "chart.point") args.error("需要 chart.point 对象")
            copy(it, args.line)
        }
        val now = name == "chart.point.now"
        return create("chart.point", mapOf(
            "time" to if (now) time else args.number("time"),
            "index" to if (now) index.toDouble() else args.number("index"),
            "price" to args.number("price"),
        ), args.line)
    }

    fun pointCoordinates(value: Any?, byTime: Boolean, line: Int): PinePolylineVertex {
        if (pineNa(value)) return PinePolylineVertex(Double.NaN, Double.NaN)
        val ref = value as? PineRecordRef
        if (ref?.typeName != "chart.point") throw PineException("需要 chart.point 对象", line)
        val fields = records.getValue(ref)
        return PinePolylineVertex((fields[if (byTime) "time" else "index"] as? Double) ?: Double.NaN,
            (fields["price"] as? Double) ?: Double.NaN)
    }

    fun checkpoint(arrays: Map<PineArray, PineArray>): PineRecords = PineRecords().also { copy ->
        copy.nextId = nextId
        records.forEach { (ref, fields) ->
            copy.records[ref] = if (arrays.isEmpty() || fields.values.none { it is PineArray }) fields
                else fields.mapValues { (_, value) -> if (value is PineArray) arrays[value] ?: value else value }
        }
    }
}
