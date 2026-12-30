package com.unitrading.chart.pine

import kotlin.math.abs

private const val MAX_COLLECTION_SIZE = 5_000
// A rolling map can retain one sample per bar through the live history extension.
private const val MAX_MAP_SIZE = MAX_PINE_EXTENDED_BARS + LIVE_HISTORY_HEADROOM
private const val MAX_COLLECTION_ELEMENTS = 500_000
private const val MAX_MATRIX_ELEMENTS = 100_000
private const val MAX_COLLECTIONS = 10_000

internal class PineMapRef(val keyType: String, val valueType: String, val id: Int) {
    val typeName get() = "map<$keyType,$valueType>"
}
internal class PineMatrixRef(val elementType: String, val id: Int) {
    val typeName get() = "matrix<$elementType>"
}

internal val pineMatrixArithmetic = setOf("matrix.sum", "matrix.diff", "matrix.mult")
internal val pineMatrixBinary = pineMatrixArithmetic + setOf("matrix.concat", "matrix.kron")
internal val pineMatrixStatistics = setOf("avg", "min", "max", "median", "mode")
internal val pineMatrixPredicates = setOf("is_square", "is_zero", "is_binary", "is_identity", "is_diagonal",
    "is_antidiagonal", "is_triangular", "is_symmetric", "is_antisymmetric", "is_stochastic")
internal val pineMatrixNumerical = setOf("det", "inv", "pinv", "pow", "rank", "eigenvalues", "eigenvectors")

internal val pineCollectionSignatures: Map<String, PineSignature> = mapOf(
    "map.put" to pineSignature(3, "id", "key", "value"),
    "map.put_all" to pineSignature(2, "id", "id2"),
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
    "matrix.concat" to pineSignature(2, "id", "id2"),
    "matrix.kron" to pineSignature(2, "id", "id2"),
    "matrix.submatrix" to pineSignature(1, "id", "from_row", "to_row", "from_column", "to_column"),
    "matrix.swap_rows" to pineSignature(3, "id", "row1", "row2"),
    "matrix.swap_columns" to pineSignature(3, "id", "column1", "column2"),
    "matrix.reverse" to pineSignature(1, "id"),
    "matrix.sort" to pineSignature(1, "id", "column", "order", "sort_field"),
    "matrix.pow" to pineSignature(2, "id", "power"),
) + (pineMatrixStatistics + pineMatrixPredicates + (pineMatrixNumerical - "pow")).associate { "matrix.$it" to pineSignature(1, "id") }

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
    private val sharedMaps = mutableSetOf<PineMapRef>()
    private val matrices = mutableMapOf<PineMatrixRef, Matrix>()
    private var nextId = 0
    private var elements = 0

    val count get() = maps.size + matrices.size
    val elementCount get() = elements
    val nearLimit get() = MAX_COLLECTIONS - count < HANDLE_BATCH || MAX_COLLECTION_ELEMENTS - elements < ELEMENT_BATCH
    fun checkpointBytes(): Long = count * 128L + elements * 96L

    fun references(ref: PineMapRef): Collection<Any?> = maps.getValue(ref).values
    fun references(ref: PineMatrixRef): List<Any?> = matrices.getValue(ref).values

    fun retain(live: Set<Any>) {
        maps.keys.retainAll(live)
        sharedMaps.retainAll(live)
        matrices.keys.retainAll(live)
        elements = maps.values.sumOf { it.size } + matrices.values.sumOf { it.values.size }
    }

    fun loopRows(ref: PineMatrixRef, line: Int): Int =
        matrices[ref]?.rows ?: throw PineException("矩阵不存在", line)

    // The loop rechecks the current row count before every iteration. The body
    // may retain or mutate the row array, so it must own an ordinary charged copy.
    fun loopRow(ref: PineMatrixRef, index: Int, line: Int, arrays: PineArrays, charge: (Int) -> Unit): PineArray {
        val data = matrices[ref] ?: throw PineException("矩阵不存在", line)
        return arrays.matrixSlice(ref.elementType, data.values, index * data.columns, 1, data.columns, line, charge, false)
    }

    fun loopKeys(ref: PineMapRef, line: Int, charge: (Int) -> Unit): List<Any> {
        val data = maps[ref] ?: throw PineException("映射不存在", line)
        charge(data.size)
        return data.keys.toList()
    }

    fun loopValue(ref: PineMapRef, key: Any, line: Int): Any? {
        val data = maps[ref] ?: throw PineException("映射不存在", line)
        return data[key] ?: if (ref.valueType == "bool") false else null
    }

    fun captureIntrabar(ref: PineMapRef, line: Int): PineIntrabarValue.MapValue {
        val data = maps[ref] ?: throw PineException("映射不存在", line)
        return PineIntrabarValue.MapValue(ref, LinkedHashMap(data))
    }

    fun captureIntrabar(ref: PineMatrixRef, line: Int): PineIntrabarValue.MatrixValue {
        val data = matrices[ref] ?: throw PineException("矩阵不存在", line)
        return PineIntrabarValue.MatrixValue(ref, data.rows, data.columns, data.values.toList())
    }

    fun mapEntries(ref: PineMapRef, line: Int): Map<Any, Any?> =
        maps[ref] ?: throw PineException("映射不存在", line)

    fun receiveMap(keyType: String, valueType: String, entries: Map<Any, Any?>, line: Int): PineMapRef {
        val ref = PineMapRef(keyType, valueType, nextId)
        restoreIntrabar(PineIntrabarValue.MapValue(ref, entries), line)
        return ref
    }

    fun receiveMatrix(kind: String, rows: Int, columns: Int, values: List<Any?>, line: Int): PineMatrixRef {
        val ref = PineMatrixRef(kind, nextId)
        restoreIntrabar(PineIntrabarValue.MatrixValue(ref, rows, columns, values), line)
        return ref
    }

    fun restoreIntrabar(value: PineIntrabarValue.MapValue, line: Int) {
        val prior = maps[value.reference]
        val next = elements - (prior?.size ?: 0) + value.values.size
        if (next > MAX_COLLECTION_ELEMENTS || prior == null && maps.size + matrices.size >= MAX_COLLECTIONS)
            throw PineException("映射容量超过限制", line)
        nextId = maxOf(nextId, value.reference.id + 1)
        sharedMaps.remove(value.reference)
        maps[value.reference] = LinkedHashMap(value.values)
        elements = next
    }

    fun restoreIntrabar(value: PineIntrabarValue.MatrixValue, line: Int) {
        val prior = matrices[value.reference]
        val next = elements - (prior?.values?.size ?: 0) + value.values.size
        if (next > MAX_COLLECTION_ELEMENTS || prior == null && maps.size + matrices.size >= MAX_COLLECTIONS)
            throw PineException("矩阵容量超过限制", line)
        nextId = maxOf(nextId, value.reference.id + 1)
        matrices[value.reference] = Matrix(value.rows, value.columns, value.values.toMutableList())
        elements = next
    }

    fun hasReference(value: Any?): Boolean = when (value) {
        is PineMapRef -> value in maps
        is PineMatrixRef -> value in matrices
        else -> false
    }

    fun text(ref: PineMatrixRef, args: PineArgs, charge: (Int) -> Unit): String {
        val matrix = matrices[ref] ?: args.error("矩阵不存在")
        return pineCollectionText(matrix.values, matrix.columns, args, charge)
    }

    fun checkpoint(newObjects: PineObjects, arrays: Map<PineArray, PineArray>): PineCollections = PineCollections(newObjects).also { copy ->
        copy.nextId = nextId; copy.elements = elements
        fun clone(value: Any?) = if (value is PineArray) arrays[value] ?: value else value
        maps.forEach { (ref, data) ->
            if (arrays.isNotEmpty() && data.values.any { it is PineArray }) {
                val result = linkedMapOf<Any, Any?>()
                data.forEach { (key, value) -> result[key] = clone(value) }
                copy.maps[ref] = result
            } else {
                sharedMaps.add(ref)
                copy.sharedMaps.add(ref)
                copy.maps[ref] = data
            }
        }
        matrices.forEach { (ref, data) -> copy.matrices[ref] = data.fork() }
    }

    fun create(name: String, args: PineArgs, charge: (Int) -> Unit): Any {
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
        args.error("不支持的集合构造函数 $name")
    }

    fun call(action: String, args: PineArgs, arrays: PineArrays, records: PineRecords, charge: (Int) -> Unit,
        temporary: Boolean = false): Any? {
        return when (val ref = args["id"]) {
            is PineMapRef -> {
                val current = maps[ref] ?: args.error("映射不存在")
                val data = when (action) {
                    "put", "remove", "clear", "put_all" -> if (sharedMaps.remove(ref))
                        LinkedHashMap(current).also { maps[ref] = it } else current
                    else -> current
                }
                val key = if (args.has("key")) args["key"] else args["index"]
                if (action == "get" || action == "put" || action == "remove" || action == "contains") {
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
                    "put_all" -> {
                        val sourceRef = args["id2"] as? PineMapRef ?: args.error("map.put_all 需要有效的源映射")
                        if (sourceRef.typeName != ref.typeName) args.error("map.put_all 的映射类型必须相同")
                        if (sourceRef == ref) return null
                        val source = maps[sourceRef] ?: args.error("源映射不存在")
                        charge(source.size * 2)
                        val added = source.keys.count { it !in data }
                        if (data.size + added > MAX_MAP_SIZE || elements + added > MAX_COLLECTION_ELEMENTS)
                            args.error("映射容量超过限制")
                        data.putAll(source)
                        elements += added
                        null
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
            is PineMatrixRef -> matrixCall(action, ref, args, arrays, records, charge, temporary)
            else -> args.error("需要有效的映射或矩阵")
        }
    }

    private fun matrixCall(action: String, ref: PineMatrixRef, args: PineArgs, arrays: PineArrays, records: PineRecords,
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
                if (row) arrays.matrixSlice(type, data.values, index * data.columns, 1, data.columns, args.line, charge, temporary)
                else arrays.matrixSlice(type, data.values, index, data.columns, data.rows, args.line, charge, temporary)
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
            "submatrix" -> {
                val firstRow = args.integer("from_row", 0, 0, data.rows)
                val rows = args.integer("to_row", data.rows, firstRow, data.rows) - firstRow
                val firstColumn = args.integer("from_column", 0, 0, data.columns)
                val columns = args.integer("to_column", data.columns, firstColumn, data.columns) - firstColumn
                val count = matrixCapacity(rows, columns, args)
                charge(count)
                storeMatrix(type, Matrix(rows, columns, MutableList(count) {
                    data.values[(firstRow + it / columns) * data.columns + firstColumn + it % columns]
                }))
            }
            "concat" -> {
                val other = matrixOperand(type, args)
                if (other.columns != data.columns) args.error("拼接矩阵需要相同的列数")
                if (data.rows + other.rows > MAX_COLLECTION_SIZE || data.values.size + other.values.size > MAX_MATRIX_ELEMENTS ||
                    elements + other.values.size > MAX_COLLECTION_ELEMENTS) args.error("矩阵容量超过限制")
                val additions = if (data === other) other.values.toList() else other.values
                charge(additions.size)
                data.writable().addAll(additions)
                data.rows += other.rows
                elements += additions.size
                ref
            }
            "reverse" -> {
                charge(data.values.size)
                data.writable().reverse()
                null
            }
            "swap_rows", "swap_columns" -> {
                swapMatrix(data, action == "swap_rows", args, charge)
                null
            }
            "sort" -> {
                val field = arrays.sortField(type, args)
                val column = args.integer("column", 0, 0, data.columns - 1)
                val descending = args.enum("order", PineOrder.ASCENDING) == PineOrder.DESCENDING
                charge(pineCollectionSortWork(data.rows) + data.values.size)
                val keys = List(data.rows) { sortValue(data.values[it * data.columns + column], field, records, args) }
                val ordered = (0 until data.rows).sortedWith { a, b ->
                    val comparison = pineCompareSortValues(keys[a], keys[b], args)
                    if (descending) -comparison else comparison
                }
                data.replace(MutableList(data.values.size) { data.values[ordered[it / data.columns] * data.columns + it % data.columns] })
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
            "kron" -> {
                requireNumericMatrix(type, args)
                val other = matrixOperand(type, args)
                val rows = data.rows * other.rows
                val columns = data.columns * other.columns
                val count = matrixCapacity(rows, columns, args)
                charge(count)
                storeMatrix(type, Matrix(rows, columns, MutableList(count) {
                    val row = it / columns
                    val column = it % columns
                    val left = data.values[(row / other.rows) * data.columns + column / other.columns]
                    val right = other.values[(row % other.rows) * other.columns + column % other.columns]
                    pineNumber(left, args.line) * pineNumber(right, args.line)
                }))
            }
            in pineMatrixStatistics -> matrixStatistic(action, data, type, args, charge)
            in pineMatrixPredicates -> matrixPredicate(action, data, type, args, charge)
            in pineMatrixNumerical -> matrixNumerical(action, data, type, args, arrays, charge, temporary)
            else -> args.error("不支持矩阵方法 $action")
        }
    }

    private fun matrixCapacity(rows: Int, columns: Int, args: PineArgs): Int {
        if (rows > MAX_COLLECTION_SIZE || columns > MAX_COLLECTION_SIZE) args.error("矩阵维度超过限制")
        val count = rows * columns
        if (count > MAX_MATRIX_ELEMENTS || count > MAX_COLLECTION_ELEMENTS - elements || maps.size + matrices.size >= MAX_COLLECTIONS)
            args.error("矩阵容量超过限制")
        return count
    }

    private fun matrixOperand(type: String, args: PineArgs): Matrix {
        val ref = args["id2"] as? PineMatrixRef ?: args.error("需要矩阵 id2")
        if (ref.elementType != type) args.error("矩阵元素类型不匹配")
        return matrices[ref] ?: args.error("矩阵不存在")
    }

    private fun swapMatrix(data: Matrix, rows: Boolean, args: PineArgs, charge: (Int) -> Unit) {
        val maximum = (if (rows) data.rows else data.columns) - 1
        val prefix = if (rows) "row" else "column"
        val first = args.integer("${prefix}1", 0, 0, maximum)
        val second = args.integer("${prefix}2", 0, 0, maximum)
        if (first == second) return
        val count = if (rows) data.columns else data.rows
        charge(count)
        val values = data.writable()
        for (i in 0 until count) {
            val a = if (rows) first * data.columns + i else i * data.columns + first
            val b = if (rows) second * data.columns + i else i * data.columns + second
            val cell = values[a]; values[a] = values[b]; values[b] = cell
        }
    }

    private fun matrixStatistic(action: String, data: Matrix, type: String, args: PineArgs, charge: (Int) -> Unit): Double {
        requireNumericMatrix(type, args)
        charge(data.values.size)
        val values = data.values.mapNotNull { (it as? Double)?.takeIf(Double::isFinite) }
        if (values.isEmpty()) return Double.NaN
        return when (action) {
            "avg" -> values.average()
            "min" -> values.minOrNull()!!
            "max" -> values.maxOrNull()!!
            "mode" -> pineCollectionMode(values)
            else -> {
                charge(pineCollectionSortWork(values.size))
                pineCollectionMedian(values.sorted())
            }
        }
    }

    private fun matrixPredicate(action: String, data: Matrix, type: String, args: PineArgs, charge: (Int) -> Unit): Boolean {
        val square = data.rows == data.columns
        if (action == "is_square") return square
        requireNumericMatrix(type, args)
        if (!square && action !in setOf("is_binary", "is_zero", "is_stochastic")) return false
        charge(data.values.size)
        var upper = true
        var lower = true
        for (row in 0 until data.rows) {
            var rowSum = 0.0
            for (column in 0 until data.columns) {
                val value = pineNumber(data.values[row * data.columns + column], args.line)
                if (!value.isFinite()) return false
                val valid = when (action) {
                    "is_zero" -> value == 0.0
                    "is_binary" -> value == 0.0 || value == 1.0
                    "is_identity" -> value == if (row == column) 1.0 else 0.0
                    "is_diagonal" -> value == 0.0 || row == column
                    "is_antidiagonal" -> value == 0.0 || row + column == data.columns - 1
                    "is_symmetric" -> value == pineNumber(data.values[column * data.columns + row], args.line)
                    "is_antisymmetric" -> value == -pineNumber(data.values[column * data.columns + row], args.line)
                    "is_stochastic" -> {
                        rowSum += value
                        value >= 0.0
                    }
                    else -> {
                        if (value != 0.0 && row > column) upper = false
                        if (value != 0.0 && row < column) lower = false
                        upper || lower
                    }
                }
                if (!valid) return false
            }
            if (action == "is_stochastic" && abs(rowSum - 1) > 1e-9) return false
        }
        return true
    }

    private fun matrixNumerical(action: String, data: Matrix, type: String, args: PineArgs, arrays: PineArrays,
        charge: (Int) -> Unit, temporary: Boolean): Any {
        requireNumericMatrix(type, args)
        if (action != "pinv" && action != "rank" && data.rows != data.columns) args.error("矩阵运算需要方阵")
        charge(data.values.size)
        val values = DoubleArray(data.values.size) { pineNumber(data.values[it], args.line) }
        val size = data.rows
        fun result(rows: Int, columns: Int, calculate: () -> DoubleArray): PineMatrixRef {
            matrixCapacity(rows, columns, args)
            val numbers = calculate()
            return storeMatrix(type, Matrix(rows, columns, MutableList(numbers.size) { numbers[it] }))
        }
        return when (action) {
            "det" -> PineMatrixFactor(size, values, charge).determinant()
            "inv" -> result(size, size) { PineMatrixFactor(size, values, charge).inverse(args, charge) }
            "pow" -> result(size, size) {
                pineMatrixPower(values, size, args.integer("power", 0, 0, Int.MAX_VALUE), charge)
            }
            "rank" -> PineMatrixSvd(values, data.rows, data.columns, false, args, charge).rank()
            "pinv" -> result(data.columns, data.rows) {
                PineMatrixSvd(values, data.rows, data.columns, true, args, charge).pseudoinverse(charge)
            }
            "eigenvalues" -> arrays.collectionResult(type, PineMatrixEigen(values, size, args, charge, false).eigenvalues(),
                args, charge, temporary)
            else -> result(size, size) { PineMatrixEigen(values, size, args, charge, true).eigenvectors() }
        }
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
            val removed = arrays.matrixSlice(type, data.values, start, 1, columns, args.line, charge, temporary)
            charge((data.values.size - start) / 16)
            data.writable().subList(start, start + columns).clear()
            data.rows--
            elements -= columns
            return removed
        }
        val rows = data.rows
        val removed = arrays.matrixSlice(type, data.values, index, columns, rows, args.line, charge, temporary)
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
                else arrays.collectionResult(type, values, args, charge, temporary)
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
            "table" -> value is PineTableRef
            "footprint" -> value is PineFootprint
            "volume_row" -> value is PineVolumeRow
            else -> value is PineEnumValue && value.typeName == type || value is PineRecordRef && value.typeName == type
        }
        if (!valid) args.error("集合需要 $type 类型")
    }
}
