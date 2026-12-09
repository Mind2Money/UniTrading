package com.unitrading.chart.pine

private const val MAX_SECURITY_SNAPSHOT_CELLS = 200_000L

/** Snapshots contain data only. References to drawings and to another runtime never cross contexts. */
internal sealed interface PineSecurityObject {
    val cost: Long
}

internal class PineSecurityArray(val kind: String, val values: List<Any?>) : PineSecurityObject {
    override val cost = minOf(MAX_SECURITY_SNAPSHOT_CELLS + 1, 1L + values.sumOf(::pineSecurityValueCost))
}

internal class PineSecurityMap(val keyType: String, val valueType: String, val entries: Map<Any, Any?>) : PineSecurityObject {
    override val cost = minOf(MAX_SECURITY_SNAPSHOT_CELLS + 1,
        1L + entries.entries.sumOf { (key, item) -> pineSecurityValueCost(key) + pineSecurityValueCost(item) })
}

internal class PineSecurityMatrix(val kind: String, val rows: Int, val columns: Int, val values: List<Any?>) : PineSecurityObject {
    override val cost = minOf(MAX_SECURITY_SNAPSHOT_CELLS + 1, 1L + values.sumOf(::pineSecurityValueCost))
}

internal class PineSecurityRecord(val kind: String, val fields: Map<String, Any?>) : PineSecurityObject {
    override val cost = minOf(MAX_SECURITY_SNAPSHOT_CELLS + 1, 1L + fields.values.sumOf(::pineSecurityValueCost))
}

internal fun pineSecurityValueCost(value: Any?): Long = when (value) {
    is PineSecurityObject -> value.cost
    is PineTuple -> minOf(MAX_SECURITY_SNAPSHOT_CELLS + 1, 1L + value.values.sumOf(::pineSecurityValueCost))
    is String -> 1L + value.length / 8
    else -> 1L
}

private fun pineSecurityScalar(value: Any?): Boolean =
    value == null || value is Double || value is Boolean || value is String || value is PineColor || value is PineEnumValue

internal class PineSecurityExporter(private val line: Int, retained: List<Any?> = emptyList()) {
    private var remaining = MAX_SECURITY_SNAPSHOT_CELLS - retained.sumOf { value ->
        if (value is PineSecurityObject || value is PineTuple) 2 * pineSecurityValueCost(value) else 0L
    }

    fun snapshot(runtime: PineRuntime, value: Any?, allowCollection: Boolean = true): Any? {
        if (pineSecurityScalar(value) || value is PineTuple && value.values.all(::pineSecurityScalar)) return value
        val copied = mutableMapOf<Any, PineSecurityObject>()
        val visiting = mutableSetOf<Any>()
        fun reference(id: Any, snapshot: () -> PineSecurityObject): PineSecurityObject = copied.getOrPut(id) {
            if (!visiting.add(id)) throw PineException("跨周期表达式返回的对象存在循环引用", line)
            snapshot().also { visiting.remove(id) }
        }
        fun copy(value: Any?, allowCollection: Boolean, depth: Int): Any? {
            if (--remaining < 0 || depth > 32) throw PineException("跨周期表达式返回的对象数据过大", line)
            return when {
                pineSecurityScalar(value) -> value
                value is PineTuple -> PineTuple(value.values.map { copy(it, allowCollection, depth + 1) })
                value is PineArray && allowCollection -> reference(value) {
                    PineSecurityArray(value.type, value.values.map { copy(it, false, depth + 1) })
                }
                value is PineMapRef && allowCollection -> reference(value) {
                    val entries = runtime.securityMapEntries(value, line).mapValues { (_, item) -> copy(item, false, depth + 1) }
                    PineSecurityMap(value.keyType, value.valueType, entries)
                }
                value is PineMatrixRef && allowCollection -> reference(value) {
                    val matrix = runtime.securityMatrixValues(value, line)
                    PineSecurityMatrix(value.elementType, matrix.rows, matrix.columns, matrix.values.map { copy(it, false, depth + 1) })
                }
                value is PineRecordRef -> reference(value) {
                    val fields = runtime.securityRecordFields(value, line).mapValues { (_, field) -> copy(field, true, depth + 1) }
                    PineSecurityRecord(value.typeName, fields)
                }
                else -> throw PineException("跨周期表达式包含当前无法传输的对象或集合", line)
            }
        }
        return copy(value, allowCollection, 0).also {
            // Bound the total result even for graphs that repeatedly reference the same object.
            remaining -= pineSecurityValueCost(it)
            if (remaining < 0) throw PineException("跨周期表达式返回的对象数据过大", line)
        }
    }
}
