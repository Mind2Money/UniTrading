package com.unitrading.chart.pine

private const val MAX_ARRAY_SIZE = 5_000
private const val MAX_ARRAY_ELEMENTS = 100_000
private const val MAX_ARRAY_ALLOCATIONS = 10_000
private val arrayTypes = listOf("int", "float", "bool", "string", "color", "line", "label", "box")

internal val pineArraySignatures: Map<String, PineSignature> = buildMap {
    for (type in arrayTypes) put("array.new<$type>", pineSignature(0, "size", "initial_value"))
    put("array.size", pineSignature(1, "id"))
    put("array.push", pineSignature(2, "id", "value"))
    put("array.indexof", pineSignature(2, "id", "value"))
    put("array.remove", pineSignature(2, "id", "index"))
    put("array.get", pineSignature(2, "id", "index"))
    put("array.set", pineSignature(3, "id", "index", "value"))
    put("array.shift", pineSignature(1, "id"))
    put("array.pop", pineSignature(1, "id"))
    put("array.clear", pineSignature(1, "id"))
    for (name in listOf("copy", "first", "last", "reverse", "sum", "avg", "min", "max")) put("array.$name", pineSignature(1, "id"))
    for (name in listOf("unshift", "includes", "lastindexof")) put("array.$name", pineSignature(2, "id", "value"))
    put("array.insert", pineSignature(3, "id", "index", "value"))
    put("array.concat", pineSignature(2, "id", "array_id"))
}

internal class PineArray(val type: String, internal val values: MutableList<Any?>)

/** Array references and their contents are isolated to one indicator replay. */
internal class PineArrays(private val objects: PineObjects, private val version: Int) {
    private var allocations = 0
    private var elements = 0
    private val allocated = mutableListOf<PineArray>()

    /** Preserve aliases while separating mutable array contents across realtime forks. */
    fun checkpoint(newObjects: PineObjects): Pair<PineArrays, Map<PineArray, PineArray>> {
        val copy = PineArrays(newObjects, version)
        copy.allocations = allocations
        copy.elements = elements
        val references = mutableMapOf<PineArray, PineArray>()
        allocated.forEach { original ->
            val cloned = PineArray(original.type, original.values.toMutableList())
            copy.allocated.add(cloned)
            references[original] = cloned
        }
        return copy to references
    }

    fun restoreIntrabar(existing: PineArray?, type: String, values: List<Any?>, line: Int): PineArray {
        if (type !in setOf("int", "float", "bool", "string", "color")) {
            throw PineException("varip 数组暂只支持数值、布尔、文字或颜色", line)
        }
        val target = existing?.takeIf { it.type == type } ?: run {
            if (++allocations > MAX_ARRAY_ALLOCATIONS) throw PineException("数组总量超过限制", line)
            PineArray(type, mutableListOf()).also(allocated::add)
        }
        val nextCount = elements - target.values.size + values.size
        if (values.size > MAX_ARRAY_SIZE || nextCount > MAX_ARRAY_ELEMENTS) throw PineException("数组容量超过限制", line)
        elements = nextCount
        target.values.clear()
        target.values.addAll(values)
        return target
    }

    fun requireArray(value: Any?, line: Int): PineArray = value as? PineArray
        ?: throw PineException("需要有效的数组对象", line)

    fun call(name: String, args: PineArgs, charge: (Int) -> Unit): Any? {
        if (name.startsWith("array.new<")) {
            val type = name.substringAfter('<').substringBefore('>')
            val size = args.integer("size", 0, 0, MAX_ARRAY_SIZE)
            val initial = args["initial_value"]
            validate(type, initial, args)
            if (++allocations > MAX_ARRAY_ALLOCATIONS || elements + size > MAX_ARRAY_ELEMENTS) args.error("数组总量超过限制")
            elements += size
            charge(size)
            return PineArray(type, MutableList(size) { initial }).also(allocated::add)
        }
        val array = requireArray(args["id"], args.line)
        val values = array.values
        fun index(allowEnd: Boolean = false): Int {
            val requested = args.integer("index", 0, -MAX_ARRAY_SIZE, MAX_ARRAY_SIZE)
            if (requested < 0 && version < 6) args.error("Pine v5 数组索引不能为负数")
            val actual = if (requested < 0) values.size + requested else requested
            if (actual < 0 || actual > values.size || (!allowEnd && actual == values.size)) args.error("数组索引 $requested 超出范围（数量 ${values.size}）")
            return actual
        }
        fun reserve(count: Int) {
            if (count > MAX_ARRAY_SIZE - values.size || count > MAX_ARRAY_ELEMENTS - elements) args.error("数组容量超过限制")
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
            "array.push" -> {
                validate(array.type, args["value"], args)
                if (values.size >= MAX_ARRAY_SIZE || elements >= MAX_ARRAY_ELEMENTS) args.error("数组容量超过限制")
                values.add(args["value"]); elements++; null
            }
            "array.get" -> values[index()]
            "array.set" -> { validate(array.type, args["value"], args); values[index()] = args["value"]; null }
            "array.remove" -> { val i = index(); charge(values.size - i); elements--; values.removeAt(i) }
            "array.shift" -> {
                if (values.isEmpty()) args.error("不能从空数组取出元素")
                charge(values.size); elements--; values.removeAt(0)
            }
            "array.pop" -> {
                if (values.isEmpty()) args.error("不能从空数组取出元素")
                elements--; values.removeAt(values.lastIndex)
            }
            "array.clear" -> { charge(values.size); elements -= values.size; values.clear(); null }
            "array.unshift", "array.insert" -> {
                validate(array.type, args["value"], args)
                val position = if (name == "array.unshift") 0 else index(allowEnd = true)
                reserve(1); charge(values.size - position); values.add(position, args["value"]); null
            }
            "array.copy" -> {
                if (++allocations > MAX_ARRAY_ALLOCATIONS || elements + values.size > MAX_ARRAY_ELEMENTS) args.error("数组总量超过限制")
                elements += values.size; charge(values.size)
                PineArray(array.type, values.toMutableList()).also(allocated::add)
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
            "array.sum", "array.avg", "array.min", "array.max" -> {
                if (array.type !in setOf("int", "float")) args.error("数组统计函数需要数值数组")
                charge(values.size)
                val numbers = values.mapNotNull { (it as? Double)?.takeIf(Double::isFinite) }
                if (numbers.isEmpty()) Double.NaN else when (name) {
                    "array.sum" -> numbers.sum()
                    "array.avg" -> numbers.average()
                    "array.min" -> numbers.minOrNull()!!
                    else -> numbers.maxOrNull()!!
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
            "box", "line", "label" -> objects.isReference(type, value)
            else -> false
        }
        if (!valid) args.error("数组需要 $type 类型的元素")
    }
}
