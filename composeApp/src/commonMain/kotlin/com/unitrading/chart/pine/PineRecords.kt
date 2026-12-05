package com.unitrading.chart.pine

private const val MAX_PINE_RECORDS = 10_000

/** Immutable IDs refer to fields held by the execution snapshot. */
internal data class PineRecordRef(val typeName: String, val id: Int)

internal class PineRecords {
    private val records = mutableMapOf<PineRecordRef, MutableMap<String, Any?>>()
    private var nextId = 0

    fun create(typeName: String, fields: Map<String, Any?>, line: Int): PineRecordRef {
        if (records.size >= MAX_PINE_RECORDS) throw PineException("自定义对象数量超过限制", line)
        val ref = PineRecordRef(typeName, nextId++)
        records[ref] = fields.toMutableMap()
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
        fields[field] = value
    }

    fun copy(reference: Any?, line: Int): PineRecordRef {
        val ref = reference as? PineRecordRef ?: throw PineException("需要有效的自定义对象", line)
        return create(ref.typeName, records[ref] ?: throw PineException("自定义对象不存在", line), line)
    }

    fun checkpoint(arrays: Map<PineArray, PineArray>): PineRecords = PineRecords().also { copy ->
        copy.nextId = nextId
        records.forEach { (ref, fields) ->
            copy.records[ref] = fields.mapValuesTo(mutableMapOf()) { (_, value) -> if (value is PineArray) arrays[value] ?: value else value }
        }
    }
}
