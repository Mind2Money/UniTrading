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

internal val pineMatrixArithmetic = setOf("matrix.sum", "matrix.diff", "matrix.mult")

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
    "matrix.col" to pineSignature(2, "id", "column"),
    "matrix.add_col" to pineSignature(1, "id", "column", "array_id"),
    "matrix.remove_col" to pineSignature(1, "id", "column"),
    "matrix.fill" to pineSignature(2, "id", "value", "from_row", "to_row", "from_column", "to_column"),
    "matrix.elements_count" to pineSignature(1, "id"),
    "matrix.transpose" to pineSignature(1, "id"),
    "matrix.reshape" to pineSignature(3, "id", "rows", "columns"),
    "matrix.trace" to pineSignature(1, "id"),
    "matrix.sum" to pineSignature(2, "id", "id2"),
    "matrix.diff" to pineSignature(2, "id", "id2"),
    "matrix.mult" to pineSignature(2, "id", "id2"),
)

/** Reference IDs survive realtime forks. Matrix cells are copied on the first write. */
internal class PineCollections(private val objects: PineObjects) {
    private class Matrix(var rows: Int, var columns: Int, private var cells: MutableList<Any?>) {
        private var shared = false
        val values: List<Any?> get() = cells

        fun fork(): Matrix {
            shared = true
            return Matrix(rows, columns, cells).also { it.shared = true }
        }

        fun writable(): MutableList<Any?> {
            if (shared) {
                cells = cells.toMutableList()
                shared = false
            }
            return cells
        }

        fun replace(values: MutableList<Any?>) {
            cells = values
            shared = false
        }
    }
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
        matrices.forEach { (ref, data) -> copy.matrices[ref] = data.fork() }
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
            val initial = if (args.has("initial_value")) args["initial_value"] else if (element == "bool") false else null
            validate(element, initial, args)
            val count = matrixCapacity(rows, columns, args)
            charge(1 + count / 16)
            return storeMatrix(element, Matrix(rows, columns, MutableList(count) { initial }))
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
            is PineMatrixRef -> matrixCall(name.substringAfter('.'), ref, args, arrays, charge, temporary)
            else -> args.error("需要有效的映射或矩阵")
        }
    }

    private fun matrixCall(action: String, ref: PineMatrixRef, args: PineArgs, arrays: PineArrays,
        charge: (Int) -> Unit, temporary: Boolean): Any? {
        val data = matrices[ref] ?: args.error("矩阵不存在")
        val type = ref.elementType
        fun offset(): Int {
            val rowName = if (args.has("row")) "row" else "index"
            val row = args.integer(rowName, 0, 0, data.rows - 1)
            val column = args.integer("column", 0, 0, data.columns - 1)
            return row * data.columns + column
        }
        return when (action) {
            "rows" -> data.rows.toDouble()
            "columns" -> data.columns.toDouble()
            "elements_count" -> data.values.size.toDouble()
            "get" -> data.values[offset()]
            "set" -> {
                val value = args["value"]
                validate(type, value, args)
                val index = offset()
                data.writable()[index] = value
                null
            }
            "row", "col" -> {
                val row = action == "row"
                val index = if (row) args.integer("row", 0, 0, data.rows - 1)
                    else args.integer("column", 0, 0, data.columns - 1)
                val values = if (row) {
                    val from = index * data.columns
                    data.values.subList(from, from + data.columns)
                } else List(data.rows) { data.values[it * data.columns + index] }
                arrays.create(type, values, args.line, charge, temporary = temporary)
            }
            "add_row", "add_col" -> {
                insertMatrixSlice(data, type, action == "add_row", args, charge)
                null
            }
            "remove_row", "remove_col" -> removeMatrixSlice(data, type, action == "remove_row", args, arrays, charge, temporary)
            "copy" -> {
                val count = matrixCapacity(data.rows, data.columns, args)
                charge(1 + count / 16)
                storeMatrix(type, data.fork())
            }
            "fill" -> {
                val value = args["value"]
                validate(type, value, args)
                val firstRow = args.integer("from_row", 0, 0, data.rows)
                val lastRow = args.integer("to_row", data.rows, firstRow, data.rows)
                val firstColumn = args.integer("from_column", 0, 0, data.columns)
                val lastColumn = args.integer("to_column", data.columns, firstColumn, data.columns)
                val count = (lastRow - firstRow) * (lastColumn - firstColumn)
                charge(count)
                if (count > 0) {
                    val values = data.writable()
                    for (row in firstRow until lastRow) {
                        val start = row * data.columns
                        for (column in firstColumn until lastColumn) values[start + column] = value
                    }
                }
                null
            }
            "transpose" -> {
                val count = matrixCapacity(data.columns, data.rows, args)
                charge(count)
                storeMatrix(type, Matrix(data.columns, data.rows, MutableList(count) {
                    data.values[(it % data.rows) * data.columns + it / data.rows]
                }))
            }
            "reshape" -> {
                val rows = args.integer("rows", 0, 0, MAX_COLLECTION_SIZE)
                val columns = args.integer("columns", 0, 0, MAX_COLLECTION_SIZE)
                if (rows * columns != data.values.size) args.error("重塑矩阵必须保持元素总数")
                data.rows = rows
                data.columns = columns
                null
            }
            "trace" -> {
                requireNumericMatrix(type, args)
                val size = minOf(data.rows, data.columns)
                charge(size)
                var result = 0.0
                for (i in 0 until size) result += pineNumber(data.values[i * (data.columns + 1)], args.line)
                result
            }
            "sum", "diff", "mult" -> matrixArithmetic(action, data, type, args, arrays, charge, temporary)
            else -> args.error("不支持矩阵方法 $action")
        }
    }

    private fun matrixCapacity(rows: Int, columns: Int, args: PineArgs): Int {
        val count = rows * columns
        if (count > MAX_MATRIX_ELEMENTS || count > MAX_COLLECTION_ELEMENTS - elements || maps.size + matrices.size >= MAX_COLLECTIONS)
            args.error("矩阵容量超过限制")
        return count
    }

    private fun storeMatrix(type: String, matrix: Matrix): PineMatrixRef {
        val ref = PineMatrixRef(type, nextId++)
        matrices[ref] = matrix
        elements += matrix.values.size
        return ref
    }

    private fun insertMatrixSlice(data: Matrix, type: String, row: Boolean, args: PineArgs, charge: (Int) -> Unit) {
        val axis = if (row) data.rows else data.columns
        val other = if (row) data.columns else data.rows
        val index = args.integer(if (row) "row" else "column", axis, 0, axis)
        val added = if (args.has("array_id")) {
            val array = args["array_id"] as? PineArray ?: args.error("array_id 需要数组")
            if (array.type != type) args.error("数组元素类型与矩阵不匹配")
            array.values
        } else List(other) { if (type == "bool") false else null }
        val length = if (axis == 0 && other == 0) added.size else other
        if (added.size != length) args.error("新增行或列的长度与矩阵不匹配")
        if (axis >= MAX_COLLECTION_SIZE || data.values.size + length > MAX_MATRIX_ELEMENTS ||
            elements + length > MAX_COLLECTION_ELEMENTS) args.error("矩阵容量超过限制")
        if (row) {
            val position = index * length
            charge(length + (data.values.size - position) / 16)
            data.writable().addAll(position, added)
            data.rows++
            data.columns = length
        } else {
            val oldColumns = data.columns
            val columns = oldColumns + 1
            charge(length * columns)
            data.replace(MutableList(length * columns) {
                val r = it / columns
                val c = it % columns
                if (c == index) added[r] else data.values[r * oldColumns + if (c < index) c else c - 1]
            })
            data.rows = length
            data.columns = columns
        }
        elements += length
    }

    private fun removeMatrixSlice(data: Matrix, type: String, row: Boolean, args: PineArgs, arrays: PineArrays,
        charge: (Int) -> Unit, temporary: Boolean): PineArray {
        val axis = if (row) data.rows else data.columns
        val index = args.integer(if (row) "row" else "column", axis - 1, 0, axis - 1)
        val columns = data.columns
        if (row) {
            val start = index * columns
            val removed = arrays.create(type, data.values.subList(start, start + columns), args.line, charge, temporary = temporary)
            charge((data.values.size - start) / 16)
            data.writable().subList(start, start + columns).clear()
            data.rows--
            elements -= columns
            return removed
        }
        val rows = data.rows
        val removed = arrays.create(type, List(rows) { data.values[it * columns + index] }, args.line, charge, temporary = temporary)
        val nextColumns = columns - 1
        charge(rows * nextColumns)
        data.replace(MutableList(rows * nextColumns) {
            val c = it % nextColumns
            data.values[(it / nextColumns) * columns + if (c < index) c else c + 1]
        })
        data.columns = nextColumns
        elements -= rows
        return removed
    }

    private fun requireNumericMatrix(type: String, args: PineArgs) {
        if (type != "int" && type != "float") args.error("矩阵运算需要 int 或 float 类型")
    }

    private fun matrixArithmetic(action: String, data: Matrix, type: String, args: PineArgs, arrays: PineArrays,
        charge: (Int) -> Unit, temporary: Boolean): Any {
        requireNumericMatrix(type, args)
        val operand = args["id2"]
        val other = (operand as? PineMatrixRef)?.let {
            if (it.elementType != type) args.error("矩阵元素类型不匹配")
            matrices[it] ?: args.error("矩阵不存在")
        }
        if (action == "mult" && (other != null || operand is PineArray)) {
            if (operand is PineArray && operand.type != type) args.error("数组元素类型与矩阵不匹配")
            val columns = other?.columns ?: 1
            val right = other?.values ?: (operand as PineArray).values
            if (data.columns != (other?.rows ?: right.size)) args.error("矩阵乘法的内侧维度不匹配")
            val count = if (other == null) data.rows else matrixCapacity(data.rows, columns, args)
            val work = count.toLong() * maxOf(1, data.columns)
            charge(work.coerceAtMost(1_000_000).toInt())
            val values = MutableList<Any?>(count) { i ->
                var sum = 0.0
                val start = (i / columns) * data.columns
                val column = i % columns
                for (k in 0 until data.columns) {
                    sum += pineNumber(data.values[start + k], args.line) * pineNumber(right[k * columns + column], args.line)
                }
                sum
            }
            return if (other != null) storeMatrix(type, Matrix(data.rows, columns, values))
                else arrays.create(type, values, args.line, charge, temporary = temporary)
        }
        if (other != null && (other.rows != data.rows || other.columns != data.columns))
            args.error("矩阵加减法要求相同形状")
        if (other == null) validate(type, operand, args)
        val scalar = if (other == null) pineNumber(operand, args.line) else Double.NaN
        val count = matrixCapacity(data.rows, data.columns, args)
        charge(count)
        return storeMatrix(type, Matrix(data.rows, data.columns, MutableList(count) {
            val left = pineNumber(data.values[it], args.line)
            val right = if (other != null) pineNumber(other.values[it], args.line) else scalar
            when (action) {
                "sum" -> left + right
                "diff" -> left - right
                else -> left * right
            }
        }))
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
