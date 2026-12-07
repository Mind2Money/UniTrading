package com.unitrading.chart.pine

private const val MAX_COLLECTION_SIZE = 5_000
// A rolling map can retain one sample per bar through the live history extension.
private const val MAX_MAP_SIZE = MAX_PINE_EXTENDED_BARS + LIVE_HISTORY_HEADROOM
private const val MAX_COLLECTION_ELEMENTS = 500_000
private const val MAX_MATRIX_ELEMENTS = 100_000
private const val MAX_COLLECTIONS = 10_000

internal data class PineMapRef(val keyType: String, val valueType: String, val id: Int) {
    val typeName get() = "map<$keyType,$valueType>"
}
internal data class PineMatrixRef(val elementType: String, val id: Int) {
    val typeName get() = "matrix<$elementType>"
}

internal val pineCollectionSignatures: Map<String, PineSignature> = mapOf(
    "map.put" to pineSignature(3, "id", "key", "value"),
    "map.get" to pineSignature(2, "id", "key"),
    "map.remove" to pineSignature(2, "id", "key"),
    "map.contains" to pineSignature(2, "id", "key"),
    "map.size" to pineSignature(1, "id"),
    "map.clear" to pineSignature(1, "id"),
    "map.copy" to pineSignature(1, "id"),
    "map.keys" to pineSignature(1, "id"),
    "map.values" to pineSignature(1, "id"),
    "matrix.get" to pineSignature(3, "id", "row", "column"),
    "matrix.set" to pineSignature(4, "id", "row", "column", "value"),
    "matrix.rows" to pineSignature(1, "id"),
    "matrix.columns" to pineSignature(1, "id"),
    "matrix.row" to pineSignature(2, "id", "row"),
    "matrix.add_row" to pineSignature(1, "id", "row", "array_id"),
    "matrix.remove_row" to pineSignature(1, "id", "row"),
    "matrix.copy" to pineSignature(1, "id"),
)

/** Mutable contents are cloned with each realtime snapshot; references retain their identity. */
internal class PineCollections(private val objects: PineObjects) {
    private data class Matrix(val rows: Int, val columns: Int, val values: MutableList<Any?>)
    private val maps = mutableMapOf<PineMapRef, LinkedHashMap<Any, Any?>>()
    private val matrices = mutableMapOf<PineMatrixRef, Matrix>()
    private var nextId = 0
    private var elements = 0

    fun checkpoint(newObjects: PineObjects, arrays: Map<PineArray, PineArray>): PineCollections = PineCollections(newObjects).also { copy ->
        copy.nextId = nextId; copy.elements = elements
        fun clone(value: Any?) = if (value is PineArray) arrays[value] ?: value else value
        maps.forEach { (ref, data) ->
            val result = linkedMapOf<Any, Any?>()
            data.forEach { (key, value) -> result[key] = clone(value) }
            copy.maps[ref] = result
        }
        matrices.forEach { (ref, data) -> copy.matrices[ref] = data.copy(values = data.values.mapTo(ArrayList(data.values.size), ::clone)) }
    }

    fun call(name: String, args: PineArgs, arrays: PineArrays, charge: (Int) -> Unit, temporary: Boolean = false): Any? {
        if (name.startsWith("map.new<")) {
            val types = name.substringAfter('<').substringBefore('>').split(',')
            if (types.size != 2) args.error("map 需要键和值类型")
            if (maps.size + matrices.size >= MAX_COLLECTIONS) args.error("集合数量超过限制")
            val ref = PineMapRef(types[0], types[1], nextId++)
            maps[ref] = linkedMapOf()
            return ref
        }
        if (name.startsWith("matrix.new<")) {
            val element = name.substringAfter('<').substringBefore('>')
            val rows = args.integer("rows", 0, 0, MAX_COLLECTION_SIZE)
            val columns = args.integer("columns", 0, 0, MAX_COLLECTION_SIZE)
            val count = rows.toLong() * columns
            if (count > MAX_MATRIX_ELEMENTS || count > MAX_COLLECTION_ELEMENTS - elements || maps.size + matrices.size >= MAX_COLLECTIONS)
                args.error("矩阵容量超过限制")
            val initial = if (args.has("initial_value")) args["initial_value"] else if (element == "bool") false else null
            validate(element, initial, args)
            val ref = PineMatrixRef(element, nextId++)
            matrices[ref] = Matrix(rows, columns, MutableList(count.toInt()) { initial })
            elements += count.toInt(); charge(1 + count.toInt() / 16)
            return ref
        }
        return when (val ref = args["id"]) {
            is PineMapRef -> {
                val data = maps[ref] ?: args.error("映射不存在")
                val action = name.substringAfter('.')
                val key = if (args.has("key")) args["key"] else args["index"]
                if (action in setOf("get", "put", "remove", "contains")) {
                    if (pineNa(key)) args.error("映射键不能为 na")
                    validate(ref.keyType, key, args)
                }
                when (action) {
                    "get" -> data[key] ?: if (ref.valueType == "bool") false else null
                    "contains" -> data.containsKey(key)
                    "put" -> {
                        validate(ref.valueType, args["value"], args)
                        if (key !in data) {
                            if (data.size >= MAX_MAP_SIZE || elements >= MAX_COLLECTION_ELEMENTS) args.error("映射容量超过限制")
                            elements++
                        }
                        val previous = data.put(key!!, args["value"])
                        previous ?: if (ref.valueType == "bool") false else null
                    }
                    "remove" -> {
                        val exists = data.containsKey(key); val previous = data.remove(key)
                        if (exists) elements--
                        previous ?: if (ref.valueType == "bool") false else null
                    }
                    "size" -> data.size.toDouble()
                    "clear" -> { elements -= data.size; charge(data.size); data.clear(); null }
                    "copy" -> {
                        if (maps.size + matrices.size >= MAX_COLLECTIONS || elements + data.size > MAX_COLLECTION_ELEMENTS) args.error("集合容量超过限制")
                        val result = PineMapRef(ref.keyType, ref.valueType, nextId++)
                        maps[result] = LinkedHashMap(data); elements += data.size; charge(data.size); result
                    }
                    "keys" -> arrays.create(ref.keyType, data.keys.toList(), args.line, charge, temporary = temporary)
                    "values" -> arrays.create(ref.valueType, data.values.toList(), args.line, charge, temporary = temporary)
                    else -> args.error("不支持映射方法 $action")
                }
            }
            is PineMatrixRef -> {
                val data = matrices[ref] ?: args.error("矩阵不存在")
                val action = name.substringAfter('.')
                fun offset(): Int {
                    val rowName = if (args.has("row")) "row" else "index"
                    val row = args.integer(rowName, 0, 0, data.rows - 1)
                    val column = args.integer("column", 0, 0, data.columns - 1)
                    return row * data.columns + column
                }
                when (action) {
                    "rows" -> data.rows.toDouble()
                    "columns" -> data.columns.toDouble()
                    "get" -> data.values[offset()]
                    "set" -> { validate(ref.elementType, args["value"], args); data.values[offset()] = args["value"]; null }
                    "row" -> {
                        val row = args.integer("row", 0, 0, data.rows - 1)
                        val start = row * data.columns
                        arrays.create(ref.elementType, List(data.columns) { column -> data.values[start + column] },
                            args.line, charge, temporary = temporary)
                    }
                    "add_row" -> {
                        val row = args.integer("row", data.rows, 0, data.rows)
                        val added = if (args.has("array_id")) {
                            val array = args["array_id"] as? PineArray ?: args.error("array_id 需要数组")
                            if (array.type != ref.elementType) args.error("数组元素类型与矩阵不匹配")
                            array.values
                        } else List(data.columns) { if (ref.elementType == "bool") false else null }
                        val columns = if (data.rows == 0 && data.columns == 0) added.size else data.columns
                        if (added.size != columns) args.error("新增行的长度须与矩阵列数一致")
                        if (data.rows >= MAX_COLLECTION_SIZE || data.values.size + columns > MAX_MATRIX_ELEMENTS ||
                            elements + columns > MAX_COLLECTION_ELEMENTS) args.error("矩阵容量超过限制")
                        val position = row * columns
                        charge(columns + (data.values.size - position) / 16)
                        data.values.addAll(position, added)
                        elements += columns
                        matrices[ref] = data.copy(rows = data.rows + 1, columns = columns)
                        null
                    }
                    "remove_row" -> {
                        val row = args.integer("row", data.rows - 1, 0, data.rows - 1)
                        val start = row * data.columns
                        val removed = data.values.subList(start, start + data.columns)
                        val result = arrays.create(ref.elementType, removed, args.line, charge, temporary = temporary)
                        charge((data.values.size - start) / 16)
                        removed.clear()
                        elements -= data.columns
                        matrices[ref] = data.copy(rows = data.rows - 1)
                        result
                    }
                    "copy" -> {
                        if (maps.size + matrices.size >= MAX_COLLECTIONS || elements + data.values.size > MAX_COLLECTION_ELEMENTS) args.error("集合容量超过限制")
                        val result = PineMatrixRef(ref.elementType, nextId++)
                        matrices[result] = data.copy(values = data.values.toMutableList())
                        elements += data.values.size; charge(1 + data.values.size / 16); result
                    }
                    else -> args.error("不支持矩阵方法 $action")
                }
            }
            else -> args.error("需要有效的映射或矩阵")
        }
    }

    private fun validate(type: String, value: Any?, args: PineArgs) {
        if (pineNa(value)) {
            if (type == "bool") args.error("Pine v6 的 bool 不能为 na")
            return
        }
        val valid = when (type) {
            "int" -> value is Double && value.isFinite() && value % 1 == 0.0
            "float" -> value is Double
            "bool" -> value is Boolean
            "string" -> value is String
            "color" -> value is PineColor
            "box", "line", "label", "polyline", "linefill" -> objects.isReference(type, value)
            "footprint" -> value is PineFootprint
            "volume_row" -> value is PineVolumeRow
            else -> value is PineEnumValue && value.typeName == type || value is PineRecordRef && value.typeName == type
        }
        if (!valid) args.error("集合需要 $type 类型")
    }
}
