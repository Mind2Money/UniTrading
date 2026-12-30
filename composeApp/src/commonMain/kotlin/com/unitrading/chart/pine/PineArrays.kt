package com.unitrading.chart.pine

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

// An explicitly extended chart may keep one entry for every bar, including
// the short live extension. All arrays still share the same element budget.
private const val MAX_ARRAY_SIZE = MAX_PINE_EXTENDED_BARS + LIVE_HISTORY_HEADROOM
private const val MAX_ARRAY_ELEMENTS = 100_000
private const val MAX_ARRAY_ALLOCATIONS = 10_000
private const val MAX_CACHED_LOCAL_SPLITS = 32
private const val MAX_CACHED_SPLIT_LENGTH = 256
private val arrayTypes = listOf("int", "float", "bool", "string", "color", "line", "label", "box", "footprint", "volume_row",
    "chart.point", "polyline", "linefill", "table")
internal val pineIntrabarScalarTypes = setOf("int", "float", "bool", "string", "color")
internal val pineArraySearches = setOf("array.binary_search", "array.binary_search_leftmost", "array.binary_search_rightmost")
internal val pineArrayStatistics = setOf("array.abs", "array.avg", "array.sum", "array.min", "array.max", "array.median",
    "array.mode", "array.range", "array.percentrank", "array.percentile_nearest_rank", "array.percentile_linear_interpolation",
    "array.standardize", "array.stdev", "array.variance")

internal val pineArraySignatures: Map<String, PineSignature> = buildMap {
    for (type in arrayTypes) put("array.new<$type>", pineSignature(0, "size", "initial_value"))
    put("array.size", pineSignature(1, "id"))
    put("array.push", pineSignature(2, "id", "value"))
    put("array.indexof", pineSignature(2, "id", "value"))
    for (name in pineArraySearches) put(name, pineSignature(2, "id", "val", "sort_field"))
    put("array.remove", pineSignature(2, "id", "index"))
    put("array.get", pineSignature(2, "id", "index"))
    put("array.set", pineSignature(3, "id", "index", "value"))
    put("array.shift", pineSignature(1, "id"))
    put("array.pop", pineSignature(1, "id"))
    put("array.clear", pineSignature(1, "id"))
    for (name in listOf("copy", "first", "last", "reverse", "sum", "avg", "abs", "mode", "standardize", "every", "some"))
        put("array.$name", pineSignature(1, "id"))
    for (name in listOf("min", "max")) put("array.$name", pineSignature(1, "id", "nth"))
    for (name in listOf("unshift", "includes", "lastindexof")) put("array.$name", pineSignature(2, "id", "value"))
    put("array.insert", PineSignature(2, listOf("id", "index", "value"), requiredNames = listOf("id", "value")))
    put("array.slice", pineSignature(1, "id", "index_from", "index_to"))
    put("array.concat", pineSignature(2, "id", "array_id"))
    put("array.from", PineSignature(1, emptyList(), positionalVararg = "arg"))
    put("array.sort", pineSignature(1, "id", "order", "sort_field"))
    put("array.sort_indices", pineSignature(1, "id", "order", "sort_field"))
    put("array.fill", pineSignature(2, "id", "value", "index_from", "index_to"))
    put("array.join", pineSignature(1, "id", "separator"))
    for (name in listOf("variance", "stdev")) put("array.$name", pineSignature(1, "id", "biased"))
    for (name in listOf("median", "range")) put("array.$name", pineSignature(1, "id"))
    for (name in listOf("percentile_nearest_rank", "percentile_linear_interpolation"))
        put("array.$name", pineSignature(2, "id", "percentage"))
    put("array.percentrank", pineSignature(2, "id", "index"))
    put("array.covariance", pineSignature(2, "id", "id2", "biased"))
    put("str.split", pineSignature(2, "string", "separator"))
}

internal val pineArrayReaders = setOf(
    "array.size", "array.get", "array.first", "array.last", "array.indexof", "array.lastindexof", "array.includes",
    "array.join", "array.copy", "array.sort_indices", "array.every", "array.some", "array.covariance",
) + pineArrayStatistics + pineArraySearches

internal data class PineArraySlice(val parent: PineArray, val start: Int, val length: Int, val line: Int)

/** The view held by each fork is stable, including when accessed through a slice. */
private class PineArrayStorage(private var data: MutableList<Any?>) : AbstractMutableList<Any?>(), RandomAccess {
    private var shared = false
    fun fork(): PineArrayStorage {
        shared = true
        return PineArrayStorage(data).also { it.shared = true }
    }
    private fun writable(): MutableList<Any?> {
        if (shared) {
            data = ArrayDeque(data)
            shared = false
        }
        return data
    }
    override val size get() = data.size
    override fun get(index: Int) = data[index]
    override fun set(index: Int, element: Any?) = writable().set(index, element)
    override fun add(index: Int, element: Any?) = writable().add(index, element)
    override fun removeAt(index: Int) = writable().removeAt(index)
    override fun clear() {
        if (shared) data = ArrayDeque() else data.clear()
        shared = false
    }
}

internal class PineArray(val type: String, values: MutableList<Any?>, val readOnly: Boolean = false,
    val identity: Any = Any(), val requested: Boolean = false) {
    private class Window(val parent: PineArray, val start: Int, var length: Int, val line: Int) : AbstractMutableList<Any?>() {
        override val size: Int get() = (parent.values.size - start).coerceIn(0, length)
        override fun get(index: Int): Any? = parent.values[start + checkedIndex(index)]
        override fun set(index: Int, element: Any?): Any? = parent.values.set(start + checkedIndex(index), element)
        override fun add(index: Int, element: Any?) {
            if (index !in 0..size || start > parent.values.size)
                throw PineException("数组切片超出可插入范围", line)
            parent.values.add(start + index, element)
            length++
        }
        override fun removeAt(index: Int): Any? {
            val removed = parent.values.removeAt(start + checkedIndex(index))
            length--
            return removed
        }
        private fun checkedIndex(index: Int): Int {
            if (index !in indices) throw PineException("数组切片索引超出范围", line)
            return index
        }
    }

    // Copy very small buffers eagerly. Growing arrays switch to shared storage
    // on their first large checkpoint. Slices always resolve their current parent.
    internal var values: MutableList<Any?> = values
        private set
    private val window get() = values as? Window
    private val depth: Int = (window?.parent?.depth ?: -1) + 1
    val sourceSize: Int get() = window?.parent?.sourceSize ?: values.size
    val backingIdentity: Any get() = window?.parent?.backingIdentity ?: identity
    val sliceState: PineArraySlice? get() = window?.let { PineArraySlice(it.parent, it.start, it.length, it.line) }

    fun slice(from: Int, to: Int, line: Int, identity: Any = Any()): PineArray {
        if (depth >= 64) throw PineException("数组切片嵌套超过限制", line)
        return PineArray(type, Window(this, from, to - from, line), readOnly, identity)
    }

    fun restoreSliceLength(length: Int) { window?.length = length }

    fun checkpoint(references: Map<PineArray, PineArray>): PineArray {
        val slice = window
        if (slice == null) {
            val storage = if (values.size < 32) ArrayDeque(values) else {
                val current = values as? PineArrayStorage ?: PineArrayStorage(values).also { values = it }
                current.fork()
            }
            return PineArray(type, storage, readOnly, identity, requested)
        }
        val parent = references[slice.parent] ?: slice.parent
        return PineArray(type, Window(parent, slice.start, slice.length, slice.line), readOnly, identity)
    }
}

/** Array references and their contents are isolated to one indicator replay. */
internal class PineArrays(private val objects: PineObjects, private val program: PineProgram,
    private val types: Map<String, PineStmt.TypeDef>) {
    private var allocations = 0
    private var elements = 0
    private var requestedAllocations = 0
    private val allocated = mutableListOf<PineArray>()
    private val localSplits = mutableMapOf<Pair<String, String>, PineArray>()

    val count get() = allocated.size
    val elementCount get() = elements
    val nearLimit get() = MAX_ARRAY_ALLOCATIONS - allocations < HANDLE_BATCH ||
        8 * MAX_PINE_BARS - requestedAllocations < HANDLE_BATCH || MAX_ARRAY_ELEMENTS - elements < ELEMENT_BATCH
    fun checkpointBytes(): Long = count * 128L + elements * 32L + localSplits.values.sumOf { it.values.size * 32L }

    fun retain(live: Set<Any>) {
        // Keep creation order so that a checkpoint always copies a parent before its slices.
        allocated.removeAll { array ->
            if (array in live) false else {
                if (array.requested) requestedAllocations-- else allocations--
                if (array.sliceState == null) elements -= array.values.size
                true
            }
        }
    }

    /** Preserve aliases while separating mutable array contents across realtime forks. */
    fun checkpoint(newObjects: PineObjects, metrics: PineExecutionMetrics? = null): Pair<PineArrays, Map<PineArray, PineArray>> {
        val copy = PineArrays(newObjects, program, types)
        copy.allocations = allocations
        copy.elements = elements
        copy.requestedAllocations = requestedAllocations
        copy.localSplits.putAll(localSplits)
        val references = mutableMapOf<PineArray, PineArray>()
        allocated.forEach { original ->
            val cloned = original.checkpoint(references)
            if (metrics != null && original.sliceState == null) {
                if (cloned.values is PineArrayStorage) metrics.sharedArrayElements += original.values.size
                else metrics.copiedArrayElements += original.values.size
            }
            copy.allocated.add(cloned)
            references[original] = cloned
        }
        return copy to references
    }

    fun restoreIntrabar(snapshot: PineIntrabarValue.ArrayValue, parent: PineArray?, initialLength: Int?,
        restoreValues: Boolean, line: Int): PineArray {
        val existing = findByIdentity(snapshot.identity)
        val slice = snapshot.slice
        val target = existing ?: run {
            if (++allocations > MAX_ARRAY_ALLOCATIONS) throw PineException("数组总量超过限制", line)
            if (slice == null) PineArray(snapshot.type, ArrayDeque(), snapshot.readOnly, snapshot.identity).also(allocated::add)
            else checkNotNull(parent).slice(slice.start, slice.start + (initialLength ?: slice.length),
                slice.line, snapshot.identity).also(allocated::add)
        }
        if (restoreValues || existing == null && slice == null) {
            val count = snapshot.values.size
            val nextCount = elements - target.values.size + count
            if (target.sourceSize - target.values.size + count > MAX_ARRAY_SIZE || nextCount > MAX_ARRAY_ELEMENTS)
                throw PineException("数组容量超过限制", line)
            elements = nextCount
            target.values.clear()
            target.values.addAll(snapshot.values)
        }
        return target
    }

    fun findByIdentity(identity: Any): PineArray? = allocated.firstOrNull { it.identity === identity }

    fun requireArray(value: Any?, line: Int): PineArray = value as? PineArray
        ?: throw PineException("需要有效的数组对象", line)

    fun readOnly(type: String, data: List<Any?>, charge: (Int) -> Unit): PineArray {
        charge(data.size)
        return PineArray(type, ArrayDeque(data), readOnly = true)
    }

    fun create(type: String, data: List<Any?>, line: Int, charge: (Int) -> Unit, requested: Boolean = false,
        temporary: Boolean = false): PineArray {
        val args = PineArgs(line, emptyMap())
        if (data.size > MAX_ARRAY_SIZE) args.error("数组容量超过限制")
        data.forEach { validate(type, it, args) }
        return allocate(type, data.size, line, charge, requested, temporary) { ArrayDeque(data) }
    }

    // Write each requested column directly into its own mutable storage. Scripts may
    // change the result, so neither the source nor another request may share it.
    fun intrabarColumn(type: String, size: Int, line: Int, charge: (Int) -> Unit, valueAt: (Int) -> Any?): PineArray {
        val args = PineArgs(line, emptyMap())
        return allocate(type, size, line, charge, requested = true, temporary = false) {
            val data = ArrayDeque<Any?>(size)
            repeat(size) { index ->
                val value = valueAt(index)
                validate(type, value, args)
                data.addLast(value)
            }
            data
        }
    }

    fun collectionResult(type: String, data: List<Any?>, args: PineArgs, charge: (Int) -> Unit, temporary: Boolean): PineArray =
        allocate(type, data.size, args.line, charge, requested = false, temporary) { ArrayDeque(data) }

    // Return an independent array in a single pass, also for strided matrix columns.
    fun matrixSlice(type: String, cells: List<Any?>, start: Int, stride: Int, size: Int, line: Int,
        charge: (Int) -> Unit, temporary: Boolean): PineArray =
        allocate(type, size, line, charge, requested = false, temporary) {
            val values = ArrayDeque<Any?>(size)
            var offset = start
            repeat(size) {
                values.addLast(cells[offset])
                offset += stride
            }
            values
        }

    private inline fun allocate(type: String, size: Int, line: Int, charge: (Int) -> Unit, requested: Boolean,
        temporary: Boolean, contents: () -> ArrayDeque<Any?>): PineArray {
        if (size > MAX_ARRAY_SIZE) throw PineException("数组容量超过限制", line)
        if (temporary) {
            charge(size)
            return PineArray(type, contents())
        }
        val overLimit = if (requested) ++requestedAllocations > 8 * MAX_PINE_BARS else ++allocations > MAX_ARRAY_ALLOCATIONS
        if (overLimit || elements + size > MAX_ARRAY_ELEMENTS)
            throw PineException("数组容量超过限制", line)
        elements += size
        charge(size)
        return PineArray(type, contents(), requested = requested).also(allocated::add)
    }

    private fun checkedIndex(values: List<Any?>, args: PineArgs, allowEnd: Boolean): Int {
        val requested = args.integer("index", 0, -MAX_ARRAY_SIZE, MAX_ARRAY_SIZE)
        if (requested < 0 && program.legacyAt(args.line)) args.error("Pine v5 数组索引不能为负数")
        val actual = if (requested < 0) values.size + requested else requested
        if (actual < 0 || actual > values.size || (!allowEnd && actual == values.size)) args.error("数组索引 $requested 超出范围（数量 ${values.size}）")
        return actual
    }

    fun get(array: PineArray, args: PineArgs): Any? = array.values[checkedIndex(array.values, args, false)]

    fun call(name: String, args: PineArgs, charge: (Int) -> Unit, records: PineRecords, elementType: String? = null,
        temporary: Boolean = false): Any? {
        if (name == "str.split") {
            val source = args.text("string")
            val separator = args.text("separator")
            charge(source.length)
            val key = if (temporary && source.length + separator.length <= MAX_CACHED_SPLIT_LENGTH) source to separator else null
            if (key != null) localSplits[key]?.let { cached ->
                charge(cached.values.size)
                return cached
            }
            val parts = if (separator.isEmpty()) source.map(Char::toString) else source.split(separator)
            if (key != null && localSplits.size < MAX_CACHED_LOCAL_SPLITS) {
                return readOnly("string", parts, charge).also { localSplits[key] = it }
            }
            return create("string", parts, args.line, charge, temporary = temporary)
        }
        if (name == "array.from") {
            if (args.size > MAX_ARRAY_SIZE) args.error("数组容量超过限制")
            val data = List(args.size, args::valueAt)
            return collectionResult(elementType ?: args.error("无法推断 array.from 的元素类型"), data, args, charge, temporary)
        }
        if (name.startsWith("array.new<")) {
            val type = name.substringAfter('<').substringBefore('>')
            val size = args.integer("size", 0, 0, MAX_ARRAY_SIZE)
            val initial = if (!args.has("initial_value") && type == "bool" && !program.legacyAt(args.line)) false else args["initial_value"]
            validate(type, initial, args)
            if (++allocations > MAX_ARRAY_ALLOCATIONS || elements + size > MAX_ARRAY_ELEMENTS) args.error("数组总量超过限制")
            elements += size
            charge(size)
            return PineArray(type, ArrayDeque(List(size) { initial })).also(allocated::add)
        }
        val array = requireArray(args["id"], args.line)
        val values = array.values
        if (name == "array.slice") {
            if (values.isEmpty()) args.error("不能切片空数组")
            val start = args.integer("index_from", 0, 0, values.lastIndex)
            val end = args.integer("index_to", values.size, start + 1, values.size)
            val slice = array.slice(start, end, args.line)
            if (!temporary && !slice.readOnly) {
                if (++allocations > MAX_ARRAY_ALLOCATIONS) args.error("数组总量超过限制")
                allocated.add(slice)
            }
            return slice
        }
        if (array.readOnly && name !in pineArrayReaders) args.error("绘图对象列表为只读数组")
        fun index(allowEnd: Boolean = false) = checkedIndex(values, args, allowEnd)
        fun reserve(count: Int) {
            if (count > MAX_ARRAY_SIZE - array.sourceSize || count > MAX_ARRAY_ELEMENTS - elements) args.error("数组容量超过限制")
            elements += count
        }
        fun matches(value: Any?, target: Any?) = value == target || pineNa(value) && pineNa(target)
        return when (name) {
            "array.get" -> values[index()]
            "array.size" -> values.size.toDouble()
            "array.indexof", "array.lastindexof", "array.includes" -> {
                charge(values.size)
                val target = args["value"]
                val found = if (name == "array.lastindexof") values.indexOfLast { matches(it, target) }
                    else values.indexOfFirst { matches(it, target) }
                if (name == "array.includes") found >= 0 else found.toDouble()
            }
            in pineArraySearches -> {
                val key = args.number("val")
                val field = sortField(array.type, args, numeric = true)
                fun value(index: Int): Double = pineNumber(sortValue(values[index], field, records, args), args.line)
                if (values.isEmpty()) return if (name == "array.binary_search") -1.0 else 0.0
                if (!key.isFinite()) -1.0 else {
                    val rightmost = name == "array.binary_search_rightmost"
                    var low = 0
                    var high = values.size
                    while (low < high) {
                        charge(1)
                        val middle = (low + high) ushr 1
                        val found = value(middle)
                        if (found == key && name == "array.binary_search") return middle.toDouble()
                        if (found < key || rightmost && found == key) low = middle + 1 else high = middle
                    }
                    when {
                        rightmost -> if (low > 0 && value(low - 1) == key) (low - 1).toDouble() else low.toDouble()
                        name == "array.binary_search_leftmost" ->
                            if (low < values.size && value(low) == key) low.toDouble() else (low - 1).coerceAtLeast(0).toDouble()
                        else -> -1.0
                    }
                }
            }
            "array.every", "array.some" -> {
                if (array.type != "bool") args.error("数组需要布尔元素")
                charge(values.size)
                if (name == "array.every") values.isNotEmpty() && values.all { it == true } else values.any { it == true }
            }
            "array.push" -> {
                validate(array.type, args["value"], args)
                reserve(1)
                values.add(args["value"]); null
            }
            "array.set" -> { validate(array.type, args["value"], args); values[index()] = args["value"]; null }
            "array.remove" -> { val i = index(); charge(1 + minOf(i, values.lastIndex - i)); elements--; values.removeAt(i) }
            "array.shift" -> {
                if (values.isEmpty()) args.error("不能从空数组取出元素")
                elements--; values.removeAt(0)
            }
            "array.pop" -> {
                if (values.isEmpty()) args.error("不能从空数组取出元素")
                elements--; values.removeAt(values.lastIndex)
            }
            "array.clear" -> { charge(values.size); elements -= values.size; values.clear(); null }
            "array.unshift", "array.insert" -> {
                validate(array.type, args["value"], args)
                val position = if (name == "array.unshift") 0 else index(allowEnd = true)
                reserve(1); charge(1 + minOf(position, values.size - position)); values.add(position, args["value"]); null
            }
            "array.copy" -> {
                if (++allocations > MAX_ARRAY_ALLOCATIONS || elements + values.size > MAX_ARRAY_ELEMENTS) args.error("数组总量超过限制")
                elements += values.size; charge(values.size)
                PineArray(array.type, ArrayDeque(values)).also(allocated::add)
            }
            "array.concat" -> {
                val other = requireArray(args["array_id"], args.line)
                if (other.type != array.type) args.error("拼接数组类型必须相同")
                val additions = other.values.toList()
                reserve(additions.size); charge(additions.size); values.addAll(additions); array
            }
            "array.first", "array.last" -> {
                if (values.isEmpty()) args.error("不能读取空数组")
                if (name == "array.first") values.first() else values.last()
            }
            "array.reverse" -> { charge(values.size); values.reverse(); null }
            "array.sort", "array.sort_indices" -> {
                val descending = args.enum("order", PineOrder.ASCENDING) == PineOrder.DESCENDING
                val field = sortField(array.type, args)
                val keys = if (field == null) values else values.map { sortValue(it, field, records, args) }
                val comparator = Comparator<Int> { a, b ->
                    val result = pineCompareSortValues(keys[a], keys[b], args)
                    if (descending) -result else result
                }
                charge(pineCollectionSortWork(values.size))
                val positions = values.indices.sortedWith(comparator)
                if (name == "array.sort") {
                    val sorted = positions.map { values[it] }
                    sorted.forEachIndexed { index, value -> values[index] = value }
                    null
                } else {
                    if (++allocations > MAX_ARRAY_ALLOCATIONS || elements + positions.size > MAX_ARRAY_ELEMENTS) args.error("数组容量超过限制")
                    elements += positions.size
                    PineArray("int", ArrayDeque(positions.map { it.toDouble() })).also(allocated::add)
                }
            }
            "array.fill" -> {
                validate(array.type, args["value"], args)
                val start = args.integer("index_from", 0, 0, values.size)
                val end = args.integer("index_to", values.size, start, values.size)
                charge(end - start)
                for (i in start until end) values[i] = args["value"]
                null
            }
            "array.join" -> {
                val separator = args.text("separator", ",")
                charge(values.size)
                buildString {
                    for ((index, value) in values.withIndex()) {
                        if (length >= MAX_PINE_STRING) break
                        if (index > 0) append(separator.take(MAX_PINE_STRING - length))
                        val item = when (value) {
                            null -> "NaN"
                            is Double -> if (value.isNaN()) "NaN" else if (array.type == "int") value.toLong().toString() else value.toString()
                            is String, is Boolean -> value.toString()
                            else -> args.error("暂不支持连接这种数组类型")
                        }
                        append(item.take(MAX_PINE_STRING - length))
                    }
                }
            }
            "array.covariance" -> covariance(array, requireArray(args["id2"], args.line), args, charge)
            "array.sum", "array.avg", "array.min", "array.max" -> {
                if (array.type != "int" && array.type != "float") args.error("数组统计函数需要数值数组")
                charge(values.size)
                if (name == "array.min" || name == "array.max") {
                    val smallest = name == "array.min"
                    val nth = args.integer("nth", 0, 0, Int.MAX_VALUE)
                    if (nth > 0) {
                        val numbers = values.filterIsInstance<Double>().filter(Double::isFinite)
                        if (numbers.isEmpty()) return Double.NaN
                        if (nth >= numbers.size) args.error("参数 nth 超出数组的有效元素范围")
                        charge(pineCollectionSortWork(numbers.size))
                        return numbers.sorted()[if (smallest) nth else numbers.lastIndex - nth]
                    }
                    var extreme = if (smallest) Double.POSITIVE_INFINITY else Double.NEGATIVE_INFINITY
                    for (value in values) {
                        if (value is Double && value.isFinite()) {
                            extreme = if (smallest) minOf(extreme, value) else maxOf(extreme, value)
                        }
                    }
                    if (extreme.isFinite()) extreme else Double.NaN
                } else {
                    var sum = 0.0
                    var count = 0
                    for (value in values) {
                        if (value is Double && value.isFinite()) {
                            sum += value
                            count++
                        }
                    }
                    when {
                        count == 0 -> Double.NaN
                        name == "array.avg" -> sum / count
                        else -> sum
                    }
                }
            }
            in pineArrayStatistics -> statistics(name, array, args, charge, temporary)
            else -> args.error("不支持的数组函数 $name")
        }
    }

    private fun statistics(name: String, array: PineArray, args: PineArgs, charge: (Int) -> Unit, temporary: Boolean): Any {
        requireNumeric(array.type, args)
        val values = array.values
        charge(values.size)
        if (name == "array.abs") return collectionResult(array.type, values.map { abs(pineNumber(it, args.line)) },
            args, charge, temporary)
        val numbers = values.mapNotNull { (it as? Double)?.takeIf(Double::isFinite) }
        if (name == "array.standardize") {
            val mean = numbers.average()
            val deviation = sqrt(pineCollectionVariance(numbers, mean, biased = true))
            val normalized = if (numbers.isEmpty()) emptyList() else values.map {
                val value = pineNumber(it, args.line)
                if (deviation == 0.0 && value.isFinite()) 1.0 else (value - mean) / deviation
            }
            return collectionResult(array.type, normalized, args, charge, temporary)
        }
        if (numbers.isEmpty()) return Double.NaN
        val result = when (name) {
            "array.range" -> numbers.maxOrNull()!! - numbers.minOrNull()!!
            "array.mode" -> pineCollectionMode(numbers)
            "array.stdev", "array.variance" -> {
                val variance = pineCollectionVariance(numbers, numbers.average(), args.bool("biased", true))
                if (name == "array.stdev") sqrt(variance) else variance
            }
            "array.percentrank" -> {
                val index = args.integer("index", 0, 0, values.lastIndex)
                val target = pineNumber(values[index], args.line)
                if (target.isNaN() || values.size < 2) Double.NaN
                else (numbers.count { it <= target } - 1) * 100.0 / (values.size - 1)
            }
            else -> {
                charge(pineCollectionSortWork(numbers.size))
                val sorted = numbers.sorted()
                if (name == "array.median") pineCollectionMedian(sorted) else {
                    val percentage = args.number("percentage")
                    if (percentage !in 0.0..100.0) args.error("参数 percentage 必须在 0–100 之间")
                    if (name == "array.percentile_nearest_rank") {
                        val index = (ceil(values.size * percentage / 100.0).toInt() - 1).coerceAtLeast(0)
                        sorted.getOrNull(index) ?: Double.NaN
                    } else {
                        val rank = (values.size * percentage / 100.0 - 0.5).coerceIn(0.0, values.lastIndex.toDouble())
                        val lower = floor(rank).toInt()
                        val value = sorted.getOrNull(lower) ?: Double.NaN
                        // An exact rank selects the value directly. Pine propagates missing values during interpolation.
                        if (rank == lower.toDouble()) value
                        else if (numbers.size != values.size) Double.NaN
                        else value + (sorted[lower + 1] - value) * (rank - lower)
                    }
                }
            }
        }
        return result
    }

    private fun covariance(left: PineArray, right: PineArray, args: PineArgs, charge: (Int) -> Unit): Double {
        requireNumeric(left.type, args)
        requireNumeric(right.type, args)
        if (left.values.size != right.values.size) args.error("协方差需要等长数组")
        charge(left.values.size)
        var meanX = 0.0
        var meanY = 0.0
        var sum = 0.0
        var count = 0
        for (i in left.values.indices) {
            val x = pineNumber(left.values[i], args.line)
            val y = pineNumber(right.values[i], args.line)
            if (!x.isFinite() || !y.isFinite()) continue
            count++
            val dx = x - meanX
            meanX += dx / count
            meanY += (y - meanY) / count
            sum += dx * (y - meanY)
        }
        val divisor = count - if (args.bool("biased", true)) 0 else 1
        return if (divisor > 0) sum / divisor else Double.NaN
    }

    fun sortField(type: String, args: PineArgs, numeric: Boolean = false): String? {
        val definition = types[type]
        val allowed = if (numeric) setOf("int", "float") else setOf("int", "float", "string")
        if (definition == null) {
            if (type !in allowed || args.has("sort_field")) args.error("集合元素类型不支持该排序或搜索")
            return null
        }
        val field = when (val key = args["sort_field"]) {
            is String -> definition.fields.firstOrNull { it.name == key }
            else -> definition.fields.getOrNull(args.integer("sort_field", 0, 0, definition.fields.lastIndex))
        }
        return field?.takeIf { it.type in allowed }?.name ?: args.error("参数 sort_field 需要可排序的字段")
    }

    private fun requireNumeric(type: String, args: PineArgs) {
        if (type != "int" && type != "float") args.error("数组统计函数需要数值数组")
    }

    private fun validate(type: String, value: Any?, args: PineArgs) {
        if (pineNa(value)) return
        val valid = when (type) {
            "int" -> value is Double && value.isFinite() && value % 1.0 == 0.0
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
        if (!valid) args.error("数组需要 $type 类型的元素")
    }
}
