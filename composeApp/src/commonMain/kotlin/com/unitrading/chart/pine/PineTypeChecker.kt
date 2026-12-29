package com.unitrading.chart.pine

// A historical snapshot cannot replay side effects or fix a mark whose offset
// pointed beyond the old right edge. Include positional and named offsets.
internal fun pineRequiresFreshHistory(name: String, args: List<String>): Boolean = when (name) {
    "alert", "math.random" -> true
    "barcolor", "bgcolor", "plotshape", "plotchar", "plotarrow" -> "offset" in args
    else -> name.startsWith("log.")
}

/** Qualifier strength follows Pine's const < input < simple < series hierarchy. */
internal enum class Qualifier { CONST, INPUT, SIMPLE, SERIES }
private data class Qualification(
    val minimum: Qualifier = Qualifier.CONST,
    val implicitSeries: Set<PineParameter> = emptySet(),
) {
    val strength get() = if (implicitSeries.isEmpty()) minimum else Qualifier.SERIES

    fun with(other: Qualification): Qualification {
        val combined = maxOf(minimum, other.minimum)
        return if (combined == Qualifier.SERIES) Qualification(combined)
            else Qualification(combined, implicitSeries + other.implicitSeries)
    }

    fun with(floor: Qualifier) = with(Qualification(floor))
}

internal fun isPineReferenceType(kind: String, userTypes: Map<String, PineStmt.TypeDef>): Boolean =
    kind.substringBefore('<') in pineReferenceTypes || kind in userTypes

internal val pineIntrabarReferenceTypes = setOf("chart.point", "footprint", "volume_row")

internal fun pineIntrabarCollectionType(kind: String, userTypes: Map<String, PineStmt.TypeDef>): Boolean {
    val visited = mutableSetOf<String>()
    fun supported(type: String, allowCollection: Boolean): Boolean {
        if (type in pineIntrabarScalarTypes || type in pineIntrabarReferenceTypes) return true
        val definition = userTypes[type]
        if (definition != null) {
            return !visited.add(type) || definition.fields.all { supported(it.type, allowCollection = true) }
        }
        if (!allowCollection || '<' !in type) return false
        val namespace = type.substringBefore('<')
        val template = type.substringAfter('<').removeSuffix(">")
        return when (namespace) {
            "array", "matrix" -> supported(template, allowCollection = false)
            "map" -> template.substringBefore(',') in pineIntrabarScalarTypes &&
                supported(template.substringAfter(',', ""), allowCollection = false)
            else -> false
        }
    }
    return supported(kind, allowCollection = true)
}

private val pineCollectionReferenceElements = setOf(
    "line", "box", "label", "polyline", "linefill", "chart.point", "table", "footprint", "volume_row",
)

private val pineReferenceTypes = setOf(
    "array", "map", "matrix", "line", "box", "label", "polyline", "linefill", "chart.point",
    "table", "footprint", "volume_row", "plot", "hline",
)

private data class ValueType(
    val kind: String,
    val qualification: Qualification = Qualification(),
    val items: List<ValueType> = emptyList(),
) {
    constructor(kind: String, qualifier: Qualifier, items: List<ValueType> = emptyList()) :
        this(kind, Qualification(qualifier), items)

    val qualifier get() = qualification.strength
    fun with(q: Qualifier) = with(Qualification(q))
    fun with(q: Qualification) = copy(qualification = qualification.with(q))
    val numeric get() = kind == "int" || kind == "float"
    val numericOrNa get() = numeric || kind == "na"
}
internal sealed interface PineSecurityType {
    data class Value(val kind: String) : PineSecurityType
    data object BooleanValue : PineSecurityType
    data class Tuple(val items: List<PineSecurityType>) : PineSecurityType
}
internal data class PineTypeAnalysis(val arrayTypes: Map<String, String>, val booleanConditionals: Set<String>, val booleanCalls: Set<String>,
    val securityTypes: Map<String, PineSecurityType>, val callBindings: Map<String, PineResolvedCall>,
    val usesMatrixRows: Boolean, val usesFootprint: Boolean, val securityCaptures: Map<String, PineSecurityCapturePlan>,
    val integerHistoryOffsets: Set<String>, val integerPlotOffsets: Set<String>, val tupleTypes: Map<String, PineSecurityType.Tuple>,
    val runtimeVariables: Int, val numericVariables: Map<String, Set<String>>,
    val localHistoryVariables: Map<String, Set<String>>, val staticRequestCaptures: Map<String, PineSecurityCapturePlan>,
    val taCalls: Map<String, PineTaCallOptions>, val drawingLine: Int?, val usesRequestBarLimit: Boolean,
    val usesWallClock: Boolean, val usesRightEdge: Boolean, val usesChartViewport: Boolean, val usesChartType: Boolean,
    val usesIntrabarContext: Boolean)

internal data class PineResolvedCall(
    val name: String, val arguments: List<String>, val function: PineStmt.Function? = null,
)

/** Optional compiler observations for the desktop conformance audit. */
internal data class PineCallType(
    val id: Int, val line: Int, val name: String, val method: Boolean,
    val argumentTypes: List<String>, val resultType: String,
)

internal fun pineBuiltinMethodSignature(namespace: String, name: String, userCopy: Boolean = false): PineSignature? = when (namespace) {
    "array" -> pineArraySignatures[name]?.takeIf { it.parameters.firstOrNull() == "id" }
    "map", "matrix" -> pineCollectionSignatures[name]
    "line", "box", "label", "polyline", "linefill" -> pineObjectSignatures[name]?.takeIf { it.parameters.firstOrNull() == "id" }
    "chart.point" -> pineChartPointSignatures[name]?.takeIf { it.parameters.firstOrNull() == "id" }
    "table" -> pineTableSignatures[name]?.takeIf { it.parameters.firstOrNull() == "table_id" }
    "footprint", "volume_row" -> pineFootprintSignatures[name]
    else -> if (userCopy) pineSignature(1, "id") else null
}

/** Static checking for the value and reference types that the runtime can execute. */
internal class PineTypeChecker(
    private val program: PineProgram,
    private val boundArguments: Map<Int, List<String>>,
    private val functionCandidates: Map<Int, List<PineStmt.Function>>,
    private val methods: Map<String, List<PineStmt.Function>>,
    private val enumValues: Map<String, PineEnumValue>,
    private val userTypes: Map<String, PineStmt.TypeDef>,
    private val dynamicRequests: Boolean,
    private val observeCallType: ((PineCallType) -> Unit)? = null,
) {
    private val learned = mutableMapOf<String, Qualification>()
    private val inferredSimple = mutableSetOf<PineParameter>()
    private val assigned = mutableSetOf<String>()
    private val arrayTypes = mutableMapOf<String, String>()
    private val booleanConditionals = mutableSetOf<String>()
    private val booleanCalls = mutableSetOf<String>()
    private val securityTypes = mutableMapOf<String, PineSecurityType>()
    private val securityCaptures = mutableMapOf<String, PineSecurityCapturePlan>()
    private val staticRequestCaptures = mutableMapOf<String, PineSecurityCapturePlan>()
    private val integerHistoryOffsets = mutableSetOf<String>()
    private val integerPlotOffsets = mutableSetOf<String>()
    private val tupleTypes = mutableMapOf<String, PineSecurityType.Tuple>()
    private val callBindings = mutableMapOf<String, PineResolvedCall>()
    private val variablesByRuntimeScope = mutableMapOf<String, Int>()
    private val numericVariables = mutableMapOf<String, Set<String>>()
    private val localHistoryVariables = mutableMapOf<String, MutableSet<String>>()
    private val taCalls = mutableMapOf<String, PineTaCallOptions>()
    private var usesMatrixRows = false
    private var usesFootprint = false
    private var usesRequestBarLimit = false
    private var drawingLine: Int? = null
    private var usesWallClock = false
    private var usesRightEdge = false
    private var usesChartViewport = false
    private var usesChartType = false
    private var usesIntrabarContext = false
    private var checkingDefinition = false
    private val activeFunctions = mutableSetOf<Int>()
    private var activeLibraryExports = 0
    private var changed = false
    private var checking = false
    private var calls = 0

    private data class ValueSource(val expression: PineExpr, val scope: Scope)
    private data class TypeVariable(val name: String, val key: String, val type: ValueType, val limit: Qualifier?,
        val immutable: Boolean, val persistent: Boolean = false, val source: ValueSource? = null, val exportedParameter: Boolean = false)

    private class Scope(val parent: Scope?, val root: Scope?, val path: String, val insideStructure: Boolean = false) {
        val variables = mutableMapOf<String, TypeVariable>()
        fun find(name: String): TypeVariable? = variables[name] ?: parent?.find(name)
        fun owner(name: String): Scope? = if (name in variables) this else parent?.owner(name)
        fun localNames(): Set<String> = if (parent == null) emptySet() else parent.localNames() + variables.keys
        fun global(): Scope = root ?: this
        fun child(suffix: String) = Scope(this, global(), "$path/$suffix", insideStructure = true)
    }

    fun check(): PineTypeAnalysis {
        repeat(16) {
            changed = false
            calls = 0
            analyze(program.statements, Scope(null, null, "root"), Qualification(), resultUsed = false)
            if (!changed) return finish()
        }
        throw PineException("类型推断未收敛，请简化变量依赖", 1)
    }

    private fun finish(): PineTypeAnalysis {
        checking = true; calls = 0; arrayTypes.clear(); booleanConditionals.clear(); booleanCalls.clear(); securityTypes.clear()
        callBindings.clear(); securityCaptures.clear(); integerHistoryOffsets.clear(); integerPlotOffsets.clear(); tupleTypes.clear()
        analyze(program.statements, Scope(null, null, "root"), Qualification(), resultUsed = false)
        return PineTypeAnalysis(arrayTypes.toMap(), booleanConditionals.toSet(), booleanCalls.toSet(),
            securityTypes.toMap(), callBindings.toMap(), usesMatrixRows, usesFootprint, securityCaptures.toMap(),
            integerHistoryOffsets.toSet(), integerPlotOffsets.toSet(), tupleTypes.toMap(), variablesByRuntimeScope.values.sum(),
            numericVariables.toMap(), localHistoryVariables.mapValues { it.value.toSet() }, staticRequestCaptures.toMap(),
            taCalls.toMap(), drawingLine, usesRequestBarLimit, usesWallClock, usesRightEdge, usesChartViewport, usesChartType,
            usesIntrabarContext)
    }

    // Uncalled function bodies and type declarations must still type-check. Their defaults are
    // evaluated in global scope at call sites, so the scope path alone cannot identify a live read.
    private inline fun <T> definitionOnly(block: () -> T): T {
        val old = checkingDefinition
        checkingDefinition = true
        return try { block() } finally { checkingDefinition = old }
    }

    private fun observeContext(path: String) {
        if (!checking || checkingDefinition) return
        when (path) {
            "timenow" -> usesWallClock = true
            "last_bar_index", "last_bar_time" -> usesRightEdge = true
            in pineChartViewportNames -> usesChartViewport = true
            in pineChartTypeNames -> usesChartType = true
            // Only isfirst is fixed by the validated beginning of the sample.
            else -> if (path.startsWith("barstate.") && path != "barstate.isfirst") usesIntrabarContext = true
        }
    }

    private fun report(message: String, line: Int) { if (checking) throw PineException(message, line) }
    private fun accepts(expected: String, actual: ValueType, line: Int): Boolean = expected == "unknown" || actual.kind == "unknown" || actual.kind == expected ||
        expected == "float" && actual.kind == "int" || actual.kind == "na" && expected !in setOf("bool", "void") ||
        program.legacyAt(line) && expected == "bool" && actual.numericOrNa
    private fun requireType(actual: ValueType, expected: String, line: Int, label: String) {
        if (!accepts(expected, actual, line)) report("$label 需要 $expected 类型，实际为 ${actual.kind}", line)
    }
    private fun requireNumeric(actual: ValueType, line: Int, label: String) {
        if (actual.kind !in setOf("int", "float", "na", "unknown")) report("$label 需要数值，实际为 ${actual.kind}", line)
    }
    private fun inferred(qualification: Qualification): Qualification =
        if (qualification.implicitSeries.isEmpty() || inferredSimple.isEmpty()) qualification
        else qualification.copy(implicitSeries = qualification.implicitSeries - inferredSimple)

    private fun supportsQualifier(actual: ValueType, limit: Qualifier): Boolean =
        actual.kind == "unknown" || actual.qualifier <= limit ||
            !checking && limit == Qualifier.SIMPLE && actual.qualification.minimum <= limit &&
            actual.qualification.implicitSeries.isNotEmpty()

    private fun requireQualifier(actual: ValueType, limit: Qualifier, line: Int, label: String) {
        if (actual.kind == "unknown" || actual.qualifier <= limit) return
        if (!checking && supportsQualifier(actual, limit)) {
            if (inferredSimple.addAll(actual.qualification.implicitSeries)) changed = true
        } else report("$label 需要 ${limit.name.lowercase()} 或更弱限定符，实际为 ${actual.qualifier.name.lowercase()}", line)
    }

    private fun parameterLimit(parameter: PineParameter): Qualifier = when (parameter.qualifier) {
        "const" -> Qualifier.CONST
        "simple" -> Qualifier.SIMPLE
        else -> if (parameter in inferredSimple) Qualifier.SIMPLE else Qualifier.SERIES
    }

    private fun parameterType(parameter: PineParameter, actual: ValueType): ValueType {
        val kind = parameter.type ?: actual.kind
        val qualification = when {
            parameter.qualifier == "series" -> Qualification(Qualifier.SERIES)
            parameter.qualifier != null || parameter in inferredSimple -> Qualification(parameterLimit(parameter))
            parameter.type == null -> actual.qualification
            // A use inside the definition can require simple. A caller's argument
            // alone does not weaken a parameter declared with an explicit value type.
            else -> Qualification(Qualifier.SIMPLE, setOf(parameter))
        }
        return type(kind, qualification)
    }

    private fun acceptsBuiltin(actual: ValueType, expected: PineArgumentContract, line: Int): Boolean =
        expected.kinds.any { kind -> accepts(kind, actual, line) || kind.endsWith("<>") && actual.kind.startsWith(kind.dropLast(1)) }

    private fun requireBuiltinArguments(name: String, args: Map<String, ValueType>, line: Int) {
        for ((parameter, actual) in args) {
            val contract = pineBuiltinArgumentContract(name, parameter) ?: continue
            val label = "$name 的 $parameter"
            if (!acceptsBuiltin(actual, contract, line))
                report("$label 需要 ${contract.kinds.joinToString(" 或 ")} 类型，实际为 ${actual.kind}", line)
            requireQualifier(actual, contract.limit, line, label)
        }
    }
    private fun type(name: String, q: Qualifier = Qualifier.CONST): ValueType = type(name, Qualification(q))
    private fun type(name: String, qualification: Qualification): ValueType =
        ValueType(name, if (isPineReferenceType(name, userTypes)) Qualification(Qualifier.SERIES) else inferred(qualification))
    private fun collectionValueType(kind: String): Boolean = kind in pineIntrabarScalarTypes ||
        kind in pineCollectionReferenceElements || kind in userTypes || enumValues.values.any { it.typeName == kind }

    private fun requireCollectionType(kind: String, line: Int) {
        val namespace = kind.substringBefore('<')
        if (namespace !in setOf("array", "matrix", "map") || '<' !in kind) return
        val parts = kind.substringAfter('<').dropLast(1).split(',')
        if (namespace == "map") {
            val key = parts.first()
            if (key !in pineIntrabarScalarTypes && enumValues.values.none { it.typeName == key })
                report("map 的键需要基本类型或枚举，实际为 $key", line)
        }
        val element = parts.last()
        if (!collectionValueType(element)) report("$namespace 的集合元素不能使用 $element 类型", line)
    }

    private fun resultType(value: ValueType): PineSecurityType = when (value.kind) {
        "bool" -> PineSecurityType.BooleanValue
        "tuple" -> PineSecurityType.Tuple(value.items.map(::resultType))
        else -> PineSecurityType.Value(value.kind.takeUnless { it == "unknown" || it == "na" } ?: "float")
    }
    private fun qualificationOf(values: Iterable<ValueType>): Qualification =
        values.fold(Qualification()) { result, value -> result.with(inferred(value.qualification)) }

    private fun stronger(a: ValueType, b: ValueType): Qualification = a.qualification.with(b.qualification)
    private fun merged(a: ValueType, b: ValueType, line: Int): ValueType {
        val q = stronger(a, b)
        if (a.kind == "unknown" || b.kind == "unknown") return ValueType("unknown", q)
        if (a.kind == "na" && (program.legacyAt(line) || b.kind != "bool")) return b.with(q)
        if (b.kind == "na" && (program.legacyAt(line) || a.kind != "bool")) return a.with(q)
        if (a.kind == b.kind && a.kind == "tuple") {
            if (a.items.size != b.items.size) { report("不同分支的元组长度必须一致", line); return ValueType("unknown", q) }
            return ValueType("tuple", q, a.items.zip(b.items) { x, y -> merged(x, y, line) })
        }
        if (a.kind == b.kind) return a.with(q)
        if (a.kind in setOf("int", "float") && b.kind in setOf("int", "float")) return ValueType("float", q)
        report("表达式的类型 ${a.kind} 和 ${b.kind} 不兼容", line)
        return ValueType("unknown", q)
    }

    private fun analyze(statements: List<PineStmt>, scope: Scope, flow: Qualification, resultUsed: Boolean = true): ValueType {
        var result = ValueType("void")
        for ((index, statement) in statements.withIndex()) {
        val used = resultUsed && index == statements.lastIndex
        result = when (statement) {
            is PineStmt.Declare -> {
                val initial = expression(statement.initializer, scope, flow)
                if (checking && "/definition:" !in scope.path) {
                    if (statement.intrabar) usesIntrabarContext = true
                    statement.numericInitializer = statement.numericInitializer != false && initial.numericOrNa
                }
                val specified = statement.declaredType
                val reference = isPineReferenceType(specified ?: initial.kind, userTypes)
                val limit = when (statement.qualifier) {
                    "const" -> if (reference) null else Qualifier.CONST
                    "simple" -> Qualifier.SIMPLE
                    else -> null
                }
                if (specified == null && initial.kind == "na") report("以 na 初始化时必须声明变量类型", statement.line)
                if (initial.kind == "void") report("无返回值的调用不能赋给变量", statement.line)
                if (specified != null) {
                    requireCollectionType(specified, statement.line)
                    requireType(initial, specified, statement.line, "变量 ${statement.name}")
                }
                if (limit != null) {
                    val value = if (reference) initial.with(Qualifier.SERIES) else initial
                    requireQualifier(value, limit, statement.line, "变量 ${statement.name}")
                }
                val kind = specified ?: initial.kind
                if (statement.intrabar) requireIntrabarType(kind, statement.line)
                val key = "${scope.path}:${statement.name}"
                val declared = when (statement.qualifier) {
                    "series" -> Qualifier.SERIES
                    "simple" -> Qualifier.SIMPLE
                    else -> Qualifier.CONST
                }
                val q = initial.qualification.with(learned[key] ?: Qualification()).with(declared)
                val value = type(kind, q).copy(items = initial.items)
                val source = if (!statement.persistent && key !in assigned) ValueSource(statement.initializer, scope) else null
                scope.variables[statement.name] = TypeVariable(statement.name, key, value, limit, statement.qualifier == "const", statement.persistent, source)
                value
            }
            is PineStmt.Assign -> {
                val value = expression(statement.value, scope, flow)
                if (checking && "/definition:" !in scope.path) {
                    statement.numericOperand = statement.numericOperand != false && value.numericOrNa
                }
                val variable = scope.find(statement.name)
                if (variable != null) {
                    if (assigned.add(variable.key)) changed = true
                    requireType(value, variable.type.kind, statement.line, "变量 ${statement.name}")
                    if (variable.immutable) report("不能重新赋值 const 变量 ${statement.name}", statement.line)
                    variable.limit?.let { requireQualifier(value.with(flow), it, statement.line, "变量 ${statement.name}") }
                    if (statement.operator != ":=") {
                        if (statement.operator == "+=" && variable.type.kind == "string") requireType(value, "string", statement.line, "字符串拼接")
                        else { requireNumeric(variable.type, statement.line, "赋值运算"); requireNumeric(value, statement.line, "赋值运算") }
                    }
                    val previous = inferred(learned[variable.key] ?: Qualification())
                    val next = inferred(previous.with(variable.type.qualification).with(value.qualification).with(flow))
                        .with(if (variable.persistent) Qualifier.SERIES else Qualifier.CONST)
                    if (next != previous) { learned[variable.key] = next; changed = true }
                }
                value
            }
            is PineStmt.FieldAssign -> {
                val fieldType = name(statement.path, scope, statement.line)
                val value = expression(statement.value, scope, flow)
                requireType(value, fieldType.kind, statement.line, "字段 ${statement.path}")
                if (statement.operator != ":=") {
                    if (statement.operator == "+=" && fieldType.kind == "string") requireType(value, "string", statement.line, "字段拼接")
                    else { requireNumeric(fieldType, statement.line, "字段运算"); requireNumeric(value, statement.line, "字段运算") }
                }
                value
            }
            is PineStmt.Evaluate -> expression(statement.expression, scope, flow, resultUsed = used)
            is PineStmt.TupleDeclare -> {
                val value = expression(statement.initializer, scope, flow)
                if (value.kind !in setOf("tuple", "unknown")) report("元组声明需要多个返回值", statement.line)
                if (value.kind == "tuple" && value.items.size != statement.names.size) report("元组变量数量与返回值数量不一致", statement.line)
                if (checking && value.kind == "tuple")
                    tupleTypes["${scope.path}:${statement.line}"] = PineSecurityType.Tuple(value.items.map(::resultType))
                statement.names.forEachIndexed { index, name -> if (name != "_") {
                    val item = value.items.getOrNull(index)?.with(value.qualification) ?: ValueType("unknown", value.qualification)
                    val key = "${scope.path}:$name"
                    scope.variables[name] = TypeVariable(name, key, item.with(inferred(learned[key] ?: Qualification())), null, false)
                } }
                value
            }
            is PineStmt.Function -> {
                val local = Scope(scope.global(), scope.global(), "${scope.path}/definition:${statement.line}")
                for (parameter in statement.parameters) {
                    parameter.type?.let { requireCollectionType(it, parameter.line) }
                    if (statement.exported) parameter.type?.let { requirePublicLibraryType(it, parameter.line) }
                    val value = parameterType(parameter, type("unknown"))
                    if (parameter.qualifier == "simple")
                        requireQualifier(value, Qualifier.SIMPLE, parameter.line, "参数 ${parameter.name}")
                    local.variables[parameter.name] = TypeVariable(parameter.name, "${local.path}:${parameter.name}",
                        value, null, true, exportedParameter = statement.exported)
                }
                definitionOnly { analyzeFunction(statement, local, Qualification(), resultUsed = false, statement.line) }
                ValueType("void")
            }
            is PineStmt.Enum -> ValueType("void")
            is PineStmt.TypeDef -> {
                for (field in statement.fields) {
                    requireCollectionType(field.type, field.line)
                    if (statement.name.startsWith('@') && statement.name !in program.libraryPrivateTypes)
                        requirePublicLibraryType(field.type, field.line)
                    if (field.intrabar) requireIntrabarType(field.type, field.line)
                    field.default?.let {
                        val literal = it is PineExpr.Literal || it is PineExpr.ColorLiteral ||
                            it is PineExpr.Unary && it.operator in setOf("-", "+") && it.value is PineExpr.Literal
                        val builtin = it is PineExpr.Name && (it.path in pineMarketNames || it.path in pineConstants || it.path == "na")
                        if (!literal && !builtin) report("字段 ${field.name} 的默认值需要字面量或内置变量", field.line)
                        val default = definitionOnly { expression(it, scope, flow) }
                        requireType(default, field.type, field.line, "字段 ${field.name}")
                    }
                }
                ValueType("void")
            }
            is PineStmt.If -> conditional(statement, scope, flow, used)
            is PineStmt.Switch -> conditional(statement, scope, flow, used)
            is PineStmt.Once -> {
                val condition = statement.condition?.let { expression(it, scope, flow) } ?: type("bool")
                requireType(condition, "bool", statement.line, "once 条件")
                analyze(statement.body, scope.child(statement.scopeKey), flow.with(condition.qualification), resultUsed = false)
                type("void")
            }
            is PineStmt.For -> {
                val start = expression(statement.from, scope, flow); val end = expression(statement.to, scope, flow)
                requireType(start, "int", statement.line, "for 起点"); requireType(end, "int", statement.line, "for 终点")
                statement.step?.let { requireType(expression(it, scope, flow), "int", it.line, "for 步长") }
                val body = scope.child("for:${statement.line}")
                body.variables[statement.variable] = TypeVariable(statement.variable, "${body.path}:${statement.variable}", type("int", Qualifier.SERIES), null, false)
                analyze(statement.body, body, flow.with(stronger(start, end)), resultUsed = used).with(stronger(start, end))
            }
            is PineStmt.ForEach -> {
                val collection = expression(statement.collection, scope, flow)
                val template = collection.kind.substringAfter('<').removeSuffix(">")
                val namespace = collection.kind.substringBefore('<')
                val (index, element) = when (namespace) {
                    "array" -> "int" to template
                    "matrix" -> {
                        if (checking && !scope.path.contains("/definition:")) usesMatrixRows = true
                        "int" to "array<$template>"
                    }
                    "map" -> {
                        if (statement.indexVariable == null) report("for … in 映射时需要写出 [键, 值]", statement.line)
                        template.substringBefore(',') to template.substringAfter(',')
                    }
                    else -> {
                        if (namespace != "unknown") report("for … in 需要数组、矩阵或映射", statement.line)
                        "unknown" to "unknown"
                    }
                }
                val body = scope.child(statement.scopeKey)
                for ((name, kind) in listOf(statement.variable to element, statement.indexVariable to index)) {
                    if (name != null && name != "_")
                        body.variables[name] = TypeVariable(name, "${body.path}:$name", type(kind, Qualifier.SERIES), null, false)
                }
                analyze(statement.body, body, flow.with(collection.qualification), resultUsed = used).with(collection.qualification)
            }
            is PineStmt.While -> {
                val condition = expression(statement.condition, scope, flow)
                requireType(condition, "bool", statement.line, "while 条件")
                analyze(statement.body, scope.child("while:${statement.line}"), flow.with(condition.qualification), resultUsed = used).with(condition.qualification)
            }
            is PineStmt.Break, is PineStmt.Continue -> ValueType("void")
        } }
        // A function's variables occupy separate history slots at each invocation site.
        if (checking && "/definition:" !in scope.path && scope.variables.isNotEmpty()) {
            variablesByRuntimeScope[scope.path] = scope.variables.size
            val numbers = scope.variables.values.filter { it.type.numeric && it.type.qualifier == Qualifier.SERIES }
                .mapTo(mutableSetOf()) { it.name }
            if (numbers.isNotEmpty()) numericVariables[scope.path] = numbers
        }
        return result
    }

    private fun conditional(statement: PineStmt.If, scope: Scope, flow: Qualification, resultUsed: Boolean = true): ValueType {
        val condition = expression(statement.condition, scope, flow)
        requireType(condition, "bool", statement.line, "if 条件")
        val nextFlow = flow.with(condition.qualification)
        val yes = analyze(statement.thenBranch, scope.child("if:${statement.line}:true"), nextFlow, resultUsed)
        val no = if (statement.elseBranch.isEmpty()) null else analyze(statement.elseBranch, scope.child("if:${statement.line}:false"), nextFlow, resultUsed)
        if (!resultUsed) return type("void")
        return (if (no == null) yes else merged(yes, no, statement.line)).with(condition.qualification)
    }

    private fun conditional(statement: PineStmt.Switch, scope: Scope, flow: Qualification, resultUsed: Boolean = true): ValueType {
        val subject = statement.subject?.let { expression(it, scope, flow) }
        var q = subject?.qualification ?: Qualification()
        var result: ValueType? = null
        statement.cases.forEachIndexed { index, case ->
            val condition = case.condition?.let { expression(it, scope, flow) }
            if (subject == null && condition != null) requireType(condition, "bool", case.line, "switch 条件")
            if (subject != null && condition != null) merged(subject, condition, case.line)
            q = q.with(condition?.qualification ?: Qualification())
            val value = analyze(case.body, scope.child("switch:${statement.line}:$index"), flow.with(q), resultUsed)
            if (resultUsed) result = result?.let { merged(it, value, case.line) } ?: value
        }
        return (result ?: ValueType("unknown")).with(q)
    }

    private fun expression(expr: PineExpr, scope: Scope, flow: Qualification, resultUsed: Boolean = true): ValueType = when (expr) {
        is PineExpr.Literal -> when (expr.value) {
            is Double -> type(expr.numericKind ?: "float")
            is Boolean -> type("bool")
            is String -> type("string")
            else -> type("unknown")
        }
        is PineExpr.ColorLiteral -> type("color")
        is PineExpr.Name -> {
            observeContext(expr.path)
            name(expr.path, scope, expr.line)
        }
        is PineExpr.Field -> field(expression(expr.receiver, scope, flow), expr.name, expr.line)
        is PineExpr.Unary -> {
            val value = expression(expr.value, scope, flow)
            if (expr.operator == "not") { requireType(value, "bool", expr.line, "not"); type("bool", value.qualification) }
            else { requireNumeric(value, expr.line, "一元运算"); value }
        }
        is PineExpr.Binary -> {
            if (expr.operator in setOf("==", "!=", "<", "<=", ">", ">=") &&
                listOf(expr.left, expr.right).any { it is PineExpr.Name && it.path == "na" })
                report("不能直接比较 na，请使用 na() 判断缺失值", expr.line)
            val left = expression(expr.left, scope, flow); val right = expression(expr.right, scope, flow)
            if (checking && "/definition:" !in scope.path && expr.operator != "and" && expr.operator != "or") {
                expr.numericOperands = expr.numericOperands != false && left.numericOrNa && right.numericOrNa
                if (program.legacyAt(expr.line) && expr.operator == "/") {
                    expr.v5IntegerDivision = expr.v5IntegerDivision != false && left.kind == "int" && right.kind == "int" &&
                        left.qualifier == Qualifier.CONST && right.qualifier == Qualifier.CONST
                }
            }
            val q = stronger(left, right)
            if (left.kind == "display" && right.kind == "display" && expr.operator in setOf("+", "-")) type("display", q)
            else if (left.kind == "text_format" && right.kind == "text_format" && expr.operator == "+") type("text_format", q)
            else when (expr.operator) {
                "and", "or" -> { requireType(left, "bool", expr.line, expr.operator); requireType(right, "bool", expr.line, expr.operator); type("bool", q) }
                "==", "!=" -> { merged(left, right, expr.line); type("bool", q) }
                "<", "<=", ">", ">=" -> {
                    requireNumeric(left, expr.line, expr.operator); requireNumeric(right, expr.line, expr.operator)
                    type("bool", q)
                }
                "+" -> if (left.kind == "string" || right.kind == "string") {
                    requireType(left, "string", expr.line, "+"); requireType(right, "string", expr.line, "+"); type("string", q)
                } else {
                    requireNumeric(left, expr.line, "+"); requireNumeric(right, expr.line, "+"); merged(left, right, expr.line)
                }
                else -> {
                    requireNumeric(left, expr.line, expr.operator); requireNumeric(right, expr.line, expr.operator)
                    // Operator types follow their operands. Division can still carry a fractional value in v6.
                    merged(left, right, expr.line)
                }
            }
        }
        is PineExpr.Choose -> {
            val condition = expression(expr.condition, scope, flow); requireType(condition, "bool", expr.line, "三元条件")
            merged(expression(expr.yes, scope, flow), expression(expr.no, scope, flow), expr.line).with(condition.qualification)
        }
        is PineExpr.Tuple -> {
            val values = expr.values.map { expression(it, scope, flow) }
            ValueType("tuple", qualificationOf(values), values)
        }
        is PineExpr.LoopValue -> analyze(listOf(expr.loop), scope, flow)
        is PineExpr.IfValue -> conditional(expr.conditional, scope, flow).also {
            if (checking && it.kind == "bool") booleanConditionals.add("${scope.path}:${expr.line}")
        }
        is PineExpr.SwitchValue -> conditional(expr.conditional, scope, flow).also {
            if (checking && it.kind == "bool") booleanConditionals.add("${scope.path}:${expr.line}")
        }
        is PineExpr.History -> {
            if (!program.legacyAt(expr.line) && (expr.value is PineExpr.Literal || expr.value is PineExpr.ColorLiteral))
                report("Pine v6 不允许直接引用字面量的历史", expr.line)
            if (!program.legacyAt(expr.line) && (expr.value is PineExpr.Field || expr.value is PineExpr.Name && '.' in expr.value.path &&
                scope.find(expr.value.path.substringBefore('.'))?.type?.kind in userTypes))
                report("Pine v6 不允许直接引用自定义对象字段的历史", expr.line)
            val offset = expression(expr.offset, scope, flow); requireType(offset, "int", expr.line, "历史偏移")
            if (checking) {
                if (offset.kind == "int") integerHistoryOffsets.add("${scope.path}:${expr.id}")
                val variable = (expr.value as? PineExpr.Name)?.path
                val owner = variable?.let(scope::owner)
                if (variable != null && owner?.parent != null && !owner.path.contains("/definition:"))
                    localHistoryVariables.getOrPut(owner.path) { mutableSetOf() }.add(variable)
            }
            expression(expr.value, scope, flow).with(Qualifier.SERIES)
        }
        is PineExpr.Call -> call(expr, scope, flow, resultUsed)
    }

    private fun requireIntrabarType(kind: String, line: Int) {
        val supported = if (kind.substringBefore('<') in setOf("array", "matrix", "map")) {
            pineIntrabarCollectionType(kind, userTypes)
        } else {
            kind in pineIntrabarScalarTypes || kind == "unknown" || kind in userTypes ||
                kind in pineIntrabarReferenceTypes || enumValues.values.any { it.typeName == kind }
        }
        if (!supported) report("varip 类型 $kind 的集合元素或对象字段包含不允许盘中保留的类型", line)
    }

    private fun name(path: String, scope: Scope, line: Int): ValueType {
        scope.find(path)?.let { return it.type }
        if (path in pineDrawingEnumerations) return type("array<${path.substringBefore('.')}>")
        enumValues[path]?.let { return type(it.typeName) }
        if ('.' in path && path !in pineMarketNames && path !in pineConstants) {
            val parts = path.split('.')
            val root = scope.find(parts.first())
            if (root != null) {
                return parts.drop(1).fold(root.type) { value, member -> field(value, member, line) }
            }
        }
        if (path == "na") return type("na")
        if (path in pineSeriesBooleanMarkets) return type("bool", Qualifier.SERIES)
        if (path in pineSimpleBooleanMarkets) return type("bool", Qualifier.SIMPLE)
        if (path in pineChartViewportNames) return type("int", Qualifier.INPUT)
        if (path == "aggressor_side") return type("int", Qualifier.SERIES)
        if (path == "aggressor.buy" || path == "aggressor.sell") return type("int", Qualifier.CONST)
        pineMetadataNumbers[path]?.let { return type(it.kind, it.qualifier) }
        if (path in setOf("session.regular", "session.extended") || path.startsWith("currency.") ||
            path.substringBefore('.') in setOf("earnings", "dividends", "splits"))
            return type("string", Qualifier.CONST)
        if (path in pineSimpleStringMarkets) return type("string", Qualifier.SIMPLE)
        if (path in setOf("syminfo.minmove", "syminfo.pricescale", "syminfo.expiration_date")) return type("int", Qualifier.SIMPLE)
        if (path in setOf("syminfo.pointvalue", "syminfo.mincontract")) return type("float", Qualifier.SIMPLE)
        if (path.startsWith("dayofweek.")) return type("int")
        if (path in pineDateFields) return type("int", Qualifier.SERIES)
        if (path in setOf("timeframe.multiplier", "bar_index", "last_bar_index", "last_bar_time", "time", "time_close", "time_tradingday", "timenow", "year")) return type("int", if (path == "timeframe.multiplier") Qualifier.SIMPLE else Qualifier.SERIES)
        if (path in setOf("chart.bg_color", "chart.fg_color")) return type("color", Qualifier.INPUT)
        if (path.startsWith("color.")) return type("color")
        if (path.startsWith("display.")) return type("display")
        if (path.startsWith("scale.")) return type("scale_type")
        if (path.startsWith("text.format_")) return type("text_format")
        if (path.startsWith("runtime.calculation.mode.") || path.startsWith("position.") || path.startsWith("text.") || path.startsWith("size.") || path.startsWith("settlement_as_close.") ||
            path.startsWith("adjustment.") || path.startsWith("backadjustment.") ||
            path.startsWith("line.style_") || path.startsWith("label.style_") || path.startsWith("font.family_") ||
            path.startsWith("alert.freq_")) return type("string")
        if (path.startsWith("barmerge.") || path.startsWith("order.") || path.startsWith("format.") || path.startsWith("display.") || path.startsWith("extend.") ||
            path.startsWith("xloc.") || path.startsWith("yloc.") || path.startsWith("location.") || path.startsWith("shape.") ||
            path.startsWith("plot.style_") || path.startsWith("plot.linestyle_") ||
            path.startsWith("hline.style_")) return type("enum")
        if (path.startsWith("math.")) return type("float")
        if (path == "syminfo.mintick") return type("float", Qualifier.SIMPLE)
        return type("float", Qualifier.SERIES)
    }

    private fun field(receiver: ValueType, name: String, line: Int): ValueType {
        val fields = userTypes[receiver.kind]?.fields ?: pineChartPointFields.takeIf { receiver.kind == "chart.point" }
        val member = fields?.firstOrNull { it.name == name }
        if (member == null && receiver.kind != "unknown") report("类型 ${receiver.kind} 没有字段 $name", line)
        return type(member?.type ?: "unknown", Qualifier.SERIES)
    }

    private fun analyzeFunction(fn: PineStmt.Function, scope: Scope, flow: Qualification, resultUsed: Boolean, line: Int): ValueType {
        val error = when {
            fn.line in activeFunctions -> "Pine v6 不允许递归函数或方法"
            activeFunctions.size >= 64 -> "函数与方法的调用嵌套超过限制"
            else -> null
        }
        if (error != null) {
            report(error, line)
            return type("unknown", flow)
        }
        activeFunctions.add(fn.line)
        if (fn.exported) activeLibraryExports++
        return try {
            val result = analyze(fn.body, scope, flow, resultUsed)
            // A caller cannot weaken a separately typed parameter by consuming its return value.
            fun closeParameters(value: ValueType): ValueType {
                val qualification = inferred(value.qualification)
                val fixed = if (qualification.implicitSeries.any { it in fn.parameters })
                    Qualification(Qualifier.SERIES) else qualification
                return value.copy(qualification = fixed, items = value.items.map(::closeParameters))
            }
            val produced = closeParameters(result)
            if (fn.exported) {
                fun requirePublic(value: ValueType) {
                    requirePublicLibraryType(value.kind, fn.line)
                    value.items.forEach(::requirePublic)
                }
                requirePublic(produced)
                produced.with(Qualifier.SIMPLE)
            } else produced
        } finally {
            if (fn.exported) activeLibraryExports--
            activeFunctions.remove(fn.line)
        }
    }

    private fun requirePublicLibraryType(kind: String, line: Int) {
        if (!checking || program.libraryPrivateTypes.isEmpty()) return
        val types = if ('<' in kind) kind.substringAfter('<').substringBeforeLast('>').split(',') else listOf(kind)
        val hidden = types.firstOrNull { it in program.libraryPrivateTypes } ?: return
        report("库须先导出类型 ${hidden.substringAfter(':')}，才能将其公开", line)
    }

    private fun dependsOnExportedParameter(expression: PineExpr, scope: Scope): Boolean {
        val seen = mutableSetOf<String>()
        fun visit(value: PineExpr, context: Scope): Boolean = pineSecurityReferencesLocal(value) { name ->
            val variable = context.find(name)
            variable != null && (variable.exportedParameter || seen.add(variable.key) &&
                variable.source?.let { visit(it.expression, it.scope) } == true)
        }
        return visit(expression, scope)
    }

    /** Bind immutable locals and parameters to the expressions that created them. */
    private fun captureSecurity(value: PineExpr, scope: Scope): PineSecurityCapturePlan {
        val seen = mutableSetOf<Pair<String, String>>()
        val parents = linkedMapOf<String, String>()
        val captures = mutableListOf<PineSecurityCapture>()
        var unsupported = false
        fun register(context: Scope) {
            val parent = context.parent ?: return
            register(parent)
            parents[context.path] = parent.path
        }
        fun visit(expr: PineExpr, context: Scope) {
            unsupported = pineSecurityReferencesLocal(expr) { name ->
                val owner = context.owner(name)
                if (owner != null && owner.parent != null && seen.add(owner.path to name)) {
                    val variable = owner.variables.getValue(name)
                    val source = variable.source
                    if (source == null) unsupported = true else {
                        visit(source.expression, source.scope)
                        register(owner); register(source.scope)
                        captures += PineSecurityCapture(name, owner.path, source.expression, source.scope.path,
                            source.scope.localNames(), variable.type.kind == "bool")
                    }
                }
                false
            } || unsupported
        }
        visit(value, scope)
        register(scope)
        return PineSecurityCapturePlan(captures, parents, scope.localNames(), unsupported)
    }

    private fun tryBind(call: PineExpr.Call, signature: PineSignature): List<String>? =
        try { bindPineArguments(call, signature) } catch (_: PineException) { null }

    private data class FunctionMatch(
        val resolved: PineResolvedCall,
        val generic: Int,
        val promotions: Int,
        val qualifierDistance: Int,
        val rejected: List<Pair<PineParameter, ValueType>>,
    )

    private fun selectOverload(call: PineExpr.Call, candidates: List<PineStmt.Function>, values: List<ValueType>): PineResolvedCall? {
        val matches = candidates.mapNotNull { fn ->
            val signature = PineSignature(fn.parameters.count { it.default == null }, fn.parameters.map { it.name })
            val names = tryBind(call, signature) ?: return@mapNotNull null
            val actual = names.zip(values).toMap()
            var promotions = 0
            var generic = 0
            var qualifierDistance = 0
            val rejected = mutableListOf<Pair<PineParameter, ValueType>>()
            for (parameter in fn.parameters) {
                val value = actual[parameter.name] ?: continue
                val expected = parameter.type
                if (expected != null && !accepts(expected, value, parameter.line)) return@mapNotNull null
                val limit = parameterLimit(parameter)
                if (!supportsQualifier(value, limit)) rejected += parameter to value
                if (expected == null) generic++ else if (expected != value.kind) promotions++
                if (expected != null) qualifierDistance += maxOf(0, limit.ordinal - value.qualifier.ordinal)
            }
            FunctionMatch(PineResolvedCall(fn.name, names, fn), generic, promotions, qualifierDistance, rejected)
        }
        val compatible = matches.filter { it.rejected.isEmpty() }
        if (compatible.isEmpty()) {
            if (matches.size == 1) matches.single().rejected.firstOrNull()?.let { (parameter, value) ->
                requireQualifier(value, parameterLimit(parameter), call.line, "${call.name} 的参数 ${parameter.name}")
            }
            return null
        }
        val priority = compareBy<FunctionMatch>({ it.generic }, { it.promotions }, { it.qualifierDistance })
        val first = compatible.minWith(priority)
        if (compatible.count { priority.compare(it, first) == 0 } == 1) return first.resolved
        if (values.none { it.kind == "unknown" }) report("存在多个匹配的重载 ${first.resolved.name}", call.line)
        return null
    }

    private fun resolveMethod(call: PineExpr.Call, values: List<ValueType>): PineResolvedCall? {
        val receiver = values.first()
        if (receiver.kind == "unknown") return null // Bound when an enclosing generic function is instantiated.
        val method = call.name.substringAfterLast('.')
        val imported = program.libraryImports[call.library].orEmpty()
        val visible = methods[method].orEmpty().filter { it.library == call.library || it.exported && it.library in imported }
        selectOverload(call, visible, values)?.let { return it }
        val namespace = receiver.kind.substringBefore('<')
        val name = "$namespace.$method"
        val signature = pineBuiltinMethodSignature(namespace, name, userCopy = method == "copy" && namespace in userTypes)
        if (signature != null) {
            val arguments = tryBind(call.copy(name = name), signature)
            if (arguments != null) return PineResolvedCall(name, arguments)
        }
        report("${receiver.kind} 没有匹配的方法 $method", call.line)
        return null
    }

    private fun call(source: PineExpr.Call, scope: Scope, flow: Qualification, resultUsed: Boolean = true): ValueType {
        val values = source.arguments.map { expression(it.value, scope, flow) }
        val result = classifyCall(source, scope, flow, resultUsed, values)
        if (checking && observeCallType != null && !scope.path.contains("/definition:")) {
            fun ValueType.describe(origin: PineExpr? = null): String {
                if (items.isNotEmpty()) return items.joinToString(", ", "[", "]") { it.describe() }
                val constant = (origin as? PineExpr.Name)?.path
                val observedKind = when {
                    kind == "enum" && constant?.substringBefore('.') in setOf("xloc", "yloc", "extend", "format", "location", "shape") -> "string"
                    enumValues.values.any { it.typeName == kind } -> "enum"
                    else -> kind
                }
                return "${qualifier.name.lowercase()} $observedKind"
            }
            val resolved = callBindings["${scope.path}:${source.id}"]
            observeCallType(PineCallType(source.id, source.line, resolved?.name ?: source.name, source.isMethod,
                values.mapIndexed { i, actual -> actual.describe(source.arguments[i].value) }, result.describe()))
        }
        return result
    }

    private fun classifyCall(
        source: PineExpr.Call, scope: Scope, flow: Qualification, resultUsed: Boolean, values: List<ValueType>,
    ): ValueType {
        val candidates = functionCandidates[source.id]
        val resolved = when {
            source.isMethod -> resolveMethod(source, values) ?: return type("unknown", Qualifier.SERIES)
            candidates != null -> selectOverload(source, candidates, values) ?: run {
                if (values.none { it.kind == "unknown" } || !scope.path.contains("/definition:"))
                    report("函数 ${source.name} 没有匹配的参数签名", source.line)
                return type("unknown", Qualifier.SERIES)
            }
            else -> null
        }
        if (checking && resolved != null) callBindings["${scope.path}:${source.id}"] = resolved
        val call = if (resolved == null) source else source.copy(name = resolved.name)
        var names = resolved?.arguments ?: boundArguments[call.id].orEmpty()
        val points = pinePointDrawingSignatures[call.name]
        if (points != null && !call.isMethod && call.arguments.firstOrNull()?.name == null && values.firstOrNull()?.kind == "chart.point") {
            names = bindPineArguments(call, points)
            if (checking) callBindings["${scope.path}:${source.id}"] = PineResolvedCall(call.name, names)
        }
        if (call.name in pineTimeFunctions) {
            val alternate = when {
                call.arguments.getOrNull(1)?.let { it.name == null && values[1].kind == "int" } == true ->
                    pineTimeOffsetSignature
                call.arguments.getOrNull(2)?.let { it.name == null && values[2].kind == "int" } == true ->
                    pineTimeSessionOffsetSignature
                else -> null
            }
            if (alternate != null) {
                names = bindPineArguments(call, alternate)
                if (checking) callBindings["${scope.path}:${source.id}"] = PineResolvedCall(call.name, names)
            }
        }
        val builtinOverloads = when (call.name) {
            "timestamp" -> pineTimestampSignatures
            "fill" -> pineFillSignatures
            else -> null
        }
        if (builtinOverloads != null) {
            val typed = builtinOverloads.asSequence().mapNotNull { tryBind(call, it) }
                .firstOrNull { parameters ->
                    parameters.zip(values).all { (parameter, actual) ->
                        if (call.name == "timestamp") accepts(if (parameter in pineTimestampFields) "int" else "string", actual, call.line)
                        else pineBuiltinArgumentContract(call.name, parameter)?.let { acceptsBuiltin(actual, it, call.line) } == true
                    }
                }
            if (typed != null) {
                names = typed
                if (checking) callBindings["${scope.path}:${source.id}"] = PineResolvedCall(call.name, names)
            }
        }
        val args = names.zip(values).toMap()
        fun arg(name: String) = args[name] ?: type("unknown")
        fun numeric(name: String) { args[name]?.let { requireNumeric(it, call.line, "${call.name} 的 $name") } }
        fun integer(name: String, limit: Qualifier? = null) { args[name]?.let { requireType(it, "int", call.line, "${call.name} 的 $name"); if (limit != null) requireQualifier(it, limit, call.line, "${call.name} 的 $name") } }
        val q = qualificationOf(args.values)
        if (!dynamicRequests && scope.insideStructure && call.name.startsWith("request."))
            report("dynamic_requests=false 时，条件和循环作用域不能调用行情请求", call.line)
        val reachable = checking && "/definition:" !in scope.path
        if (reachable) {
            // Ordinary builtins usually use boundArguments directly. Keep these
            // sites visible to the chart's history-resume eligibility check too.
            if (resolved == null && pineRequiresFreshHistory(call.name, names))
                callBindings["${scope.path}:${source.id}"] = PineResolvedCall(call.name, names)
            if (call.name == "matrix.row") usesMatrixRows = true
            if (drawingLine == null && call.name in pineDrawingConstructors) drawingLine = call.line
        }
        if (call.name == "request.footprint") {
            if (reachable) usesFootprint = true
            integer("ticks_per_row", Qualifier.SIMPLE)
            for (name in listOf("va_percent", "imbalance_percent")) {
                numeric(name)
                args[name]?.let { requireQualifier(it, Qualifier.SIMPLE, call.line, name) }
            }
            return type("footprint")
        }
        if (call.name in pineFootprintSignatures) {
            requireType(arg("id"), call.name.substringBefore('.'), call.line, "footprint 的 id")
            numeric("price")
            return when (call.name.substringAfter('.')) {
                "rows" -> type("array<volume_row>")
                "poc", "vah", "val", "get_row_by_price" -> type("volume_row")
                "has_buy_imbalance", "has_sell_imbalance" -> type("bool", Qualifier.SERIES)
                else -> type("float", Qualifier.SERIES)
            }
        }
        if (resolved == null && call.name == "indicator") {
            args.forEach { (name, value) -> requireQualifier(value, Qualifier.CONST, call.line, "indicator 的 $name") }
            for (name in listOf("title", "shorttitle", "timeframe")) args[name]?.let { requireType(it, "string", call.line, "indicator 的 $name") }
            for (name in listOf("overlay", "timeframe_gaps", "explicit_plot_zorder", "behind_chart", "dynamic_requests"))
                args[name]?.let { requireType(it, "bool", call.line, "indicator 的 $name") }
            integer("precision"); integer("max_bars_back"); integer("max_lines_count"); integer("max_labels_count"); integer("max_boxes_count")
            integer("max_polylines_count"); integer("calc_bars_count")
            return type("void")
        }
        if (call.name in pineFinancialRequests) {
            requireBuiltinArguments(call.name, args, call.line)
            if (!dynamicRequests) for ((name, value) in args)
                requireQualifier(value, Qualifier.SIMPLE, call.line, "${call.name} 的 $name")
            if (reachable) {
                val site = "${scope.path}:${call.id}"
                securityTypes[site] = PineSecurityType.Value("float")
                if (!dynamicRequests && scope.parent != null)
                    staticRequestCaptures[site] = captureSecurity(call, scope)
            }
            return type("float", Qualifier.SERIES)
        }
        if (call.name in pineRequestSignatures) {
            requireBuiltinArguments(call.name, args, call.line)
            if (reachable && "calc_bars_count" in args) usesRequestBarLimit = true
            requireType(arg("symbol"), "string", call.line, "${call.name} 的 symbol")
            if (call.name == "request.seed") {
                requireType(arg("source"), "string", call.line, "request.seed 的 source")
                args["ignore_invalid_symbol"]?.let { requireQualifier(it, Qualifier.INPUT, call.line, "ignore_invalid_symbol") }
            } else requireType(arg("timeframe"), "string", call.line, "${call.name} 的 timeframe")
            for (name in listOf("gaps", "lookahead")) args[name]?.let { requireType(it, "enum", call.line, "request.security 的 $name") }
            args["ignore_invalid_timeframe"]?.let { requireType(it, "bool", call.line, "ignore_invalid_timeframe") }
            args["ignore_invalid_symbol"]?.let { requireType(it, "bool", call.line, "ignore_invalid_symbol") }
            if (!dynamicRequests) for ((name, value) in args) {
                if (name != "expression") requireQualifier(value, Qualifier.SIMPLE, call.line, "${call.name} 的 $name")
            }
            integer("calc_bars_count", Qualifier.SIMPLE)
            val value = arg("expression")
            val checkedTypes = mutableSetOf<String>()
            fun portable(kind: String, allowCollection: Boolean): Boolean = when {
                kind in pineIntrabarScalarTypes || kind == "unknown" || kind == "na" || kind == "chart.point" -> true
                kind in userTypes -> !checkedTypes.add(kind) || userTypes.getValue(kind).fields.all { portable(it.type, true) }
                allowCollection && kind.substringBefore('<') in setOf("array", "matrix", "map") -> {
                    val element = kind.substringAfter('<', "").removeSuffix(">").substringAfter(',')
                    portable(element, false)
                }
                else -> enumValues.values.any { it.typeName == kind }
            }
            fun portableResult(t: ValueType): Boolean = if (t.kind == "tuple") t.items.all(::portableResult)
                else portable(t.kind, call.name == "request.security")
            if (!portableResult(value)) report("跨周期表达式包含当前无法传输的对象或集合", call.line)
            if (checking) {
                val site = "${scope.path}:${call.id}"
                val expression = call.arguments[names.indexOf("expression")].value
                if (activeLibraryExports > 0 && dependsOnExportedParameter(expression, scope))
                    report("库导出函数的跨周期表达式不能依赖它的参数", call.line)
                // Validate every definition, but reserve target caches only for executable sites.
                if (reachable) securityTypes[site] = resultType(value)
                if (reachable && scope.parent != null) {
                    securityCaptures[site] = captureSecurity(expression, scope)
                    if (!dynamicRequests) staticRequestCaptures[site] = captureSecurity(call, scope)
                }
            }
            if (call.name == "request.security_lower_tf") {
                fun lowerType(t: ValueType): ValueType = if (t.kind == "tuple")
                    ValueType("tuple", Qualifier.SERIES, t.items.map(::lowerType))
                else type("array<${t.kind.takeUnless { it == "unknown" || it == "na" } ?: "float"}>", Qualifier.SERIES)
                return lowerType(value)
            }
            return value.with(Qualifier.SERIES)
        }
        resolved?.function?.let { fn ->
            if (++calls > 4096) { report("函数调用类型推断超过限制", call.line); return type("unknown", q) }
            val local = Scope(scope.global(), scope.global(), "${scope.path}/call:${call.id}", scope.insideStructure)
            for (parameter in fn.parameters) {
                val argument = call.arguments.getOrNull(names.indexOf(parameter.name))?.value
                val argumentScope = if (argument == null) scope.global() else scope
                val actual = args[parameter.name]
                    ?: parameter.default?.let { expression(it, argumentScope, Qualification()) } ?: type("unknown")
                parameter.type?.let { requireType(actual, it, parameter.line, "参数 ${parameter.name}") }
                val limit = parameterLimit(parameter)
                requireQualifier(actual, limit, call.line, "${call.name} 的参数 ${parameter.name}")
                val expression = argument ?: parameter.default
                local.variables[parameter.name] = TypeVariable(parameter.name, "${local.path}:${parameter.name}",
                    parameterType(parameter, actual), limit, true,
                    source = expression?.let { ValueSource(it, argumentScope) }, exportedParameter = fn.exported)
            }
            val result = analyzeFunction(fn, local, flow, resultUsed, call.line)
            if (checking && result.kind == "bool") booleanCalls.add("${scope.path}:${call.id}")
            return result
        }
        requireBuiltinArguments(call.name, args, call.line)
        userTypes[call.name.substringBeforeLast('.', "")]?.let { definition ->
            if (reachable && definition.intrabarFields.isNotEmpty()) usesIntrabarContext = true
            when (call.name.substringAfterLast('.')) {
                "new" -> {
                    definition.fields.forEach { field ->
                        val provided = args[field.name]
                        if (provided != null) requireType(provided, field.type, call.line, "字段 ${field.name}")
                        else (field.default as? PineExpr.Name)?.let { observeContext(it.path) }
                    }
                    return type(definition.name)
                }
                "copy" -> { requireType(arg("id"), definition.name, call.line, "对象复制"); return type(definition.name) }
            }
        }
        if (call.name == "array.from") {
            var item: ValueType? = null
            for (value in args.values) item = item?.let { merged(it, value, call.line) } ?: value
            val element = item?.kind ?: "unknown"
            if (element in setOf("na", "void", "tuple")) report("无法推断 array.from 的元素类型", call.line)
            else if (element != "unknown") requireCollectionType("array<$element>", call.line)
            if (element != "unknown" && checking) arrayTypes["${scope.path}:${call.id}"] = element
            return type("array<$element>")
        }
        if (call.name == "str.split") {
            requireType(arg("string"), "string", call.line, "str.split 的 string")
            requireType(arg("separator"), "string", call.line, "str.split 的 separator")
            return type("array<string>")
        }
        if (call.name.startsWith("array.new<")) {
            integer("size"); val element = call.name.substringAfter('<').substringBefore('>')
            requireCollectionType("array<$element>", call.line)
            args["initial_value"]?.let { requireType(it, element, call.line, "数组初值") }
            return type("array<$element>")
        }
        if (call.name.startsWith("map.new<")) {
            val kind = call.name.removePrefix("map.new").let { "map$it" }
            requireCollectionType(kind, call.line)
            return type(kind)
        }
        if (call.name.startsWith("matrix.new<")) {
            integer("rows"); integer("columns")
            val element = call.name.substringAfter('<').substringBefore('>')
            requireCollectionType("matrix<$element>", call.line)
            args["initial_value"]?.let { requireType(it, element, call.line, "矩阵初值") }
            return type("matrix<$element>")
        }
        val collection = arg("id")
        if (call.name.startsWith("map.")) {
            if (!collection.kind.startsWith("map<")) {
                if (collection.kind != "unknown") report("${call.name} 的 id 需要映射，实际为 ${collection.kind}", call.line)
                return type("unknown", Qualifier.SERIES)
            }
            val types = collection.kind.substringAfter('<').substringBefore('>').split(',')
            val key = types.getOrElse(0) { "unknown" }; val value = types.getOrElse(1) { "unknown" }
            val operation = call.name.substringAfter('.')
            if (operation !in setOf("put", "put_all", "get", "remove", "contains", "size", "clear", "copy", "keys", "values"))
                report("不支持映射方法 $operation", call.line)
            (args["key"] ?: args["index"])?.let { requireType(it, key, call.line, "映射键") }
            if (operation == "put") args["value"]?.let { requireType(it, value, call.line, "映射值") }
            if (operation == "put_all") requireType(arg("id2"), collection.kind, call.line, "map.put_all 的 id2")
            return when (operation) {
                "get", "put", "remove" -> type(value, Qualifier.SERIES)
                "contains" -> type("bool", Qualifier.SERIES)
                "size" -> type("int", Qualifier.SERIES)
                "keys" -> type("array<$key>")
                "values" -> type("array<$value>")
                "copy" -> collection
                else -> type("void")
            }
        }
        if (call.name.startsWith("matrix.")) {
            if (!collection.kind.startsWith("matrix<")) {
                if (collection.kind != "unknown") report("${call.name} 的 id 需要矩阵，实际为 ${collection.kind}", call.line)
                return type("unknown", Qualifier.SERIES)
            }
            val element = collection.kind.substringAfter('<').substringBefore('>')
            val operation = call.name.substringAfter('.')
            if ("matrix.$operation" !in pineCollectionSignatures)
                report("不支持矩阵方法 $operation", call.line)
            for (name in listOf("row", "index", "column", "rows", "columns", "from_row", "to_row", "from_column", "to_column",
                "row1", "row2", "column1", "column2", "power")) integer(name)
            if (operation in setOf("get", "set") && "column" !in args) report("矩阵操作需要 column", call.line)
            args["value"]?.let { requireType(it, element, call.line, "矩阵元素") }
            args["array_id"]?.let { requireType(it, "array<$element>", call.line, "矩阵新增行或列") }
            if (operation == "concat" || operation == "kron") requireType(arg("id2"), collection.kind, call.line, "id2")
            if (operation == "sort") {
                if (element !in setOf("int", "float", "string", "unknown") && element !in userTypes)
                    report("${call.name} 需要数值、文本或自定义对象矩阵", call.line)
                args["sort_field"]?.let {
                    if (it.kind !in setOf("unknown", "int", "string")) report("参数 sort_field 需要 int 或 string", call.line)
                    if (element !in userTypes && element != "unknown") report("参数 sort_field 需要自定义对象矩阵", call.line)
                }
            }
            if ((operation in pineMatrixNumerical || operation in pineMatrixPredicates && operation != "is_square" ||
                operation in pineMatrixStatistics || operation == "kron") && element !in setOf("int", "float", "unknown"))
                report("${call.name} 需要数值矩阵", call.line)
            if (call.name in pineMatrixArithmetic || operation == "trace") {
                if (element != "int" && element != "float") report("${call.name} 需要数值矩阵", call.line)
                if (operation == "trace") return type(element, Qualifier.SERIES)
                val operand = arg("id2")
                if (operation == "mult" && operand.kind == "array<$element>") return type("array<$element>")
                if (operand.kind != collection.kind) requireType(operand, element, call.line, "矩阵运算的右操作数")
                return collection
            }
            return when (operation) {
                "get" -> type(element, Qualifier.SERIES)
                "rows", "columns", "elements_count", "rank" -> type("int", Qualifier.SERIES)
                "row", "col", "remove_row", "remove_col", "eigenvalues" -> type("array<$element>")
                "copy", "transpose", "concat", "submatrix", "kron", "inv", "pinv", "pow", "eigenvectors" -> collection
                "det", in pineMatrixStatistics -> type(element, Qualifier.SERIES)
                in pineMatrixPredicates -> type("bool", Qualifier.SERIES)
                else -> type("void")
            }
        }
        if (call.name.startsWith("array.")) {
            val arr = arg("id"); val element = if (arr.kind.startsWith("array<")) arr.kind.substringAfter('<').substringBefore('>') else "unknown"
            if (!arr.kind.startsWith("array<") && arr.kind != "unknown")
                report("${call.name} 的 id 需要数组类型，实际为 ${arr.kind}", call.line)
            if ("column" in args) report("数组操作参数过多，不接受 column", call.line)
            for (n in listOf("index", "index_from", "index_to", "nth")) integer(n)
            numeric("percentage")
            if (call.name in setOf("array.push", "array.unshift", "array.insert", "array.set", "array.fill", "array.indexof", "array.lastindexof", "array.includes"))
                args["value"]?.let { if (element != "unknown") requireType(it, element, call.line, "数组元素") }
            if (call.name == "array.concat") args["array_id"]?.let { requireType(it, arr.kind, call.line, "待拼接数组") }
            if ((call.name in pineArrayStatistics || call.name == "array.covariance") &&
                element !in setOf("int", "float", "unknown")) report("${call.name} 需要数值数组", call.line)
            if (call.name in setOf("array.every", "array.some"))
                requireType(arr, "array<bool>", call.line, call.name)
            if (call.name in setOf("array.sort", "array.sort_indices") && element !in setOf("int", "float", "string", "unknown") && element !in userTypes)
                report("${call.name} 需要数值、文本或自定义对象数组", call.line)
            if (call.name in pineArraySearches) {
                if (element !in setOf("int", "float", "unknown") && element !in userTypes)
                    report("${call.name} 需要数值或自定义对象数组", call.line)
                numeric("val")
            }
            args["sort_field"]?.let {
                if (it.kind !in setOf("unknown", "int", "string")) report("参数 sort_field 需要 int 或 string", call.line)
                if (element !in userTypes && element != "unknown") report("参数 sort_field 需要自定义对象数组", call.line)
            }
            if (call.name == "array.covariance" && arg("id2").kind !in setOf("array<int>", "array<float>", "unknown"))
                report("参数 id2 需要数值数组", call.line)
            args["biased"]?.let { requireType(it, "bool", call.line, "biased") }
            return when (call.name) {
                "array.size", "array.indexof", "array.lastindexof", in pineArraySearches -> type("int", Qualifier.SERIES)
                "array.includes", "array.every", "array.some" -> type("bool", Qualifier.SERIES)
                "array.get", "array.remove", "array.shift", "array.pop", "array.first", "array.last" -> type(element, Qualifier.SERIES)
                "array.copy", "array.concat", "array.slice", "array.abs", "array.standardize" -> arr
                "array.sort_indices" -> type("array<int>")
                "array.join" -> type("string", Qualifier.SERIES)
                "array.covariance" -> type("float", Qualifier.SERIES)
                in pineArrayStatistics -> type(element, Qualifier.SERIES)
                else -> type("void")
            }
        }
        if (call.name.startsWith("input")) {
            val kind = when (call.name) { "input.int", "input.time" -> "int"; "input.float", "input.source", "input.price" -> "float"; "input.bool" -> "bool"; "input.color" -> "color"; "input.string", "input.text_area", "input.timeframe", "input.session", "input.symbol" -> "string"; else -> arg("defval").kind }
            if (call.name == "input.enum" && kind != "unknown" && enumValues.values.none { it.typeName == kind })
                report("input.enum 需要枚举类型的默认值", call.line)
            val sourceInput = call.name == "input.source" || call.name == "input" && arg("defval").qualifier == Qualifier.SERIES
            args["defval"]?.let { if (kind != "unknown") requireType(it, kind, call.line, "输入默认值"); if (!sourceInput) requireQualifier(it, Qualifier.CONST, call.line, "输入默认值") }
            if (call.name == "input.time" || call.name == "input.price") {
                for (name in listOf("title", "tooltip", "inline", "group")) args[name]?.let {
                    requireType(it, "string", call.line, name)
                    requireQualifier(it, Qualifier.CONST, call.line, name)
                }
                args["confirm"]?.let { requireType(it, "bool", call.line, "confirm"); requireQualifier(it, Qualifier.CONST, call.line, "confirm") }
                args["active"]?.let { requireType(it, "bool", call.line, "active"); requireQualifier(it, Qualifier.INPUT, call.line, "active") }
                args["display"]?.let { requireType(it, "display", call.line, "display"); requireQualifier(it, Qualifier.CONST, call.line, "display") }
            }
            return type(kind, if (sourceInput) Qualifier.SERIES else Qualifier.INPUT)
        }
        if (call.name == "syminfo.prefix" || call.name == "syminfo.ticker") {
            requireType(arg("symbol"), "string", call.line, "symbol")
            return type("string", q.with(Qualifier.SIMPLE))
        }
        if (call.name == "string" || call.name == "table") {
            requireType(arg("x"), call.name, call.line, "x")
            return type(call.name, q)
        }
        if (call.name in pineTickerFunctions) {
            for ((name, value) in args) {
                when (name) {
                    "request_wicks" -> requireType(value, "bool", call.line, name)
                    "number_of_lines" -> integer(name)
                    "reversal" -> if (call.name == "ticker.kagi") numeric(name) else integer(name)
                    "param" -> numeric(name)
                    else -> requireType(value, "string", call.line, name)
                }
                if (name == "backadjustment" || name == "settlement_as_close") requireQualifier(value, Qualifier.SIMPLE, call.line, name)
            }
            // The three-argument Kagi overload accepts a series style even with a simple result.
            val result = if (call.name == "ticker.kagi" && "style" in args) qualificationOf(listOf(arg("symbol"), arg("param"))) else q
            return type("string", result.with(Qualifier.SIMPLE))
        }
        if (call.name == "ta.pivot_point_levels") {
            requireType(arg("type"), "string", call.line, "type")
            requireType(arg("anchor"), "bool", call.line, "anchor")
            args["developing"]?.let { requireType(it, "bool", call.line, "developing") }
            return type("array<float>")
        }
        if (call.name.startsWith("ta.") || call.name == "math.sum") {
            if (call.name in pineExtremeFunctions && "length" !in args) integer("source")
            for (name in listOf("source", "source1", "source2", "series", "mult", "factor", "high", "low",
                    "stdev_mult", "start", "inc", "max", "leftbars", "rightbars")) {
                if (!(name == "source" && (call.name == "ta.valuewhen" || call.name == "ta.change" && arg(name).kind == "bool"))) numeric(name)
            }
            for (name in listOf("length", "diLength", "adxSmoothing", "fastlen", "slowlen", "siglen", "atrPeriod", "occurrence")) {
                val limit = if (call.name in pineSimpleTaLengths || name == "occurrence") Qualifier.SIMPLE else null
                integer(name, limit)
            }
            val simpleParameters = when (call.name) {
                "ta.bb", "ta.bbw", "ta.kc", "ta.kcw" -> listOf("mult", "useTrueRange")
                "ta.sar" -> listOf("start", "inc", "max")
                "ta.tr" -> listOf("handle_na")
                else -> emptyList()
            }
            for (name in simpleParameters) args[name]?.let { requireQualifier(it, Qualifier.SIMPLE, call.line, name) }
            for (name in listOf("biased", "handle_na", "useTrueRange")) args[name]?.let { requireType(it, "bool", call.line, name) }
            if (call.name == "ta.linreg") integer("offset", Qualifier.SIMPLE)
            if (call.name == "ta.alma") {
                for (parameter in listOf("offset", "sigma")) {
                    numeric(parameter)
                    requireQualifier(arg(parameter), Qualifier.SIMPLE, call.line, "参数 $parameter")
                }
                args["floor"]?.let {
                    requireType(it, "bool", call.line, "floor")
                    requireQualifier(it, Qualifier.SIMPLE, call.line, "floor")
                }
            }
            if (call.name in pinePercentileFunctions) {
                numeric("percentage")
                requireQualifier(arg("percentage"), Qualifier.SIMPLE, call.line, "percentage")
            }
            if (call.name == "ta.tsi") {
                integer("short_length", Qualifier.SIMPLE)
                integer("long_length", Qualifier.SIMPLE)
            }
            args["condition"]?.let { requireType(it, "bool", call.line, "${call.name} 条件") }
            args["anchor"]?.let { requireType(it, "bool", call.line, "${call.name} 的 anchor") }
            if (call.name == "ta.valuewhen" && arg("source").kind !in setOf("int", "float", "bool", "color", "unknown"))
                report("ta.valuewhen 的 source 需要数值、布尔值或颜色", call.line)
            if (checking && !scope.path.contains("/definition:")) {
                val windowArguments = when (call.name) {
                    "ta.pivothigh", "ta.pivotlow" -> listOf("leftbars", "rightbars")
                    "ta.dmi" -> listOf("diLength", "adxSmoothing")
                    "ta.supertrend" -> listOf("atrPeriod")
                    "ta.change" -> if ("length" in args) listOf("length") else emptyList()
                    in pineExtremeFunctions -> listOf(if ("length" in args) "length" else "source")
                    else -> listOf("length")
                }
                val fixedWindow = windowArguments.all {
                    args[it]?.let { value -> value.kind != "unknown" && value.qualifier <= Qualifier.SIMPLE } == true
                }
                if (fixedWindow)
                    taCalls["${scope.path}:${call.id}"] = PineTaCallOptions(fixedWindow)
            }
            val result = when (call.name) {
                "ta.cross", "ta.crossover", "ta.crossunder", "ta.falling", "ta.rising" -> type("bool", Qualifier.SERIES)
                "ta.barssince", "ta.highestbars", "ta.lowestbars" -> type("int", Qualifier.SERIES)
                "ta.change" -> arg("source").with(Qualifier.SERIES)
                "ta.valuewhen" -> arg("source").with(Qualifier.SERIES)
                "ta.bb", "ta.kc", "ta.macd", "ta.dmi" -> ValueType("tuple", Qualifier.SERIES, List(3) { type("float", Qualifier.SERIES) })
                "ta.vwap" -> if ("stdev_mult" in args) ValueType("tuple", Qualifier.SERIES, List(3) { type("float", Qualifier.SERIES) }) else type("float", Qualifier.SERIES)
                "ta.supertrend" -> ValueType("tuple", Qualifier.SERIES, List(2) { type("float", Qualifier.SERIES) })
                in pineIntegerWindowResults -> type(if (arg("source").kind == "int") "int" else "float", Qualifier.SERIES)
                else -> type("float", Qualifier.SERIES)
            }
            return result
        }
        if (call.name == "na") { if (!program.legacyAt(call.line) && arg("x").kind == "bool") report("Pine v6 的 bool 不支持 na()", call.line); return type("bool", q) }
        if (call.name == "nz") {
            if (arg("source").kind == "bool") {
                if (!program.legacyAt(call.line)) report("Pine v6 的 bool 不支持 nz()", call.line)
                else {
                    if (checking) booleanCalls.add("${scope.path}:${call.id}")
                    if (args["replacement"]?.kind !in setOf(null, "bool", "na", "unknown"))
                        report("nz() 的布尔替代值需要 bool 类型", call.line)
                }
            }
            return arg("source").with(q)
        }
        if (call.name == "fixnan") {
            if (arg("source").kind !in setOf("int", "float", "color", "na", "unknown") &&
                !(program.legacyAt(call.line) && arg("source").kind == "bool")) report("fixnan 需要数值或颜色", call.line)
            return arg("source").with(Qualifier.SERIES)
        }
        if (call.name == "max_bars_back") {
            if (call.arguments[names.indexOf("var")].value !is PineExpr.Name)
                report("max_bars_back 的 var 需要序列变量", call.line)
            integer("num", Qualifier.CONST)
            return type("void")
        }
        if (call.name in pineTimeFunctions) {
            for (name in listOf("timeframe", "session", "timezone")) {
                args[name]?.let { requireType(it, "string", call.line, name) }
            }
            integer("bars_back")
            integer("timeframe_bars_back")
            return type("int", Qualifier.SERIES)
        }
        if (call.name in pineDateFields) {
            integer("time")
            args["timezone"]?.let { requireType(it, "string", call.line, "timezone") }
            return type("int", q)
        }
        if (call.name == "timestamp") {
            pineTimestampFields.forEach { integer(it) }
            for (name in listOf("timezone", "dateString")) args[name]?.let { requireType(it, "string", call.line, name) }
            return type("int", if (args.containsKey("dateString")) q else q.with(Qualifier.SIMPLE))
        }
        if (call.name == "timeframe.in_seconds") {
            args["timeframe"]?.let { requireType(it, "string", call.line, "timeframe") }
            return type("int", q.with(Qualifier.SIMPLE))
        }
        if (call.name == "timeframe.from_seconds") {
            integer("seconds")
            return type("string", q)
        }
        if (call.name == "timeframe.change") {
            args["timeframe"]?.let { requireType(it, "string", call.line, "timeframe.change 的 timeframe") }
            return type("bool", Qualifier.SERIES)
        }
        if (call.name.startsWith("request.")) return type("float", Qualifier.SERIES)
        if (call.name == "runtime.error") { requireType(arg("message"), "string", call.line, "runtime.error 的 message"); return type("void") }
        if (call.name in pineLogLevels) {
            val template = if ("formatString" in args) "formatString" else "message"
            requireType(arg(template), "string", call.line, "${call.name} 的 $template")
            for ((name, value) in args) if (name.startsWith("arg") &&
                value.kind !in setOf("int", "float", "bool", "string", "na", "unknown",
                    "array<int>", "array<float>", "array<bool>", "array<string>"))
                report("${call.name} 的格式参数需要数值、布尔、字符串或对应的数组", call.line)
            return type("void")
        }
        if (call.name in setOf("float", "int")) { numeric("x"); return type(call.name, q) }
        if (call.name == "bool") {
            if (arg("x").kind !in setOf("int", "float", "bool", "na", "unknown")) report("bool() 需要数值或布尔值", call.line)
            return type("bool", q)
        }
        if (call.name in setOf("color", "line", "label", "box", "polyline", "linefill")) {
            args["x"]?.let { requireType(it, call.name, call.line, "类型转换") }
            return type(call.name, q)
        }
        if (call.name.startsWith("color.")) {
            args["color"]?.let { requireType(it, "color", call.line, "颜色参数") }
            for (name in listOf("red", "green", "blue", "transp", "value", "bottom_value", "top_value")) numeric(name)
            for (name in listOf("bottom_color", "top_color")) args[name]?.let { requireType(it, "color", call.line, name) }
            return if (call.name in setOf("color.r", "color.g", "color.b", "color.t")) type("float", q) else type("color", q)
        }
        if (call.name == "math.random") {
            numeric("min")
            numeric("max")
            integer("seed")
            return type("float", Qualifier.SERIES)
        }
        if (call.name.startsWith("math.")) {
            args.forEach { (name, value) -> if (name == "precision") requireType(value, "int", call.line, "precision")
                else requireNumeric(value, call.line, "${call.name} 的 $name") }
            val kind = when (call.name) {
                "math.floor", "math.ceil" -> "int"
                "math.round" -> if (args.containsKey("precision")) "float" else "int"
                "math.abs" -> arg("number").kind
                "math.min", "math.max" -> if (args.values.all { it.kind == "int" }) "int" else "float"
                else -> "float"
            }
            return type(kind, if (call.name == "math.round_to_mintick") q.with(Qualifier.SIMPLE) else q)
        }
        if (call.name == "str.format_time") {
            integer("time")
            for (name in listOf("format", "timezone")) args[name]?.let { requireType(it, "string", call.line, name) }
            return type("string", q)
        }
        if (call.name == "str.format") {
            requireType(arg("formatString"), "string", call.line, "str.format 的 formatString")
            return type("string", q.with(Qualifier.SIMPLE))
        }
        if (call.name.startsWith("str.")) {
            for (name in listOf("source", "str", "string", "target", "replacement", "separator", "regex")) args[name]?.let { requireType(it, "string", call.line, "${call.name} 的 $name") }
            for (name in listOf("begin_pos", "end_pos", "occurrence", "repeat")) integer(name)
            return when (call.name) {
            "str.contains", "str.startswith", "str.endswith" -> type("bool", q)
            "str.length", "str.pos" -> type("int", q)
            "str.tonumber" -> type("float", q)
            "str.match" -> type("string", q.with(Qualifier.SIMPLE))
            else -> type("string", q)
            }
        }
        if (call.name in pineTableSignatures) {
            args["table_id"]?.let { requireType(it, "table", call.line, "table_id") }
            integer("column"); integer("row")
            for (name in listOf("columns", "rows", "frame_width", "border_width", "start_column", "start_row", "end_column", "end_row"))
                integer(name)
            numeric("width"); numeric("height")
            for (name in listOf("text", "tooltip", "position", "text_halign", "text_valign", "text_font_family"))
                args[name]?.let { requireType(it, "string", call.line, name) }
            for (name in listOf("bgcolor", "text_color", "frame_color", "border_color"))
                args[name]?.let { requireType(it, "color", call.line, name) }
            args["text_size"]?.let { if (it.kind != "string") requireType(it, "int", call.line, "text_size") }
            args["text_formatting"]?.let { requireType(it, "text_format", call.line, "text_formatting") }
            return type(if (call.name == "table.new") "table" else "void")
        }
        if (call.name == "fill") return type("void")
        if (call.name == "plot") {
            numeric("series"); integer("offset", Qualifier.SIMPLE)
            if (checking && arg("offset").kind == "int") integerPlotOffsets.add("${scope.path}:${call.id}")
            args["linestyle"]?.let { requireType(it, "enum", call.line, "plot 的 linestyle") }
            return type("plot", Qualifier.SERIES)
        }
        if (call.name == "plotcandle" || call.name == "plotbar") {
            for (name in listOf("open", "high", "low", "close")) numeric(name)
            if (call.name == "plotbar") {
                args["color"]?.let { requireType(it, "color", call.line, "color") }
                args["title"]?.let { requireType(it, "string", call.line, "title"); requireQualifier(it, Qualifier.CONST, call.line, "title") }
                args["force_overlay"]?.let { requireType(it, "bool", call.line, "force_overlay"); requireQualifier(it, Qualifier.CONST, call.line, "force_overlay") }
                integer("precision", Qualifier.INPUT)
                integer("show_last", Qualifier.INPUT)
            }
            return type("void")
        }
        if (call.name == "plotarrow") {
            numeric("series")
            integer("offset", Qualifier.SIMPLE)
            for (name in listOf("minheight", "maxheight", "show_last", "precision")) integer(name, Qualifier.INPUT)
            for (name in listOf("colorup", "colordown")) args[name]?.let { requireType(it, "color", call.line, name) }
            args["title"]?.let { requireType(it, "string", call.line, "title"); requireQualifier(it, Qualifier.CONST, call.line, "title") }
            args["force_overlay"]?.let { requireType(it, "bool", call.line, "force_overlay"); requireQualifier(it, Qualifier.CONST, call.line, "force_overlay") }
            return type("void")
        }
        if (call.name == "alertcondition") {
            requireType(arg("condition"), "bool", call.line, "alertcondition 的 condition")
            return type("void")
        }
        if (call.name == "alert") {
            requireType(arg("message"), "string", call.line, "alert 的 message")
            args["freq"]?.let { requireType(it, "string", call.line, "alert 的 freq") }
            return type("void")
        }
        if (call.name == "hline") return type("hline")
        if (call.name in pineChartPointSignatures) {
            integer("time")
            integer("index")
            numeric("price")
            args["id"]?.let { requireType(it, "chart.point", call.line, "复制的坐标") }
            return type("chart.point", Qualifier.SERIES)
        }
        if (call.name == "polyline.new") {
            requireType(arg("points"), "array<chart.point>", call.line, "多点线的 points")
            for (name in listOf("curved", "closed", "force_overlay")) args[name]?.let { requireType(it, "bool", call.line, name) }
            for (name in listOf("line_color", "fill_color")) args[name]?.let { requireType(it, "color", call.line, name) }
            args["xloc"]?.let { requireType(it, "enum", call.line, "xloc") }
            args["line_style"]?.let { if (it.kind != "enum") requireType(it, "string", call.line, "line_style") }
            integer("line_width")
            return type("polyline", Qualifier.SERIES)
        }
        if (call.name.startsWith("linefill.")) {
            args["color"]?.let { requireType(it, "color", call.line, "color") }
            if (call.name == "linefill.new") {
                requireType(arg("line1"), "line", call.line, "line1")
                requireType(arg("line2"), "line", call.line, "line2")
                return type("linefill", Qualifier.SERIES)
            }
            requireType(arg("id"), "linefill", call.line, "id")
            return when (call.name) {
                "linefill.get_line1", "linefill.get_line2" -> type("line", Qualifier.SERIES)
                else -> type("void")
            }
        }
        if (call.name in setOf("line.new", "box.new", "label.new", "line.copy", "box.copy", "label.copy"))
            return type(call.name.substringBefore('.'))
        if (call.name == "label.get_text") return type("string", Qualifier.SERIES)
        if (call.name in setOf("line.get_x1", "line.get_x2", "box.get_left", "box.get_right", "label.get_x"))
            return type("int", Qualifier.SERIES)
        if (call.name.startsWith("line.get_") || call.name.startsWith("box.get_") || call.name.startsWith("label.get_")) return type("float", Qualifier.SERIES)
        return type("void")
    }
}
