package com.unitrading.chart.pine

private const val MAX_LINKED_LIBRARIES = 64
internal val pineLibrarySignature = pineSignature(1, "title", "overlay", "dynamic_requests")
// Keep the aggregate budgets independent of the per-script limit.
private const val MAX_LINKED_LIBRARY_SOURCE = 1_048_576
internal const val MAX_LOCAL_LIBRARY_SOURCE = 3 * MAX_LINKED_LIBRARY_SOURCE

private val libraryAuthor = Regex("[A-Za-z0-9_][A-Za-z0-9_-]{0,127}")
private val libraryTitle = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")

internal fun pineLibraryPath(path: String): String? {
    val parts = path.trim().split('/')
    if (parts.size != 3 || !libraryAuthor.matches(parts[0]) || !libraryTitle.matches(parts[1])) return null
    val version = parts[2].takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    return "${parts[0]}/${parts[1]}/$version"
}

private data class PineImport(val path: String, val alias: String, val line: Int)
private data class PineSourceFile(val tokens: List<Token>, val imports: List<PineImport>, val version: Int)

private fun pineSourceFile(source: String, library: Boolean = false): PineSourceFile {
    if (source.length > MAX_PINE_SOURCE_LENGTH) throw PineException("脚本长度不能超过 $MAX_PINE_SOURCE_LENGTH 个字符", 1)
    val lexer = PineLexer(source, importingV5 = library)
    val tokens = lexer.lex()
    val version = lexer.version ?: 6
    if (tokens.none { it.isSyntax("import") }) return PineSourceFile(tokens, emptyList(), version)
    val body = mutableListOf<Token>()
    val imports = linkedMapOf<String, PineImport>()
    var depth = 0
    var index = 0
    while (index < tokens.lastIndex) {
        val token = tokens[index++]
        if (token.kind == Kind.INDENT) depth++
        if (token.kind == Kind.DEDENT) depth--
        if (!token.isSyntax("import")) {
            body += token
            continue
        }
        if (depth != 0 || body.lastOrNull()?.kind?.let { it != Kind.NEWLINE && it != Kind.DEDENT } == true)
            token.fail("import 只能单独写在脚本顶层")
        val begin = index
        while (index < tokens.lastIndex && tokens[index].kind != Kind.NEWLINE) index++
        val parts = tokens.subList(begin, index)
        val aliasIndex = if (parts.getOrNull(parts.size - 2)?.isSyntax("as") == true) parts.size - 2 else parts.size
        if (parts.take(aliasIndex).any { it.kind !in setOf(Kind.WORD, Kind.NUMBER, Kind.SYMBOL) })
            token.fail("库导入格式应为 import 作者/库名/版本 [as 别名]")
        val path = pineLibraryPath(parts.take(aliasIndex).joinToString("") { it.text })
            ?: token.fail("库导入格式应为 import 作者/库名/版本 [as 别名]")
        val alias = if (aliasIndex == parts.size) path.split('/')[1] else
            parts.last().takeIf { it.isIdentifier() }?.text ?: token.fail("库别名须为标识符")
        if (imports.put(alias, PineImport(path, alias, token.line)) != null) token.fail("库别名 $alias 重复")
        if (index < tokens.lastIndex) index++
    }
    body += tokens.last()
    return PineSourceFile(body, imports.values.toList(), version)
}

// Token lists are read-only. Each link still creates fresh parser IDs, expressions and type annotations.
private val bundledFiles by lazy {
    pineBundledLibraries.mapValues { (_, source) -> lazy { pineSourceFile(source, library = true) } }
}

private fun libraryFile(path: String, source: String): PineSourceFile =
    bundledFiles[path]?.value ?: pineSourceFile(source, library = true)

private fun PineImport.resolve(installed: Map<String, String>, parent: String?): String? {
    val bundled = pineBundledLibraries[path]
    val saved = installed[path]
    if (bundled != null && saved != null && bundled != saved)
        throw PineException("已保存的库 $path 与随应用提供的版本不同，请为本地源码使用独立版本号", line, parent)
    return bundled ?: saved
}

/** Stage every available dependency before compilation, while reporting all known missing paths together. */
internal suspend fun stagePineLibraries(
    source: String, installed: Map<String, String>, packed: suspend (String) -> String?,
): Map<String, String> {
    val added = linkedMapOf<String, String>()
    visitPineLibraries(source, installed) { path -> packed(path)?.also { added[path] = it } }
    return added
}

/** Keep only the actual dependency closure in the compiled-program key, including transitive imports. */
internal suspend fun pineCompileDependencies(source: String, installed: Map<String, String>): Map<String, String> {
    val dependencies = linkedMapOf<String, String>()
    visitPineLibraries(source, installed, dependencies) { null }
    return dependencies
}

private suspend fun visitPineLibraries(
    source: String, installed: Map<String, String>, selected: MutableMap<String, String>? = null,
    packed: suspend (String) -> String?,
) {
    if ("import" !in source) return
    val loading = linkedSetOf<String>()
    val seen = mutableSetOf<String>()
    val missing = linkedMapOf<String, Pair<PineImport, List<String>>>()
    var sourceLength = 0

    suspend fun visit(spec: PineImport, parent: String?) {
        val path = spec.path
        if (path in loading) throw PineException("Pine 库循环依赖 ${(loading + path).joinToString(" → ")} → $path", spec.line, parent)
        if (!seen.add(path)) return
        if (seen.size > MAX_LINKED_LIBRARIES)
            throw PineException("单个脚本最多链接 $MAX_LINKED_LIBRARIES 个 Pine 库", spec.line, parent)
        val body = spec.resolve(installed, parent) ?: packed(path)
        if (body == null) {
            missing[path] = spec to loading.toList()
            return
        }
        selected?.put(path, body)
        sourceLength += body.length
        if (sourceLength > MAX_LINKED_LIBRARY_SOURCE)
            throw PineException("此脚本依赖的 Pine 库源码总量超过限制", spec.line, parent)
        val file = try {
            libraryFile(path, body)
        } catch (error: PineException) {
            throw PineException(error.detail, error.line, path)
        }
        loading += path
        for (dependency in file.imports) visit(dependency, path)
        loading.remove(path)
    }

    for (spec in pineSourceFile(source).imports) visit(spec, null)
    if (missing.isNotEmpty()) {
        val (first, chain) = missing.values.first()
        val paths = missing.entries.joinToString("、") { (path, origin) ->
            val (request, parents) = origin
            val importer = parents.lastOrNull() ?: "指标"
            "${(parents + path).joinToString(" → ")}（${importer}第 ${request.line} 行）"
        }
        throw PineException("未找到 Pine 库 $paths。请在「Pine 库」导入所需版本源码后重试。", first.line, chain.lastOrNull())
    }
}

private enum class PineExport { FUNCTION, TYPE, ENUM, CONSTANT }

private data class PineModule(
    val path: String,
    val exports: Map<String, PineExport>,
    val statements: List<PineStmt>,
    val imports: Set<String>,
    val location: PineLibraryLocation,
)

private fun PineStmt.symbol(): String? = when (this) {
    is PineStmt.Function -> name
    is PineStmt.TypeDef -> name
    is PineStmt.Enum -> name
    is PineStmt.Declare -> name
    else -> null
}

private fun moduleSymbol(library: String, name: String): String = "@$library:$name"

/** Parse every source with its own namespace, then link the same AST the indicator compiler already executes. */
internal fun linkPineProgram(source: String, libraries: Map<String, String>): PineProgram {
    val main = pineSourceFile(source)
    val usesWallClock = main.tokens.any { it.isSyntax("timenow") }
    val usesRightEdge = main.tokens.any { it.isSyntax("last_bar_index") || it.isSyntax("last_bar_time") }
    if (main.imports.isEmpty()) {
        return PineParser(main.tokens).parse().copy(version = main.version, usesWallClock = usesWallClock, usesRightEdge = usesRightEdge)
    }
    return PineLibraryLinker(libraries, main.tokens.last().line).link(main, usesWallClock, usesRightEdge)
}

private class PineLibraryLinker(private val libraries: Map<String, String>, sourceLines: Int) {
    private val linked = linkedMapOf<String, PineModule>()
    private val loading = linkedSetOf<String>()
    private val ids = PineParseIds()
    private var lastLine = sourceLines
    private var sourceLength = 0
    private var usesWallClock = false
    private var usesRightEdge = false

    fun link(main: PineSourceFile, chartUsesClock: Boolean, chartUsesRightEdge: Boolean): PineProgram {
        val imports = resolve(main)
        val parser = parser(main, imports)
        val body = PineNamespace(null, emptyMap(), imports).block(parser.parse().statements)
        val importsBySource = linkedMapOf<String?, Set<String>>(null to imports.values.map { it.path }.toSet())
        val privateTypes = mutableSetOf<String>()
        for (module in linked.values) {
            importsBySource[module.path] = module.imports
            for (statement in module.statements) if (statement is PineStmt.TypeDef || statement is PineStmt.Enum) {
                val name = requireNotNull(statement.symbol())
                if (name.substringAfter(':') !in module.exports) privateTypes.add(name)
            }
        }
        return PineProgram(linked.values.flatMap { it.statements } + body, main.version,
            usesWallClock = chartUsesClock || usesWallClock, usesRightEdge = chartUsesRightEdge || usesRightEdge,
            libraryImports = importsBySource, libraryLocations = linked.values.map { it.location }, libraryPrivateTypes = privateTypes)
    }

    private fun resolve(file: PineSourceFile): Map<String, PineModule> = file.imports.associate { it.alias to load(it) }

    private fun parser(file: PineSourceFile, imports: Map<String, PineModule>, path: String? = null, offset: Int = 0): PineParser {
        val types = imports.flatMap { (alias, module) ->
            module.exports.entries.filter { it.value == PineExport.TYPE || it.value == PineExport.ENUM }.map { "$alias.${it.key}" }
        }.toSet()
        val tokens = if (offset == 0) file.tokens else file.tokens.map { it.copy(line = it.line + offset) }
        return PineParser(tokens, ids, path, types, imports.keys)
    }

    private fun load(spec: PineImport): PineModule {
        val path = spec.path
        linked[path]?.let { return it }
        if (path in loading) throw PineException("Pine 库循环依赖 ${(loading + path).joinToString(" → ")} → $path", spec.line)
        if (loading.size + linked.size >= MAX_LINKED_LIBRARIES)
            throw PineException("单个脚本最多链接 $MAX_LINKED_LIBRARIES 个 Pine 库", spec.line)
        val source = spec.resolve(libraries, loading.lastOrNull())
            ?: throw PineException("未找到 Pine 库 ${(loading + path).joinToString(" → ")}，可先在「Pine 库」导入该版本源码", spec.line)
        sourceLength += source.length
        if (sourceLength > MAX_LINKED_LIBRARY_SOURCE) throw PineException("此脚本依赖的 Pine 库源码总量超过限制", spec.line)
        loading += path
        var offset = 0
        try {
            val file = libraryFile(path, source)
            val imports = resolve(file)
            offset = lastLine
            lastLine += file.tokens.last().line
            val parser = parser(file, imports, path, offset)
            val sourceStatements = parser.parse().statements
            val declarations = sourceStatements.mapNotNull { (it as? PineStmt.Evaluate)?.expression as? PineExpr.Call }
                .filter { it.name in setOf("library", "indicator", "strategy") && !it.isMethod }
            val header = declarations.singleOrNull()?.takeIf { it.name == "library" && sourceStatements.firstOrNull()?.line == it.line }
                ?: throw PineException("库源码须以 library(…) 声明开始", offset + 1)
            val arguments = bindPineArguments(header, pineLibrarySignature)
                .zip(header.arguments.map { it.value }).toMap()
            val title = (arguments["title"] as? PineExpr.Literal)?.value
            if (title != path.split('/')[1]) throw PineException("library 的名称须与导入路径中的库名一致", header.line)
            for (name in listOf("overlay", "dynamic_requests")) arguments[name]?.let {
                if ((it as? PineExpr.Literal)?.value !is Boolean) throw PineException("library 的 $name 须为布尔常量", it.line)
            }
            val dynamic = ((arguments["dynamic_requests"] as? PineExpr.Literal)?.value as? Boolean) ?: (file.version >= 6)
            if (parser.exports.isEmpty()) throw PineException("Pine 库至少需要一个 export 声明", header.line)
            val exports = parser.exports.associate { statement ->
                checkNotNull(statement.symbol()) to when (statement) {
                    is PineStmt.Function -> PineExport.FUNCTION
                    is PineStmt.TypeDef -> PineExport.TYPE
                    is PineStmt.Enum -> PineExport.ENUM
                    else -> PineExport.CONSTANT
                }
            }
            val reassigned = PineLibraryReassignments().apply { block(sourceStatements, atModuleRoot = true) }.names
            val globals = mutableMapOf<String, Boolean>()
            for (statement in sourceStatements) {
                when (statement) {
                    is PineStmt.Declare -> {
                        if (statement.qualifier == "const" && statement.name in reassigned)
                            throw PineException("库全局常量 ${statement.name} 不能重新赋值", statement.line)
                        globals[statement.name] = statement.name !in reassigned && (statement.qualifier == "const" ||
                            !statement.persistent && statement.qualifier == null && statement.initializer.libraryConstant { name ->
                                globals[name] == true || name in pineConstants ||
                                    imports[name.substringBefore('.')]?.exports?.get(name.substringAfter('.')) == PineExport.CONSTANT
                            })
                    }
                    is PineStmt.TupleDeclare -> statement.names.filter { it != "_" }.forEach { globals[it] = false }
                    else -> Unit
                }
            }
            val retained = sourceStatements.filter {
                when (it) {
                    is PineStmt.Declare -> globals[it.name] == true || it in parser.exports
                    is PineStmt.Function, is PineStmt.TypeDef, is PineStmt.Enum -> true
                    else -> false
                }
            }
            val owned = sourceStatements.mapNotNull { it.symbol() }.associateWith { moduleSymbol(path, it) } +
                globals.keys.associateWith { moduleSymbol(path, it) }
            val scope = PineNamespace(path, owned, imports, parser.exports, dynamic, globals.filterValues { !it }.keys,
                retained.filterIsInstance<PineStmt.Function>().map { it.name }.toSet() - globals.keys)
            val statements = scope.block(retained, atModuleRoot = true)
            usesWallClock = usesWallClock || scope.usesWallClock
            usesRightEdge = usesRightEdge || scope.usesRightEdge
            return PineModule(path, exports, statements, imports.values.map { it.path }.toSet(),
                PineLibraryLocation(path, offset + 1..lastLine, file.version)).also { linked[path] = it }
        } catch (error: PineException) {
            if (error.library != null) throw error
            throw PineException(error.detail, error.line - offset, path)
        } finally {
            loading.remove(path)
        }
    }
}

/** A reassigning demonstration block can make an otherwise literal global non-const. */
private class PineLibraryReassignments {
    val names = mutableSetOf<String>()

    fun block(statements: List<PineStmt>, inherited: Set<String> = emptySet(), atModuleRoot: Boolean = false) {
        val locals = inherited.toMutableSet()
        for (statement in statements) {
            scan(statement, locals)
            if (!atModuleRoot) when (statement) {
                is PineStmt.Declare -> locals += statement.name
                is PineStmt.TupleDeclare -> locals += statement.names
                else -> Unit
            }
        }
    }

    private fun scan(statement: PineStmt, locals: Set<String>) {
        when (statement) {
            is PineStmt.Assign -> {
                if (statement.name !in locals) names += statement.name
                expression(statement.value, locals)
            }
            is PineStmt.FieldAssign -> expression(statement.value, locals)
            is PineStmt.Declare -> expression(statement.initializer, locals)
            is PineStmt.TupleDeclare -> expression(statement.initializer, locals)
            is PineStmt.Evaluate -> expression(statement.expression, locals)
            is PineStmt.If -> {
                expression(statement.condition, locals)
                block(statement.thenBranch, locals)
                block(statement.elseBranch, locals)
            }
            is PineStmt.Switch -> {
                statement.subject?.let { expression(it, locals) }
                for (case in statement.cases) {
                    case.condition?.let { expression(it, locals) }
                    block(case.body, locals)
                }
            }
            is PineStmt.Once -> {
                statement.condition?.let { expression(it, locals) }
                block(statement.body, locals)
            }
            is PineStmt.For -> {
                expression(statement.from, locals)
                expression(statement.to, locals)
                statement.step?.let { expression(it, locals) }
                block(statement.body, locals + statement.variable)
            }
            is PineStmt.ForEach -> {
                expression(statement.collection, locals)
                block(statement.body, locals + listOfNotNull(statement.indexVariable, statement.variable))
            }
            is PineStmt.While -> {
                expression(statement.condition, locals)
                block(statement.body, locals)
            }
            // Each function is checked separately. Its declarations cannot modify library globals.
            is PineStmt.Function, is PineStmt.Enum, is PineStmt.TypeDef, is PineStmt.Break, is PineStmt.Continue -> Unit
        }
    }

    private fun expression(expr: PineExpr, locals: Set<String>) {
        when (expr) {
            is PineExpr.IfValue -> scan(expr.conditional, locals)
            is PineExpr.SwitchValue -> scan(expr.conditional, locals)
            is PineExpr.LoopValue -> scan(expr.loop, locals)
            is PineExpr.Choose -> {
                expression(expr.condition, locals)
                expression(expr.yes, locals)
                expression(expr.no, locals)
            }
            is PineExpr.Unary -> expression(expr.value, locals)
            is PineExpr.Binary -> {
                expression(expr.left, locals)
                expression(expr.right, locals)
            }
            is PineExpr.Field -> expression(expr.receiver, locals)
            is PineExpr.History -> {
                expression(expr.value, locals)
                expression(expr.offset, locals)
            }
            is PineExpr.Tuple -> expr.values.forEach { expression(it, locals) }
            is PineExpr.Call -> expr.arguments.forEach { expression(it.value, locals) }
            is PineExpr.Name, is PineExpr.Literal, is PineExpr.ColorLiteral -> Unit
        }
    }
}

private fun PineExpr.libraryConstant(isConstant: (String) -> Boolean): Boolean = when (this) {
    is PineExpr.Literal, is PineExpr.ColorLiteral -> true
    is PineExpr.Name -> path == "na" || isConstant(path)
    is PineExpr.Unary -> value.libraryConstant(isConstant)
    is PineExpr.Binary -> left.libraryConstant(isConstant) && right.libraryConstant(isConstant)
    is PineExpr.Choose -> condition.libraryConstant(isConstant) && yes.libraryConstant(isConstant) && no.libraryConstant(isConstant)
    is PineExpr.Call -> !isMethod && name in pineConstCalls &&
        arguments.all { it.value.libraryConstant(isConstant) }
    else -> false
}

private class PineNamespace(
    private val library: String?,
    private val owned: Map<String, String>,
    private val imports: Map<String, PineModule>,
    private val exports: Set<PineStmt> = emptySet(),
    private val dynamic: Boolean = true,
    private val mutableGlobals: Set<String> = emptySet(),
    private val functions: Set<String> = emptySet(),
) {
    var usesWallClock = false
        private set
    var usesRightEdge = false
        private set

    private fun path(name: String, line: Int, locals: Set<String> = emptySet()): String {
        val root = name.substringBefore('.')
        if (root in locals) return name
        if (root in mutableGlobals) throw PineException("库函数只能访问 const 全局变量：$root", line)
        val rest = name.removePrefix(root)
        imports[root]?.takeIf { rest.isNotEmpty() }?.let { dependency ->
            val member = rest.drop(1).substringBefore('.')
            if (member in dependency.exports) return moduleSymbol(dependency.path, rest.drop(1))
            // Published libraries can use aliases such as "ta" alongside native ta functions.
            if (root !in pineCallNamespaces) throw PineException("库 ${dependency.path} 未导出 $member", line)
        }
        return owned[root]?.plus(rest) ?: name
    }

    private fun type(value: String, line: Int): String {
        if ('<' !in value) return path(value, line)
        return value.substringBefore('<') + value.substringAfter('<').substringBeforeLast('>').split(',')
            .joinToString(",", "<", ">") { path(it, line) }
    }

    fun block(statements: List<PineStmt>, inherited: Set<String> = emptySet(), atModuleRoot: Boolean = false): List<PineStmt> {
        if (library == null && imports.isEmpty()) return statements
        val locals = inherited.toMutableSet()
        return statements.map { statement ->
            val rewritten = rewriteStatement(statement, locals, atModuleRoot)
            if (!atModuleRoot) when (statement) {
                is PineStmt.Declare -> locals += statement.name
                is PineStmt.TupleDeclare -> locals += statement.names
                else -> Unit
            }
            rewritten
        }
    }

    private fun rewriteStatement(stmt: PineStmt, locals: Set<String>, atModuleRoot: Boolean = false): PineStmt = when (stmt) {
        is PineStmt.Declare -> stmt.copy(name = if (atModuleRoot) owned.getValue(stmt.name) else stmt.name,
            initializer = expression(stmt.initializer, locals), declaredType = stmt.declaredType?.let { type(it, stmt.line) })
        is PineStmt.Assign -> stmt.copy(name = path(stmt.name, stmt.line, locals), value = expression(stmt.value, locals))
        is PineStmt.FieldAssign -> stmt.copy(path = path(stmt.path, stmt.line, locals), value = expression(stmt.value, locals))
        is PineStmt.Evaluate -> stmt.copy(expression = expression(stmt.expression, locals))
        is PineStmt.TupleDeclare -> stmt.copy(initializer = expression(stmt.initializer, locals))
        is PineStmt.Function -> stmt.copy(name = owned[stmt.name] ?: stmt.name, library = library, exported = stmt in exports,
            parameters = stmt.parameters.map { it.copy(type = it.type?.let { name -> type(name, it.line) },
                default = it.default?.let { value -> expression(value, locals) }) },
            body = block(stmt.body, locals + stmt.parameters.map { it.name }))
        is PineStmt.Enum -> stmt.copy(name = owned[stmt.name] ?: stmt.name)
        is PineStmt.TypeDef -> stmt.copy(name = owned[stmt.name] ?: stmt.name,
            fields = stmt.fields.map { it.copy(type = type(it.type, it.line), default = it.default?.let { value -> expression(value, locals) }) })
        is PineStmt.If -> ifStatement(stmt, locals)
        is PineStmt.Switch -> switchStatement(stmt, locals)
        is PineStmt.Once -> stmt.copy(condition = stmt.condition?.let { expression(it, locals) }, body = block(stmt.body, locals))
        is PineStmt.For -> stmt.copy(from = expression(stmt.from, locals), to = expression(stmt.to, locals),
            step = stmt.step?.let { expression(it, locals) }, body = block(stmt.body, locals + stmt.variable))
        is PineStmt.ForEach -> stmt.copy(collection = expression(stmt.collection, locals),
            body = block(stmt.body, locals + listOfNotNull(stmt.indexVariable, stmt.variable)))
        is PineStmt.While -> stmt.copy(condition = expression(stmt.condition, locals), body = block(stmt.body, locals))
        is PineStmt.Break, is PineStmt.Continue -> stmt
    }

    private fun ifStatement(stmt: PineStmt.If, locals: Set<String>): PineStmt.If =
        stmt.copy(condition = expression(stmt.condition, locals), thenBranch = block(stmt.thenBranch, locals),
            elseBranch = block(stmt.elseBranch, locals))

    private fun switchStatement(stmt: PineStmt.Switch, locals: Set<String>): PineStmt.Switch =
        stmt.copy(subject = stmt.subject?.let { expression(it, locals) }, cases = stmt.cases.map {
            it.copy(condition = it.condition?.let { value -> expression(value, locals) }, body = block(it.body, locals))
        })

    private fun expression(expr: PineExpr, locals: Set<String>): PineExpr = when (expr) {
        is PineExpr.Literal, is PineExpr.ColorLiteral -> expr
        is PineExpr.Name -> {
            // A library can export high() while also reading the chart's high series.
            val name = if (expr.path in functions && expr.path in pineMarketNames) expr.path
                else path(expr.path, expr.line, locals)
            if (name == "timenow") usesWallClock = true
            if (name == "last_bar_index" || name == "last_bar_time") usesRightEdge = true
            if (name == expr.path) expr else expr.copy(path = name)
        }
        is PineExpr.Field -> expr.copy(receiver = expression(expr.receiver, locals))
        is PineExpr.Unary -> expr.copy(value = expression(expr.value, locals))
        is PineExpr.Binary -> expr.copy(left = expression(expr.left, locals), right = expression(expr.right, locals))
        is PineExpr.Choose -> expr.copy(condition = expression(expr.condition, locals), yes = expression(expr.yes, locals),
            no = expression(expr.no, locals))
        is PineExpr.Tuple -> expr.copy(values = expr.values.map { expression(it, locals) })
        is PineExpr.LoopValue -> expr.copy(loop = rewriteStatement(expr.loop, locals))
        is PineExpr.IfValue -> expr.copy(conditional = ifStatement(expr.conditional, locals))
        is PineExpr.SwitchValue -> expr.copy(conditional = switchStatement(expr.conditional, locals))
        is PineExpr.History -> expr.copy(value = expression(expr.value, locals), offset = expression(expr.offset, locals))
        is PineExpr.Call -> {
            val name = when {
                expr.isMethod -> expr.name
                '<' in expr.name -> type(expr.name, expr.line)
                else -> path(expr.name, expr.line)
            }
            if (library != null && !expr.isMethod) {
                if (name == "input" || name.startsWith("input.")) throw PineException("库函数不能使用 input()", expr.line)
                if (!dynamic && name.startsWith("request."))
                    throw PineException("library(dynamic_requests=false) 的函数不能执行 request 调用", expr.line)
            }
            expr.copy(name = name, arguments = expr.arguments.map { it.copy(value = expression(it.value, locals)) }, library = library)
        }
    }
}
