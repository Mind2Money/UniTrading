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
        fun index(): Int {
            val requested = args.integer("index", 0, -MAX_ARRAY_SIZE, MAX_ARRAY_SIZE)
            if (requested < 0 && version < 6) args.error("Pine v5 数组索引不能为负数")
            val actual = if (requested < 0) values.size + requested else requested
            if (actual !in values.indices) args.error("数组索引 $requested 超出范围（数量 ${values.size}）")
            return actual
        }
        return when (name) {
            "array.size" -> values.size.toDouble()
            "array.indexof" -> {
                charge(values.size)
                val target = args["value"]
                values.indexOfFirst { it == target || pineNa(it) && pineNa(target) }.toDouble()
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
