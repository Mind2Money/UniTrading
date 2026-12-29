package com.unitrading.chart.pine

internal const val MAX_PINE_SOURCE_LENGTH = 262_144

internal fun pineSignature(required: Int, vararg parameters: String) = PineSignature(required, parameters.toList())

internal class PineException(val detail: String, val line: Int, val library: String? = null) :
    IllegalArgumentException("${library?.let { "$it · " }.orEmpty()}第 $line 行：$detail")

internal fun parsePine(source: String, libraries: Map<String, String> = emptyMap()): PineProgram =
    linkPineProgram(source, libraries)

internal data class PineProgram(
    val statements: List<PineStmt>, val version: Int = 6, val usesWallClock: Boolean = false,
    val usesRightEdge: Boolean = false, val libraryImports: Map<String?, Set<String>> = emptyMap(),
    val libraryLocations: List<PineLibraryLocation> = emptyList(), val libraryPrivateTypes: Set<String> = emptySet(),
) {
    // Linked line ranges belong to the declaring source, independent of the caller's version.
    private val otherVersion = libraryLocations.filter { it.version != version }
    fun legacyAt(line: Int): Boolean =
        if (otherVersion.isEmpty() || otherVersion.none { line in it.lines }) version == 5 else version != 5

    fun locate(error: PineException): PineException {
        if (error.library != null) return error
        val location = libraryLocations.firstOrNull { error.line in it.lines } ?: return error
        return PineException(error.detail, error.line - location.lines.first + 1, location.path)
    }
}

internal data class PineLibraryLocation(val path: String, val lines: IntRange, val version: Int = 6)

internal data class PineArg(val name: String?, val value: PineExpr)
internal data class PineParameter(val name: String, val type: String?, val qualifier: String?, val default: PineExpr?, val line: Int)
internal data class PineEnumMember(val name: String, val title: String, val line: Int)
internal data class PineEnumValue(val typeName: String, val member: String, val title: String)
internal data class PineTypeField(val name: String, val type: String, val default: PineExpr?, val line: Int, val intrabar: Boolean = false)

internal sealed interface PineStmt {
    val line: Int

    data class Declare(
        val name: String,
        val initializer: PineExpr,
        val persistent: Boolean,
        override val line: Int,
        val declaredType: String? = null,
        val intrabar: Boolean = false,
        val qualifier: String? = null,
    ) : PineStmt {
        var numericInitializer: Boolean? = null
    }

    data class Assign(val name: String, val operator: String, val value: PineExpr, override val line: Int) : PineStmt {
        var numericOperand: Boolean? = null
        val operation = operator.removeSuffix("=")
    }
    data class FieldAssign(val path: String, val operator: String, val value: PineExpr, override val line: Int) : PineStmt {
        val parts = path.split('.')
    }
    data class Evaluate(val expression: PineExpr, override val line: Int) : PineStmt
    data class TupleDeclare(val names: List<String>, val initializer: PineExpr, override val line: Int) : PineStmt
    data class Function(
        val name: String, val parameters: List<PineParameter>, val body: List<PineStmt>,
        override val line: Int, val isMethod: Boolean = false, val library: String? = null, val exported: Boolean = false,
    ) : PineStmt {
        val methodName = if (library != null) name.substringAfter(':') else name
    }
    data class Enum(val name: String, val members: List<PineEnumMember>, override val line: Int) : PineStmt
    data class TypeDef(val name: String, val fields: List<PineTypeField>, override val line: Int) : PineStmt {
        val intrabarFields = fields.filter { it.intrabar }
    }
    data class While(val condition: PineExpr, val body: List<PineStmt>, override val line: Int) : PineStmt {
        val scopeKey = "while:$line"
    }
    data class Break(override val line: Int) : PineStmt
    data class Continue(override val line: Int) : PineStmt

    data class If(
        val condition: PineExpr,
        val thenBranch: List<PineStmt>,
        val elseBranch: List<PineStmt>,
        override val line: Int,
    ) : PineStmt {
        val thenKey = "if:$line:true"
        val elseKey = "if:$line:false"
    }

    data class Once(val condition: PineExpr?, val body: List<PineStmt>, override val line: Int) : PineStmt {
        val scopeKey = "once:$line"
    }

    data class SwitchCase(val condition: PineExpr?, val body: List<PineStmt>, val line: Int)
    data class Switch(val subject: PineExpr?, val cases: List<SwitchCase>, override val line: Int) : PineStmt {
        val scopeKeys = cases.indices.map { "switch:$line:$it" }
    }

    data class For(
        val variable: String,
        val from: PineExpr,
        val to: PineExpr,
        val step: PineExpr?,
        val body: List<PineStmt>,
        override val line: Int,
    ) : PineStmt {
        val scopeKey = "for:$line"
    }

    data class ForEach(val variable: String, val collection: PineExpr, val body: List<PineStmt>, override val line: Int,
        val indexVariable: String? = null) : PineStmt {
        val scopeKey = "foreach:$line"
    }
}

internal sealed interface PineExpr {
    val line: Int

    data class Literal(val value: Any?, override val line: Int) : PineExpr {
        /** Kept outside data-class equality for existing parser clients. */
        var numericKind: String? = null
    }
    data class ColorLiteral(val hex: String, override val line: Int) : PineExpr {
        // The lexer already validated both supported formats. All executions share this immutable value.
        val color = hex.removePrefix("#").let { digits ->
            val value = digits.toLong(16).toInt()
            PineColor(if (digits.length == 8) (value ushr 8) or (value shl 24) else value or 0xFF000000.toInt())
        }
    }
    data class Name(val path: String, override val line: Int) : PineExpr {
        val parts = if ('.' in path) path.split('.') else null
        var isMarket = path in pineMarketNames
        var isNumericMarket = path in pineNumericMarketNames
        // Set during binding, never store a mutable runtime variable in a shared expression.
        var constant: Any? = null
        var recordPath = false
        val drawingEnumeration = if (path in pineDrawingEnumerations) path.substringBefore('.') else null
    }
    data class Field(val receiver: PineExpr, val name: String, override val line: Int) : PineExpr
    data class Unary(val operator: String, val value: PineExpr, override val line: Int) : PineExpr
    data class Binary(val left: PineExpr, val operator: String, val right: PineExpr, override val line: Int) : PineExpr {
        val arithmetic = operator in arithmeticOperators
        /** Set by the type checker only if the operands are numeric at every analyzed call site. */
        var numericOperands: Boolean? = null
        var v5IntegerDivision: Boolean? = null
    }
    data class Choose(val condition: PineExpr, val yes: PineExpr, val no: PineExpr, override val line: Int) : PineExpr
    data class Tuple(val values: List<PineExpr>, override val line: Int) : PineExpr
    data class LoopValue(val loop: PineStmt, override val line: Int) : PineExpr
    /** A multi-line conditional used as the value of a declaration or reassignment. */
    data class IfValue(val conditional: PineStmt.If, override val line: Int) : PineExpr
    data class SwitchValue(val conditional: PineStmt.Switch, override val line: Int) : PineExpr
    /** [id] identifies this history buffer within its program. */
    data class History(val value: PineExpr, val offset: PineExpr, override val line: Int, val id: Int) : PineExpr

    /** Method calls include their receiver as the first positional argument. */
    data class Call(
        val name: String, val arguments: List<PineArg>, val id: Int, override val line: Int,
        val isMethod: Boolean = false, val library: String? = null,
    ) : PineExpr {
        val request = !isMethod && name in pineRequestSignatures
        val financial = !isMethod && name in pineFinancialRequests
    }
}

private const val MAX_TOKENS = 65_536
private const val MAX_IDENTIFIER_LENGTH = 128
private const val MAX_NUMBER_LENGTH = 128
private const val MAX_PATH_LENGTH = 256
private const val MAX_DELIMITER_DEPTH = 32
private const val MAX_BLOCK_DEPTH = 32
private const val MAX_EXPRESSION_RECURSION = 64
private const val MAX_EXPRESSION_DEPTH = 64
private const val INDENT_WIDTH = 4

internal enum class Kind { WORD, NUMBER, STRING, COLOR, SYMBOL, NEWLINE, INDENT, DEDENT, EOF }

internal data class Token(val kind: Kind, val text: String, val line: Int) {
    fun isSyntax(value: String): Boolean = (kind == Kind.WORD || kind == Kind.SYMBOL) && text == value
    fun fail(message: String): Nothing = throw PineException(message, line)
}

private fun Char.isDigitAscii(): Boolean = this in '0'..'9'
private fun Char.isWordStart(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this == '_'
private fun Char.isWordPart(): Boolean = isWordStart() || isDigitAscii()
private fun Char.isLineBreak(): Boolean = this == '\r' || this == '\n'

internal class PineLexer(private val source: String, private val importingV5: Boolean = false) {
    private val tokens = mutableListOf<Token>()
    private val delimiters = mutableListOf<Token>()
    private var position = if (source.startsWith('\uFEFF')) 1 else 0
    private var line = 1
    private var blockLevel = 0
    var version: Int? = null
        private set
    var versionOffset: Int = -1
        private set
    var compatibilityMarker: Boolean = false
        private set

    private val current: Char? get() = source.getOrNull(position)
    private val next: Char? get() = source.getOrNull(position + 1)
    private val atComment: Boolean get() = current == '/' && next == '/'

    fun lex(): List<Token> {
        var continued = false
        while (current != null) {
            var width = 0
            while (current == ' ' || current == '\t') {
                width += if (current == '\t') INDENT_WIDTH else 1
                position++
            }
            // Blank and comment-only lines do not alter the current block.
            if (atComment) {
                comment(standalone = true)
            } else if (current?.isLineBreak() == false) {
                if (delimiters.isEmpty() && !continued) indentation(width)
                codeLine()
                if (delimiters.isEmpty()) {
                    continued = nextLineContinues()
                    if (!continued) emit(Kind.NEWLINE)
                }
            }
            if (current != null) {
                if (current == '\r' && next == '\n') position++
                position++
                line++
            }
        }
        delimiters.lastOrNull()?.let { it.fail("'${it.text}' 未闭合，缺少 '${closing(it.text)}'") }
        indentation(0)
        emit(Kind.EOF)
        return tokens
    }

    /** A non-multiple-of-four indentation continues the preceding logical line. */
    private fun nextLineContinues(): Boolean {
        var cursor = position
        while (cursor < source.length) {
            if (source[cursor] == '\r' && source.getOrNull(cursor + 1) == '\n') cursor++
            if (source.getOrNull(cursor)?.isLineBreak() != true) return false
            cursor++
            var width = 0
            while (source.getOrNull(cursor) == ' ' || source.getOrNull(cursor) == '\t') {
                width += if (source[cursor] == '\t') INDENT_WIDTH else 1
                cursor++
            }
            if (source.getOrNull(cursor)?.isLineBreak() == true ||
                source.getOrNull(cursor) == '/' && source.getOrNull(cursor + 1) == '/') {
                while (cursor < source.length && !source[cursor].isLineBreak()) cursor++
                continue
            }
            return cursor < source.length && width > 0 && width % INDENT_WIDTH != 0
        }
        return false
    }

    private fun indentation(width: Int) {
        if (width % INDENT_WIDTH != 0) {
            fail("代码块每层须缩进四个空格或一个制表符；多行表达式请使用括号")
        }
        val level = width / INDENT_WIDTH
        if (level > MAX_BLOCK_DEPTH) fail("缩进层数超过限制（$MAX_BLOCK_DEPTH）")
        if (level > blockLevel + 1) fail("代码块不能一次缩进多层")
        if (level > blockLevel) emit(Kind.INDENT)
        repeat((blockLevel - level).coerceAtLeast(0)) { emit(Kind.DEDENT) }
        blockLevel = level
    }

    private fun comment(standalone: Boolean) {
        val start = position
        while (current?.isLineBreak() == false) position++
        val prefix = "//@version"
        if (!standalone || !source.startsWith(prefix, start)) return
        val valueStart = start + prefix.length
        if (source.getOrNull(valueStart)?.isWordPart() == true) return
        val annotation = source.substring(valueStart, position).trimStart()
        if (!annotation.startsWith('=')) fail("版本指令应写为 //@version=6")
        val value = annotation.substring(1).substringBefore("//").trim()
        if (version != null && (version == 5 || value == "5")) fail("不能混用多个 Pine 版本指令")
        val commentStart = annotation.indexOf("//")
        compatibilityMarker = commentStart >= 0 && annotation.substring(commentStart)
            .substringBefore(" //").trimEnd() == PINE_V5_MARKER
        if (value != "6" && !(value == "5" && (importingV5 || compatibilityMarker)))
            fail("仅支持 Pine v6 直接编译，请在指标导入页检查 v5 兼容性或转换为 v6")
        versionOffset = source.indexOf(value, valueStart)
        version = value.toInt()
    }

    private fun codeLine() {
        while (true) {
            val ch = current ?: return
            when {
                ch.isLineBreak() -> return
                ch == ' ' || ch == '\t' -> position++
                atComment -> {
                    comment(standalone = false)
                    return
                }
                ch.isWordStart() -> {
                    val start = position++
                    while (current?.isWordPart() == true) {
                        if (position - start >= MAX_IDENTIFIER_LENGTH) {
                            fail("标识符长度不能超过 $MAX_IDENTIFIER_LENGTH 个字符")
                        }
                        position++
                    }
                    emit(Kind.WORD, source.substring(start, position))
                }
                ch.isDigitAscii() || ch == '.' && next?.isDigitAscii() == true -> number()
                ch == '\'' || ch == '"' -> string(ch)
                ch == '#' -> color()
                else -> symbol(ch)
            }
        }
    }

    private fun number() {
        val start = position
        while (current?.isDigitAscii() == true) position++
        if (current == '.') {
            position++
            while (current?.isDigitAscii() == true) position++
        }
        if (current == 'e' || current == 'E') {
            position++
            if (current == '+' || current == '-') position++
            if (current?.isDigitAscii() != true) fail("数字的指数缺少数字")
            while (current?.isDigitAscii() == true) position++
        }
        if (current?.isWordStart() == true) fail("无效的数字字面量")
        if (position - start > MAX_NUMBER_LENGTH) fail("数字字面量长度不能超过 $MAX_NUMBER_LENGTH 个字符")
        emit(Kind.NUMBER, source.substring(start, position))
    }

    private fun string(quote: Char) {
        val startLine = line
        val triple = next == quote && source.getOrNull(position + 2) == quote
        position += if (triple) 3 else 1
        val value = StringBuilder()
        while (true) {
            val ch = current ?: fail("字符串未闭合")
            if (ch.isLineBreak()) {
                if (!triple) fail("字符串未闭合；请用 \\n 表示换行")
                if (ch == '\r' && next == '\n') position++
                position++; line++; value.append('\n'); continue
            }
            if (triple && ch == quote && next == quote && source.getOrNull(position + 2) == quote) {
                position += 3
                emit(Kind.STRING, value.toString(), startLine)
                return
            }
            position++
            when (ch) {
                quote -> {
                    if (triple) value.append(ch) else {
                        emit(Kind.STRING, value.toString(), startLine)
                        return
                    }
                }
                '\\' -> {
                    val escaped = current ?: fail("字符串未闭合")
                    if (escaped.isLineBreak()) fail("字符串未闭合；请用 \\n 表示换行")
                    position++
                    when (escaped) {
                        'n' -> value.append('\n')
                        't' -> value.append('\t')
                        '\\', '\'', '"' -> value.append(escaped)
                        else -> value.append('\\').append(escaped)
                    }
                }
                else -> value.append(ch)
            }
        }
    }

    private fun color() {
        val start = position++
        while (current?.isWordPart() == true) position++
        val value = source.substring(start, position)
        if ((value.length != 7 && value.length != 9) || value.drop(1).any { it !in "0123456789abcdefABCDEF" }) {
            fail("颜色字面量须为 #RRGGBB 或 #RRGGBBAA")
        }
        emit(Kind.COLOR, value)
    }

    private fun symbol(ch: Char) {
        if (ch !in "()[],:?=.+-*/%<>!") fail("不支持字符 '$ch'")
        if (ch == '=' && next == '>') {
            position += 2
            emit(Kind.SYMBOL, "=>")
            return
        }
        if (ch == '/' && next == '*') fail("Pine v6 不支持块注释，请使用 // 注释")
        val start = position++
        if (current == '=' && ch in ":=+-*/%<>!") position++
        if (ch == '!' && position - start == 1) fail("逻辑取反请使用 not")
        val text = source.substring(start, position)
        when (text) {
            "(", "[" -> {
                if (delimiters.size >= MAX_DELIMITER_DEPTH) fail("括号嵌套超过限制（$MAX_DELIMITER_DEPTH）")
                delimiters.add(Token(Kind.SYMBOL, text, line))
            }
            ")", "]" -> {
                val opener = delimiters.lastOrNull()
                if (opener == null || closing(opener.text) != text) fail("'$text' 没有匹配的开括号")
                delimiters.removeAt(delimiters.lastIndex)
            }
        }
        emit(Kind.SYMBOL, text)
    }

    private fun closing(opener: String): String = if (opener == "(") ")" else "]"

    private fun emit(kind: Kind, text: String = "", tokenLine: Int = line) {
        if (tokens.size >= MAX_TOKENS) fail("脚本记号数超过限制（$MAX_TOKENS）")
        tokens.add(Token(kind, text, tokenLine))
    }

    private fun fail(message: String): Nothing = throw PineException(message, line)
}

internal val declarationTypes = setOf("int", "float", "bool", "string", "color", "line", "label", "box", "table",
    "footprint", "volume_row", "chart.point", "polyline", "linefill")
private val reassignmentOperators = setOf(":=", "+=", "-=", "*=", "/=", "%=")
private val arithmeticOperators = setOf("+", "-", "*", "/", "%")
internal val pineCallNamespaces = setOf(
    "syminfo",
    "array", "box", "chart", "color", "input", "label", "line", "linefill", "log", "map", "math", "matrix",
    "polyline", "request", "runtime", "str", "ta", "table", "ticker", "timeframe", "footprint", "volume_row",
)
private val unsupportedWords = setOf("import", "export")
private val syntaxWords = setOf("if", "else", "switch", "once", "for", "while", "break", "continue", "to", "by", "in", "var", "varip", "const", "simple", "series", "enum", "method", "not", "and", "or", "true", "false")
internal fun Token.isIdentifier(): Boolean = kind == Kind.WORD && text !in syntaxWords && text !in unsupportedWords

internal class PineParseIds(var call: Int = 0, var history: Int = 0)

internal class PineParser(
    private val tokens: List<Token>,
    private val ids: PineParseIds = PineParseIds(),
    private val library: String? = null,
    private val importedTypes: Set<String> = emptySet(),
    private val importAliases: Set<String> = emptySet(),
) {
    private var position = 0
    private val userTypes = mutableSetOf<String>()
    val exports = mutableSetOf<PineStmt>()
    private val current: Token get() = tokens[position]
    private val next: Token get() = tokens.getOrElse(position + 1) { tokens.last() }

    fun parse(): PineProgram {
        val result = statements(depth = 0)
        expect(Kind.EOF, "意外的代码块结束")
        return PineProgram(result)
    }

    private fun statements(depth: Int): List<PineStmt> = buildList {
        while (current.kind != Kind.EOF && current.kind != Kind.DEDENT) {
            val export = current.takeIf { it.isSyntax("export") }
            if (export != null) {
                if (library == null || depth != 0) export.fail("export 只能写在 Pine 库顶层")
                advance()
            }
            val parsed = statement(depth)
            if (export != null) {
                when (parsed) {
                    is PineStmt.Function -> if (parsed.parameters.any { it.type == null || it.qualifier == "const" })
                        export.fail("导出函数与方法须声明参数类型，可使用 simple 或 series 限定符")
                    is PineStmt.TypeDef, is PineStmt.Enum -> Unit
                    is PineStmt.Declare -> if (parsed.qualifier != "const" || parsed.declaredType !in setOf("int", "float", "bool", "string", "color"))
                        export.fail("只允许导出基本类型的 const 常量")
                    else -> export.fail("此声明不能导出")
                }
                exports += parsed
            }
            add(parsed)
        }
    }

    private fun statement(depth: Int): PineStmt {
        val start = current
        return when {
            start.kind == Kind.INDENT -> start.fail("这里不应缩进；只有 if、else 和 for 后可开启代码块")
            match("if") -> conditional(start, depth)
            match("switch") -> switch(start, depth)
            match("once") -> {
                checkControlDepth(start, depth)
                val condition = if (current.kind == Kind.NEWLINE) null else expression().node
                PineStmt.Once(condition, block(start, depth + 1), start.line)
            }
            match("for") -> loop(start, depth)
            match("while") -> whileLoop(start, depth)
            match("break") -> { expect(Kind.NEWLINE, "break 后应结束语句"); PineStmt.Break(start.line) }
            match("continue") -> { expect(Kind.NEWLINE, "continue 后应结束语句"); PineStmt.Continue(start.line) }
            match("enum") -> enumDefinition(start, depth)
            start.isSyntax("type") && next.isIdentifier() -> userTypeDefinition(advance(), depth)
            match("method") -> function(start, depth, isMethod = true)
            isFunctionHeader() -> function(start, depth)
            start.isSyntax("[") && isTupleDeclaration() -> tupleDeclaration(start, depth)
            start.isSyntax("else") -> start.fail("else 没有匹配的 if")
            else -> simpleStatement(start, depth, allowComma = true)
        }
    }

    private fun simpleStatement(start: Token, depth: Int, inline: Boolean = false, allowComma: Boolean = false): PineStmt {
        var qualifier = typeQualifier()
        val intrabar = match("varip")
        val persistent = intrabar || match("var")
        if (qualifier == null) qualifier = typeQualifier()
        val typed = startsType()
        if (qualifier != null && !typed) start.fail("类型限定符须用于带类型的变量声明")
        var blockValue = false
        fun initializer(): PineExpr {
            return when {
                current.isSyntax("once") -> current.fail("once 语句没有可赋值的返回值")
                current.isSyntax("if") -> {
                    val token = advance()
                    blockValue = true
                    PineExpr.IfValue(conditional(token, depth), token.line)
                }
                current.isSyntax("switch") -> {
                    val token = advance()
                    blockValue = true
                    PineExpr.SwitchValue(switch(token, depth), token.line)
                }
                current.isSyntax("for") -> { val token = advance(); blockValue = true; PineExpr.LoopValue(loop(token, depth), token.line) }
                current.isSyntax("while") -> { val token = advance(); blockValue = true; PineExpr.LoopValue(whileLoop(token, depth), token.line) }
                else -> expression().node
            }
        }
        val result = when {
            !persistent && qualifier == null && isFieldAssignment() -> {
                val path = buildString {
                    append(identifier("对象名"))
                    while (match(".")) { append('.'); append(identifier("字段名")) }
                }
                val operator = advance().text
                PineStmt.FieldAssign(path, operator, initializer(), start.line)
            }
            persistent || typed || current.isIdentifier() && next.isSyntax("=") -> {
                val typeName = if (typed) {
                    typeName()
                } else null
                val name = identifier("变量名")
                expect("=", "变量声明须用 '=' 初始化")
                PineStmt.Declare(name, initializer(), persistent, start.line, typeName, intrabar, qualifier)
            }
            current.isIdentifier() && next.isReassignment() -> {
                val name = advance().text
                val operator = advance().text
                PineStmt.Assign(name, operator, initializer(), start.line)
            }
            else -> {
                val value = expression().node
                if (current.isSyntax("=>")) current.fail("暂不支持自定义函数定义")
                if (current.isSyntax("=") || current.isReassignment()) current.fail("赋值目标须为简单变量名")
                PineStmt.Evaluate(value, start.line)
            }
        }
        if (inline && blockValue) start.fail("单行函数不能包含缩进代码块")
        if (!blockValue && !inline) endStatement("预期语句结束；此处语法不受支持", allowComma)
        return result
    }

    private fun endStatement(message: String, allowComma: Boolean) {
        if (allowComma && match(",")) {
            if (current.kind in setOf(Kind.NEWLINE, Kind.DEDENT, Kind.EOF)) current.fail("逗号后须有同一行的语句")
        } else {
            expect(Kind.NEWLINE, message)
        }
    }

    private fun typeName(): String {
        val type = current
        val name = typeIdentifier("类型")
        if (name in setOf("array", "matrix", "map") && match("<")) {
            val element = typeIdentifier("数组元素类型")
            if (!knownType(element)) type.fail("不支持的数组元素类型 $element")
            val value = if (name == "map") {
                expect(",", "map 类型需要键和值类型")
                typeIdentifier("映射值类型").also { if (!knownType(it)) type.fail("不支持的映射值类型 $it") }
            } else null
            expect(">", "集合类型缺少 '>'")
            return "$name<$element${value?.let { ",$it" }.orEmpty()}>"
        }
        if (!knownType(name)) type.fail("不支持类型标注 '$name'")
        if (match("[")) {
            expect("]", "数组类型缺少 ']'")
            return "array<$name>"
        }
        return name
    }

    private fun typeIdentifier(message: String): String {
        val name = identifier(message)
        if (!current.isSyntax(".") || next.kind != Kind.WORD ||
            name !in importAliases && (name != "chart" || next.text != "point")) return name
        advance()
        return "$name.${identifier(message)}"
    }

    private fun knownType(name: String): Boolean = name in declarationTypes || name in userTypes || name in importedTypes

    private fun startsType(): Boolean {
        if (!current.isIdentifier()) return false
        if (next.isSyntax(".") && (current.text in importAliases ||
            current.text == "chart" && tokens.getOrNull(position + 2)?.text == "point")) {
            val suffix = tokens.getOrNull(position + 3) ?: return false
            return suffix.isIdentifier() || suffix.isSyntax("[") && tokens.getOrNull(position + 4)?.isSyntax("]") == true
        }
        return next.isIdentifier() || current.text in setOf("array", "matrix", "map") && next.isSyntax("<") ||
            knownType(current.text) && next.isSyntax("[") && tokens.getOrNull(position + 2)?.isSyntax("]") == true
    }

    private fun typeQualifier(): String? = when {
        match("const") -> "const"
        match("simple") -> "simple"
        match("series") -> "series"
        else -> null
    }

    private fun enumDefinition(start: Token, depth: Int): PineStmt.Enum {
        if (depth != 0) start.fail("枚举只能在脚本顶层定义")
        val name = identifier("枚举类型名")
        if (name in declarationTypes || name in setOf("array", "matrix", "map") || !userTypes.add(name)) start.fail("枚举类型名称重复：$name")
        expect(Kind.NEWLINE, "枚举成员须另起一行")
        expect(Kind.INDENT, "枚举须包含缩进成员")
        val members = mutableListOf<PineEnumMember>()
        while (current.kind != Kind.DEDENT && current.kind != Kind.EOF) {
            val token = current
            val member = identifier("枚举成员名")
            val title = if (match("=")) expect(Kind.STRING, "枚举成员标题须为字符串").text else member
            expect(Kind.NEWLINE, "枚举成员后应结束语句")
            if (members.any { it.name == member }) token.fail("枚举成员重复：$member")
            members += PineEnumMember(member, title, token.line)
        }
        if (members.isEmpty()) start.fail("枚举必须至少有一个成员")
        expect(Kind.DEDENT, "枚举定义未结束")
        return PineStmt.Enum(name, members, start.line)
    }

    private fun userTypeDefinition(start: Token, depth: Int): PineStmt.TypeDef {
        if (depth != 0) start.fail("自定义类型只能在脚本顶层定义")
        val name = identifier("自定义类型名")
        if (name in declarationTypes || name in setOf("array", "matrix", "map") || !userTypes.add(name)) start.fail("类型名称重复：$name")
        expect(Kind.NEWLINE, "类型字段须另起一行")
        expect(Kind.INDENT, "类型定义须包含缩进字段")
        val fields = mutableListOf<PineTypeField>()
        while (current.kind != Kind.DEDENT && current.kind != Kind.EOF) {
            val token = current
            val intrabar = match("varip")
            val fieldType = typeName()
            val fieldName = identifier("字段名")
            val default = if (match("=")) expression().node else null
            expect(Kind.NEWLINE, "字段定义后应结束语句")
            if (fields.any { it.name == fieldName }) token.fail("字段名称重复：$fieldName")
            fields += PineTypeField(fieldName, fieldType, default, token.line, intrabar)
        }
        if (fields.isEmpty()) start.fail("自定义类型必须至少有一个字段")
        expect(Kind.DEDENT, "类型定义未结束")
        return PineStmt.TypeDef(name, fields, start.line)
    }

    private fun isFieldAssignment(): Boolean {
        if (!current.isIdentifier()) return false
        var cursor = position + 1
        var fields = 0
        while (tokens.getOrNull(cursor)?.isSyntax(".") == true && tokens.getOrNull(cursor + 1)?.isIdentifier() == true) {
            fields++; cursor += 2
        }
        return fields > 0 && tokens.getOrNull(cursor)?.isReassignment() == true
    }

    private fun isFunctionHeader(): Boolean {
        if (!current.isIdentifier() || !next.isSyntax("(")) return false
        var level = 0
        var cursor = position + 1
        while (cursor < tokens.size) {
            val token = tokens[cursor++]
            if (token.isSyntax("(")) level++
            if (token.isSyntax(")") && --level == 0) return tokens.getOrNull(cursor)?.isSyntax("=>") == true
            if (token.kind == Kind.EOF || token.kind == Kind.NEWLINE && level == 0) return false
        }
        return false
    }

    private fun function(start: Token, depth: Int, isMethod: Boolean = false): PineStmt.Function {
        if (depth != 0) start.fail("自定义函数与方法只能在脚本顶层定义")
        val name = identifier("函数名")
        expect("(", "函数缺少 '('")
        val params = mutableListOf<PineParameter>()
        if (!match(")")) {
            do {
                val param = current
                val qualifier = typeQualifier()
                val typed = startsType()
                if (qualifier != null && !typed) param.fail("参数限定符须配合类型使用")
                val type = if (typed) typeName() else null
                val paramName = identifier("函数参数名")
                val default = if (match("=")) expression().node else null
                params += PineParameter(paramName, type, qualifier, default, param.line)
            } while (match(","))
            expect(")", "函数参数缺少 ')'")
        }
        if (isMethod && params.firstOrNull()?.type == null)
            start.fail("method 必须声明第一个接收参数的类型")
        val arrow = current
        expect("=>", "函数定义缺少 '=>'")
        val body = if (current.kind == Kind.NEWLINE) block(arrow, depth + 1) else {
            val statements = mutableListOf<PineStmt>()
            do { statements += simpleStatement(current, depth + 1, inline = true) } while (match(","))
            expect(Kind.NEWLINE, "函数表达式后应结束语句")
            statements
        }
        return PineStmt.Function(name, params, body, start.line, isMethod)
    }

    private fun tupleDeclaration(start: Token, depth: Int): PineStmt.TupleDeclare {
        expect("[", "元组缺少 '['")
        val names = mutableListOf<String>()
        do { names += identifier("元组变量名") } while (match(","))
        expect("]", "元组缺少 ']'")
        expect("=", "元组声明须使用 '='")
        val (value, blockValue) = when {
            current.isSyntax("if") -> { val token = advance(); PineExpr.IfValue(conditional(token, depth), token.line) to true }
            current.isSyntax("switch") -> { val token = advance(); PineExpr.SwitchValue(switch(token, depth), token.line) to true }
            current.isSyntax("for") -> { val token = advance(); PineExpr.LoopValue(loop(token, depth), token.line) to true }
            current.isSyntax("while") -> { val token = advance(); PineExpr.LoopValue(whileLoop(token, depth), token.line) to true }
            else -> expression().node to false
        }
        if (!blockValue) endStatement("元组声明后应结束语句", allowComma = true)
        return PineStmt.TupleDeclare(names, value, start.line)
    }

    private fun isTupleDeclaration(): Boolean {
        var cursor = position + 1
        while (tokens.getOrNull(cursor)?.isIdentifier() == true) {
            cursor++
            if (tokens.getOrNull(cursor)?.isSyntax("]") == true) return tokens.getOrNull(cursor + 1)?.isSyntax("=") == true
            if (tokens.getOrNull(cursor)?.isSyntax(",") != true) return false
            cursor++
        }
        return false
    }

    private fun conditional(start: Token, depth: Int): PineStmt.If {
        checkControlDepth(start, depth)
        val condition = expression().node
        val thenBranch = block(start, depth + 1)
        val elseBranch = if (current.isSyntax("else")) {
            val otherwise = advance()
            if (current.isSyntax("if")) listOf(conditional(advance(), depth + 1)) else block(otherwise, depth + 1)
        } else {
            emptyList()
        }
        return PineStmt.If(condition, thenBranch, elseBranch, start.line)
    }

    private fun switch(start: Token, depth: Int): PineStmt.Switch {
        checkControlDepth(start, depth)
        val subject = if (current.kind == Kind.NEWLINE) null else expression().node
        expect(Kind.NEWLINE, "switch 分支须另起一行并缩进")
        if (current.kind != Kind.INDENT) current.fail("switch 后缺少缩进分支")
        advance()
        val cases = mutableListOf<PineStmt.SwitchCase>()
        var hasDefault = false
        while (current.kind != Kind.DEDENT && current.kind != Kind.EOF) {
            if (hasDefault) current.fail("switch 的默认分支必须放在最后")
            val caseStart = current
            val test = if (current.isSyntax("=>")) null else expression().node
            val arrow = current
            expect("=>", "switch 分支缺少 '=>'")
            if (test == null) hasDefault = true
            val body = if (current.kind == Kind.NEWLINE) block(arrow, depth + 1) else listOf(simpleStatement(current, depth + 1))
            cases.add(PineStmt.SwitchCase(test, body, caseStart.line))
        }
        if (cases.isEmpty()) start.fail("switch 至少需要一个分支")
        expect(Kind.DEDENT, "switch 缺少分支结束")
        return PineStmt.Switch(subject, cases, start.line)
    }

    private fun loop(start: Token, depth: Int): PineStmt {
        checkControlDepth(start, depth)
        val indexVariable = if (match("[")) identifier("循环索引名").also { expect(",", "索引和值之间缺少 ','") } else null
        val variable = identifier("循环变量名")
        if (indexVariable != null) expect("]", "循环变量缺少 ']'")
        if (match("in")) return PineStmt.ForEach(variable, expression().node, block(start, depth + 1), start.line)
            .copy(indexVariable = indexVariable)
        if (indexVariable != null) start.fail("索引和值元组仅可用于 for … in")
        expect("=", "仅支持 for i = 起点 to 终点 [by 步长]")
        val from = expression().node
        expect("to", "for 语句缺少 'to'")
        val to = expression().node
        val step = if (match("by")) expression().node else null
        return PineStmt.For(variable, from, to, step, block(start, depth + 1), start.line)
    }

    private fun whileLoop(start: Token, depth: Int): PineStmt.While {
        checkControlDepth(start, depth)
        return PineStmt.While(expression().node, block(start, depth + 1), start.line)
    }

    private fun checkControlDepth(start: Token, depth: Int) {
        if (depth >= MAX_BLOCK_DEPTH) start.fail("控制语句嵌套超过限制（$MAX_BLOCK_DEPTH）")
    }

    private fun block(header: Token, depth: Int): List<PineStmt> {
        expect(Kind.NEWLINE, "代码块须另起一行并缩进")
        if (current.kind != Kind.INDENT) {
            val at = if (current.kind == Kind.EOF || current.kind == Kind.DEDENT) header else current
            at.fail("'${header.text}' 后缺少缩进代码块")
        }
        advance()
        val result = statements(depth)
        expect(Kind.DEDENT, "预期代码块结束")
        return result
    }

    // The depth travels with each constructed node; left-associative loops can grow a deep AST
    // even if they use almost no parser recursion.
    private data class Expr(val node: PineExpr, val depth: Int = 1)

    private inline fun branch(at: Token, childDepth: Int, node: () -> PineExpr): Expr {
        if (childDepth >= MAX_EXPRESSION_DEPTH) at.fail("表达式树深度超过限制（$MAX_EXPRESSION_DEPTH）")
        return Expr(node(), childDepth + 1)
    }

    private fun expression(minPrecedence: Int = 1, depth: Int = 0): Expr {
        if (depth >= MAX_EXPRESSION_RECURSION) current.fail("表达式递归嵌套超过限制（$MAX_EXPRESSION_RECURSION）")
        val prefix = current
        var left = if (prefix.isSyntax("+") || prefix.isSyntax("-") || prefix.isSyntax("not")) {
            advance()
            val value = expression(minPrecedence = 8, depth = depth + 1)
            branch(prefix, value.depth) { PineExpr.Unary(prefix.text, value.node, prefix.line) }
        } else {
            postfix(depth)
        }
        while (true) {
            val operator = current
            val precedence = operator.precedence()
            if (precedence < minPrecedence) return left
            advance()
            left = if (operator.text == "?") {
                val yes = expression(depth = depth + 1)
                expect(":", "三元表达式缺少 ':'")
                val no = expression(depth = depth + 1)
                branch(operator, maxOf(left.depth, yes.depth, no.depth)) {
                    PineExpr.Choose(left.node, yes.node, no.node, operator.line)
                }
            } else {
                val right = expression(minPrecedence = precedence + 1, depth = depth + 1)
                branch(operator, maxOf(left.depth, right.depth)) {
                    PineExpr.Binary(left.node, operator.text, right.node, operator.line)
                }
            }
        }
    }

    private fun postfix(depth: Int): Expr {
        var value = primary(depth)
        while (true) {
            val token = current
            value = when {
                match("[") -> {
                    if (value.node is PineExpr.History) token.fail("同一值不能连续使用两次历史引用 '[]'")
                    val id = ids.history++
                    val offset = expression(depth = depth + 1)
                    expect("]", "历史引用缺少 ']'")
                    branch(token, maxOf(value.depth, offset.depth)) {
                        PineExpr.History(value.node, offset.node, token.line, id)
                    }
                }
                match(".") -> {
                    val member = current
                    val name = identifier("字段或方法名")
                    if (match("(")) call(member, name, depth, value)
                    else branch(member, value.depth) { PineExpr.Field(value.node, name, member.line) }
                }
                else -> return value
            }
        }
    }

    private fun primary(depth: Int): Expr {
        val token = current
        val node = when (token.kind) {
            Kind.NUMBER -> {
                val number = token.text.toDoubleOrNull() ?: token.fail("无效的数字字面量")
                if (!number.isFinite()) token.fail("数字字面量超出范围")
                PineExpr.Literal(number, token.line).also {
                    it.numericKind = if (token.text.any { char -> char == '.' || char == 'e' || char == 'E' }) "float" else "int"
                }
            }
            Kind.STRING -> PineExpr.Literal(token.text, token.line)
            Kind.COLOR -> PineExpr.ColorLiteral(token.text, token.line)
            Kind.WORD -> when (token.text) {
                "true", "false" -> PineExpr.Literal(token.text == "true", token.line)
                "if", "for", "while", "switch" -> token.fail("不支持 '${token.text}' 作为此处的表达式")
                in unsupportedWords -> token.fail("暂不支持 '${token.text}' 语法")
                in syntaxWords -> token.fail("预期表达式，不能在这里使用 '${token.text}'")
                else -> return pathOrCall(depth)
            }
            Kind.SYMBOL -> when (token.text) {
                "(" -> {
                    advance()
                    val value = expression(depth = depth + 1)
                    expect(")", "分组表达式缺少 ')'")
                    return value
                }
                "[" -> {
                    advance()
                    val values = mutableListOf<PineExpr>()
                    do { values += expression(depth = depth + 1).node } while (match(","))
                    expect("]", "元组表达式缺少 ']'")
                    return Expr(PineExpr.Tuple(values, token.line))
                }
                else -> token.fail("预期表达式，不能在这里使用 '${token.text}'")
            }
            else -> token.fail("预期表达式")
        }
        advance()
        return Expr(node)
    }

    private fun pathOrCall(depth: Int): Expr {
        val origin = advance()
        var path = buildString {
            append(origin.text)
            while (match(".")) {
                val member = current
                if (!member.isIdentifier() && !member.isSyntax("enum")) member.fail("'.' 后须为名称")
                advance()
                if (length + 1 + member.text.length > MAX_PATH_LENGTH) {
                    member.fail("名称路径长度不能超过 $MAX_PATH_LENGTH 个字符")
                }
                append('.').append(member.text)
            }
        }
        if (path in setOf("array.new", "matrix.new", "map.new") && match("<")) {
            val type = typeIdentifier("数组元素类型")
            if (!knownType(type)) origin.fail("不支持的数组元素类型 $type")
            val value = if (path == "map.new") {
                expect(",", "map.new 需要键和值类型")
                typeIdentifier("映射值类型").also { if (!knownType(it)) origin.fail("不支持的映射值类型 $it") }
            } else null
            expect(">", "集合类型缺少 '>'")
            path += "<$type${value?.let { ",$it" }.orEmpty()}>"
        }
        if (path.startsWith("array.new_")) {
            val type = path.removePrefix("array.new_")
            if (type in declarationTypes) path = "array.new<$type>"
        }
        if (!match("(")) return Expr(PineExpr.Name(path, origin.line))
        val prefix = path.substringBeforeLast('.', "")
        val receiver = if (prefix in pineDrawingEnumerations || prefix.isNotEmpty() && prefix !in importAliases &&
            path.substringBefore('.') !in pineCallNamespaces &&
            !(knownType(prefix) && path.substringAfterLast('.') in setOf("new", "copy")))
            Expr(PineExpr.Name(prefix, origin.line)) else null
        return call(origin, path, depth, receiver)
    }

    private fun call(origin: Token, name: String, depth: Int, receiver: Expr? = null): Expr {
        val id = ids.call++
        val arguments = mutableListOf<PineArg>()
        receiver?.let { arguments.add(PineArg(null, it.node)) }
        var childDepth = receiver?.depth ?: 0
        var sawNamed = false
        if (!match(")")) {
            do {
                // Built-in signatures can use names that have other syntactic roles (e.g. plot(series = ...)).
                val name = if (current.kind == Kind.WORD && next.isSyntax("=")) {
                    val argumentName = advance().text
                    advance()
                    argumentName
                } else {
                    if (sawNamed) current.fail("位置参数须位于命名参数之前")
                    null
                }
                sawNamed = sawNamed || name != null
                val value = expression(depth = depth + 1)
                childDepth = maxOf(childDepth, value.depth)
                arguments.add(PineArg(name, value.node))
            } while (match(","))
            expect(")", "调用参数之间应有 ','，末尾应有 ')'")
        }
        return branch(origin, childDepth) { PineExpr.Call(name, arguments, id, origin.line, isMethod = receiver != null) }
    }

    private fun Token.precedence(): Int {
        if (kind != Kind.WORD && kind != Kind.SYMBOL) return 0
        return when (text) {
            "?" -> 1
            "or" -> 2
            "and" -> 3
            "==", "!=" -> 4
            "<", ">", "<=", ">=" -> 5
            "+", "-" -> 6
            "*", "/", "%" -> 7
            else -> 0
        }
    }

    private fun Token.isReassignment(): Boolean = kind == Kind.SYMBOL && text in reassignmentOperators

    private fun identifier(description: String): String {
        if (!current.isIdentifier()) current.fail("预期$description")
        return advance().text
    }

    private fun match(text: String): Boolean {
        if (!current.isSyntax(text)) return false
        advance()
        return true
    }

    private fun expect(text: String, message: String) {
        if (!match(text)) current.fail(message)
    }

    private fun expect(kind: Kind, message: String): Token {
        if (current.kind != kind) current.fail(message)
        return advance()
    }

    private fun advance(): Token = tokens[position++]
}
