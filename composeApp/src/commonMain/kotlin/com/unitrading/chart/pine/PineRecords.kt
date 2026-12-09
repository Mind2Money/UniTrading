package com.unitrading.chart.pine

private const val MAX_PINE_RECORDS = 10_000
private const val MAX_PINE_CHART_POINTS = 100_000

/** Immutable IDs refer to fields held by the execution snapshot. */
internal class PineRecordRef(val typeName: String, val id: Int)

internal val pineChartPointFields = listOf(
    PineTypeField("time", "int", null, 0), PineTypeField("index", "int", null, 0), PineTypeField("price", "float", null, 0),
)
internal val pineChartPointSignatures = mapOf(
    "chart.point.new" to pineSignature(3, "time", "index", "price"),
    "chart.point.now" to pineSignature(0, "price"),
    "chart.point.from_index" to pineSignature(2, "index", "price"),
    "chart.point.from_time" to pineSignature(2, "time", "price"),
    "chart.point.copy" to pineSignature(1, "id"),
)

internal class PineRecords {
    private class Fields(val values: MutableMap<String, Any?>) {
        var shared = false
        fun share() = apply { shared = true }
    }
    private data class Record(val reference: PineRecordRef, val fields: Fields, val intrabar: List<PineTypeField>,
        val initialFields: Fields)
    private data class Point(val time: Double, val index: Double, val price: Double)
    private data class PointSlot(val reference: PineRecordRef, val point: Point)
    private val records = mutableListOf<Record?>()
    private val points = mutableListOf<PointSlot?>()
    private val intrabarReferences = mutableListOf<PineRecordRef>()
    val size: Int get() = records.size

    fun checkpointBytes(): Long = points.size * 112L + records.sumOf { record ->
        if (record == null) 8L else 192L + (record.fields.values.size + record.initialFields.values.size) * 64L
    }

    fun create(type: PineStmt.TypeDef, fields: MutableMap<String, Any?>, line: Int): PineRecordRef =
        add(type.name, Fields(fields), type.intrabarFields, line)

    private fun add(type: String, fields: Fields, intrabar: List<PineTypeField>, line: Int): PineRecordRef {
        if (records.size >= MAX_PINE_RECORDS) throw PineException("自定义对象数量超过限制", line)
        val ref = PineRecordRef(type, records.size)
        // The initializer is also the rollback baseline for a varip reference
        // whose UDT was first constructed on an unconfirmed tick.
        records.add(Record(ref, fields.share(), intrabar, fields))
        if (intrabar.isNotEmpty()) intrabarReferences.add(ref)
        return ref
    }

    private fun record(ref: PineRecordRef, line: Int): Record =
        records.getOrNull(ref.id)?.takeIf { it.reference === ref } ?: throw PineException("自定义对象不存在", line)

    private fun point(ref: PineRecordRef, line: Int): Point =
        points.getOrNull(ref.id)?.takeIf { it.reference === ref }?.point
        ?: throw PineException("坐标对象不存在", line)

    private fun createPoint(point: Point, line: Int): PineRecordRef {
        if (points.size >= MAX_PINE_CHART_POINTS) throw PineException("坐标对象数量超过限制", line)
        val reference = PineRecordRef("chart.point", points.size)
        points.add(PointSlot(reference, point))
        return reference
    }

    fun hasReference(ref: PineRecordRef): Boolean = if (ref.typeName == "chart.point")
        points.getOrNull(ref.id)?.reference === ref else records.getOrNull(ref.id)?.reference === ref

    fun captureIntrabar(ref: PineRecordRef, line: Int): PineIntrabarValue {
        if (ref.typeName == "chart.point") {
            val coordinates = point(ref, line)
            return PineIntrabarValue.PointValue(ref, coordinates.time, coordinates.index, coordinates.price)
        }
        val data = record(ref, line)
        return PineIntrabarValue.RecordValue(ref, data.initialFields.values, data.intrabar)
    }

    fun restoreIntrabar(value: PineIntrabarValue.PointValue, line: Int) {
        val index = value.reference.id
        if (index !in 0 until MAX_PINE_CHART_POINTS) throw PineException("坐标对象数量超过限制", line)
        points.getOrNull(index)?.let {
            if (it.reference !== value.reference) throw PineException("无法恢复 varip 坐标对象的引用", line)
        }
        while (index >= points.size) points.add(null)
        points[index] = PointSlot(value.reference, Point(value.time, value.index, value.price))
    }

    fun restoreIntrabar(value: PineIntrabarValue.RecordValue, line: Int, remap: (Any?) -> Any?) {
        val ref = value.reference
        if (hasReference(ref)) return
        if (ref.id !in 0 until MAX_PINE_RECORDS || records.getOrNull(ref.id) != null)
            throw PineException("无法恢复 varip 对象的引用", line)
        while (ref.id >= records.size) records.add(null)
        val fields = Fields(value.initialFields.mapValuesTo(linkedMapOf()) { (_, item) -> remap(item) }).share()
        records[ref.id] = Record(ref, fields, value.intrabarFields, fields)
        if (value.intrabarFields.isNotEmpty()) intrabarReferences.add(ref)
    }

    fun fieldsForRequest(ref: PineRecordRef, line: Int): Map<String, Any?> {
        if (ref.typeName != "chart.point") return record(ref, line).fields.values
        val point = point(ref, line)
        return mapOf("time" to point.time, "index" to point.index, "price" to point.price)
    }

    fun receivePoint(fields: Map<String, Any?>, line: Int): PineRecordRef = createPoint(Point(
        pineNumber(fields["time"], line), pineNumber(fields["index"], line), pineNumber(fields["price"], line),
    ), line)

    fun get(reference: Any?, field: String, line: Int): Any? {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        if (ref.typeName == "chart.point") {
            val point = point(ref, line)
            return when (field) {
                "time" -> point.time
                "index" -> point.index
                "price" -> point.price
                else -> throw PineException("chart.point 没有字段 $field", line)
            }
        }
        val fields = record(ref, line).fields.values
        val value = fields[field]
        if (value == null && field !in fields) throw PineException("类型 ${ref.typeName} 没有字段 $field", line)
        return value
    }

    fun set(reference: Any?, field: String, value: Any?, line: Int) {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        if (ref.typeName == "chart.point") {
            val point = point(ref, line)
            val number = pineNumber(value, line)
            val updated = when (field) {
                "time" -> point.copy(time = number)
                "index" -> point.copy(index = number)
                "price" -> point.copy(price = number)
                else -> throw PineException("chart.point 没有字段 $field", line)
            }
            points[ref.id] = PointSlot(ref, updated)
            return
        }
        val record = record(ref, line)
        if (field !in record.fields.values) throw PineException("类型 ${ref.typeName} 没有字段 $field", line)
        val writable = if (record.fields.shared) {
            record.copy(fields = Fields(record.fields.values.toMutableMap())).also { records[ref.id] = it }
        } else record
        writable.fields.values[field] = value
    }

    fun copy(reference: Any?, line: Int): PineRecordRef {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        if (ref.typeName == "chart.point") return createPoint(point(ref, line), line)
        val record = record(ref, line)
        return add(ref.typeName, record.fields.share(), record.intrabar, line)
    }

    fun point(name: String, args: PineArgs, time: Double, index: Int, close: Double): PineRecordRef? {
        if (name == "chart.point.copy") return args["id"]?.takeUnless { pineNa(it) }?.let {
            if (it !is PineRecordRef || it.typeName != "chart.point") args.error("需要 chart.point 对象")
            copy(it, args.line)
        }
        val now = name == "chart.point.now"
        return createPoint(Point(
            if (now) time else args.number("time"),
            if (now) index.toDouble() else args.number("index"),
            args.number("price", if (now) close else Double.NaN),
        ), args.line)
    }

    fun pointCoordinates(value: Any?, byTime: Boolean, line: Int): PinePolylineVertex {
        if (pineNa(value)) return PinePolylineVertex(Double.NaN, Double.NaN)
        val ref = value as? PineRecordRef
        if (ref?.typeName != "chart.point") throw PineException("需要 chart.point 对象", line)
        val point = point(ref, line)
        return PinePolylineVertex(if (byTime) point.time else point.index, point.price)
    }

    fun checkpoint(arrays: Map<PineArray, PineArray>): PineRecords = PineRecords().also { copy ->
        copy.points.addAll(points)
        copy.intrabarReferences.addAll(intrabarReferences)
        for (record in records) {
            if (record == null) {
                copy.records.add(null)
                continue
            }
            val fields = record.fields.values
            // Preserve independent field writes in both snapshots while sharing their unchanged fields.
            val snapshot = if (arrays.isNotEmpty() && fields.values.any { it is PineArray }) {
                record.copy(fields = Fields(fields.mapValuesTo(linkedMapOf()) { (_, value) ->
                    if (value is PineArray) arrays[value] ?: value else value
                }))
            } else record.also { it.fields.share() }
            copy.records.add(snapshot)
        }
    }

    fun hasIntrabarFieldValue(predicate: (Any?) -> Boolean): Boolean = intrabarReferences.any { ref ->
        val data = record(ref, 1)
        data.intrabar.any { field -> predicate(data.fields.values[field.name]) }
    }

    fun intrabarValues(
        capture: (Any?, Int) -> PineIntrabarValue,
        before: Int,
    ): MutableMap<PineRecordRef, Map<String, PineIntrabarValue>> =
        mutableMapOf<PineRecordRef, Map<String, PineIntrabarValue>>().apply {
            for (ref in intrabarReferences) {
                if (ref.id < before) put(ref, recordIntrabarValues(ref, capture))
            }
        }

    fun recordIntrabarValues(ref: PineRecordRef, capture: (Any?, Int) -> PineIntrabarValue): Map<String, PineIntrabarValue> {
        val record = checkNotNull(records[ref.id])
        return record.intrabar.associate { field -> field.name to capture(record.fields.values[field.name], field.line) }
    }

    fun restoreIntrabar(values: Map<PineRecordRef, Map<String, PineIntrabarValue>>, restore: (PineIntrabarValue, Int) -> Any?) {
        for ((ref, fields) in values) {
            val record = records.getOrNull(ref.id) ?: continue
            // The previous unconfirmed execution may have allocated a different object in this slot.
            if (record.reference !== ref) continue
            for (field in record.intrabar) {
                val value = fields[field.name] ?: continue
                set(ref, field.name, restore(value, field.line), field.line)
            }
        }
    }
}
