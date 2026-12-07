package com.unitrading.chart.pine

import kotlin.math.sqrt

private const val MAX_ARRAY_SIZE = 5_000
private const val MAX_ARRAY_ELEMENTS = 100_000
private const val MAX_ARRAY_ALLOCATIONS = 10_000
private const val MAX_CACHED_LOCAL_SPLITS = 32
private const val MAX_CACHED_SPLIT_LENGTH = 256
private val arrayTypes = listOf("int", "float", "bool", "string", "color", "line", "label", "box", "footprint", "volume_row",
    "chart.point", "polyline", "linefill")
internal val pineIntrabarScalarTypes = setOf("int", "float", "bool", "string", "color")

internal val pineArraySignatures: Map<String, PineSignature> = buildMap {
    for (type in arrayTypes) put("array.new<$type>", pineSignature(0, "size", "initial_value"))
    put("array.size", pineSignature(1, "id"))
    put("array.push", pineSignature(2, "id", "value"))
    put("array.indexof", pineSignature(2, "id", "value"))
    put("array.binary_search_leftmost", pineSignature(2, "id", "val"))
    put("array.remove", pineSignature(2, "id", "index"))
    put("array.get", pineSignature(2, "id", "index"))
    put("array.set", pineSignature(3, "id", "index", "value"))
    put("array.shift", pineSignature(1, "id"))
    put("array.pop", pineSignature(1, "id"))
    put("array.clear", pineSignature(1, "id"))
    for (name in listOf("copy", "first", "last", "reverse", "sum", "avg", "min", "max")) put("array.$name", pineSignature(1, "id"))
    for (name in listOf("unshift", "includes", "lastindexof")) put("array.$name", pineSignature(2, "id", "value"))
    put("array.insert", pineSignature(3, "id", "index", "value"))
    put("array.slice", pineSignature(3, "id", "index_from", "index_to"))
    put("array.concat", pineSignature(2, "id", "array_id"))
    put("array.from", PineSignature(1, List(128) { "value$it" }))
    put("array.sort", pineSignature(1, "id", "order"))
    put("array.sort_indices", pineSignature(1, "id", "order"))
    put("array.fill", pineSignature(2, "id", "value", "index_from", "index_to"))
    put("array.join", pineSignature(1, "id", "separator"))
    for (name in listOf("variance", "stdev")) put("array.$name", pineSignature(1, "id", "biased"))
    for (name in listOf("median", "range")) put("array.$name", pineSignature(1, "id"))
    put("str.split", pineSignature(2, "source", "separator"))
}

internal val pineArrayReaders = setOf(
    "array.size", "array.get", "array.first", "array.last", "array.indexof", "array.lastindexof", "array.includes",
    "array.sum", "array.avg", "array.min", "array.max", "array.variance", "array.stdev", "array.median", "array.range",
    "array.join", "array.copy", "array.sort_indices", "array.binary_search_leftmost",
)

internal class PineArray(val type: String, internal val values: MutableList<Any?>, val readOnly: Boolean = false,
    val identity: Any = Any()) {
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

    private val window get() = values as? Window
    private val depth: Int = (window?.parent?.depth ?: -1) + 1
    val sourceSize: Int get() = window?.parent?.sourceSize ?: values.size

    fun slice(from: Int, to: Int, line: Int): PineArray {
        if (depth >= 64) throw PineException("数组切片嵌套超过限制", line)
        return PineArray(type, Window(this, from, to - from, line), readOnly)
    }

    fun checkpoint(references: Map<PineArray, PineArray>): PineArray {
        val slice = window ?: return PineArray(type, ArrayDeque(values), readOnly, identity)
        val parent = references[slice.parent] ?: slice.parent
        return PineArray(type, Window(parent, slice.start, slice.length, slice.line), readOnly, identity)
    }
}

/** Array references and their contents are isolated to one indicator replay. */
internal class PineArrays(private val objects: PineObjects, private val version: Int) {
    private var allocations = 0
    private var elements = 0
    private var requestedAllocations = 0
    private val allocated = mutableListOf<PineArray>()
    private val localSplits = mutableMapOf<Pair<String, String>, PineArray>()

    /** Preserve aliases while separating mutable array contents across realtime forks. */
    fun checkpoint(newObjects: PineObjects): Pair<PineArrays, Map<PineArray, PineArray>> {
        val copy = PineArrays(newObjects, version)
        copy.allocations = allocations
        copy.elements = elements
        copy.requestedAllocations = requestedAllocations
        copy.localSplits.putAll(localSplits)
        val references = mutableMapOf<PineArray, PineArray>()
        allocated.forEach { original ->
            val cloned = original.checkpoint(references)
            copy.allocated.add(cloned)
            references[original] = cloned
        }
        return copy to references
    }

    fun restoreIntrabar(identity: Any, type: String, values: List<Any?>, line: Int): PineArray {
        if (type !in pineIntrabarScalarTypes) {
            throw PineException("varip 数组暂只支持数值、布尔、文字或颜色", line)
        }
        val target = allocated.firstOrNull { it.identity === identity } ?: run {
            if (++allocations > MAX_ARRAY_ALLOCATIONS) throw PineException("数组总量超过限制", line)
            PineArray(type, ArrayDeque(), identity = identity).also(allocated::add)
        }
        if (target.readOnly) throw PineException("绘图对象列表为只读数组", line)
        val nextCount = elements - target.values.size + values.size
        if (target.sourceSize - target.values.size + values.size > MAX_ARRAY_SIZE || nextCount > MAX_ARRAY_ELEMENTS)
            throw PineException("数组容量超过限制", line)
        elements = nextCount
        target.values.clear()
        target.values.addAll(values)
        return target
    }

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
        if (temporary) {
            charge(data.size)
            return PineArray(type, ArrayDeque(data))
        }
        val overLimit = if (requested) ++requestedAllocations > 8 * MAX_PINE_BARS else ++allocations > MAX_ARRAY_ALLOCATIONS
        if (overLimit || elements + data.size > MAX_ARRAY_ELEMENTS)
            args.error("数组容量超过限制")
        elements += data.size; charge(data.size)
        return PineArray(type, ArrayDeque(data)).also(allocated::add)
    }

    fun call(name: String, args: PineArgs, charge: (Int) -> Unit, elementType: String? = null,
        temporary: Boolean = false): Any? {
        if (name == "str.split") {
            val source = args.text("source")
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
            val data = buildList<Any?>(args.size) {
                for (index in 0 until 128) {
                    if (size == args.size) break
                    if (args.has("value$index")) add(args["value$index"])
                }
            }
            return create(elementType ?: args.error("无法推断 array.from 的元素类型"), data, args.line, charge, temporary = temporary)
        }
        if (name.startsWith("array.new<")) {
            val type = name.substringAfter('<').substringBefore('>')
            val size = args.integer("size", 0, 0, MAX_ARRAY_SIZE)
            val initial = if (!args.has("initial_value") && type == "bool" && version >= 6) false else args["initial_value"]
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
        fun index(allowEnd: Boolean = false): Int {
            val requested = args.integer("index", 0, -MAX_ARRAY_SIZE, MAX_ARRAY_SIZE)
            if (requested < 0 && version < 6) args.error("Pine v5 数组索引不能为负数")
            val actual = if (requested < 0) values.size + requested else requested
            if (actual < 0 || actual > values.size || (!allowEnd && actual == values.size)) args.error("数组索引 $requested 超出范围（数量 ${values.size}）")
            return actual
        }
        fun reserve(count: Int) {
            if (count > MAX_ARRAY_SIZE - array.sourceSize || count > MAX_ARRAY_ELEMENTS - elements) args.error("数组容量超过限制")
            elements += count
        }
        fun matches(value: Any?, target: Any?) = value == target || pineNa(value) && pineNa(target)
        return when (name) {
            "array.size" -> values.size.toDouble()
            "array.indexof", "array.lastindexof", "array.includes" -> {
                charge(values.size)
                val target = args["value"]
                val found = if (name == "array.lastindexof") values.indexOfLast { matches(it, target) }
                    else values.indexOfFirst { matches(it, target) }
                if (name == "array.includes") found >= 0 else found.toDouble()
            }
            "array.binary_search_leftmost" -> {
                val key = args.number("val")
                if (values.isEmpty() || !key.isFinite()) -1.0 else {
                    var low = 0
                    var high = values.size
                    while (low < high) {
                        charge(1)
                        val middle = (low + high) ushr 1
                        if (pineNumber(values[middle], args.line) < key) low = middle + 1 else high = middle
                    }
                    if (low < values.size && values[low] == key) low.toDouble() else (low - 1).coerceAtLeast(0).toDouble()
                }
            }
            "array.push" -> {
                validate(array.type, args["value"], args)
                reserve(1)
                values.add(args["value"]); null
            }
            "array.get" -> values[index()]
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
                if (array.type !in setOf("int", "float", "string")) args.error("数组排序仅支持数值和文本")
                val descending = args.enum("order", PineOrder.ASCENDING) == PineOrder.DESCENDING
                val comparator = Comparator<Int> { a, b ->
                    val left = values[a]; val right = values[b]
                    val missingLeft = pineNa(left) || left == ""
                    val missingRight = pineNa(right) || right == ""
                    val result = when {
                        missingLeft && missingRight -> 0
                        missingLeft -> 1
                        missingRight -> -1
                        left is Double && right is Double -> left.compareTo(right)
                        left is String && right is String -> left.compareTo(right)
                        else -> args.error("数组排序类型无效")
                    }
                    if (descending) -result else result
                }
                charge(values.size * (1 + (if (values.size < 2) 0 else 32 - values.size.countLeadingZeroBits())))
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
            "array.variance", "array.stdev", "array.median", "array.range" -> {
                if (array.type !in setOf("int", "float")) args.error("数组统计函数需要数值数组")
                charge(values.size)
                val numbers = values.mapNotNull { (it as? Double)?.takeIf(Double::isFinite) }
                if (numbers.isEmpty()) Double.NaN else when (name) {
                    "array.range" -> numbers.maxOrNull()!! - numbers.minOrNull()!!
                    "array.median" -> {
                        charge(numbers.size * (1 + 32 - numbers.size.countLeadingZeroBits()))
                        val sorted = numbers.sorted(); val middle = sorted.size / 2
                        if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle]
                    }
                    else -> {
                        val mean = numbers.average(); val divisor = numbers.size - if (args.bool("biased", true)) 0 else 1
                        if (divisor <= 0) Double.NaN else {
                            val variance = numbers.sumOf { (it - mean) * (it - mean) } / divisor
                            if (name == "array.stdev") sqrt(variance) else variance
                        }
                    }
                }
            }
            "array.sum", "array.avg", "array.min", "array.max" -> {
                if (array.type != "int" && array.type != "float") args.error("数组统计函数需要数值数组")
                charge(values.size)
                if (name == "array.min" || name == "array.max") {
                    val smallest = name == "array.min"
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
            else -> args.error("不支持的数组函数 $name")
        }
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
            "footprint" -> value is PineFootprint
            "volume_row" -> value is PineVolumeRow
            else -> value is PineEnumValue && value.typeName == type || value is PineRecordRef && value.typeName == type
        }
        if (!valid) args.error("数组需要 $type 类型的元素")
    }
}
