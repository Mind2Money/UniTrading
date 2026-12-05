package com.unitrading.chart.pine

internal const val MAX_PINE_SOURCE_LENGTH = 32_768

internal class PineException(message: String, val line: Int) : IllegalArgumentException("第 $line 行：$message")

internal fun parsePine(source: String): PineProgram {
    if (source.length > MAX_PINE_SOURCE_LENGTH) {
        throw PineException("脚本长度不能超过 $MAX_PINE_SOURCE_LENGTH 个字符", 1)
    }
    val lexer = PineLexer(source)
    val tokens = lexer.lex()
    return PineParser(tokens).parse().copy(version = lexer.version ?: 6)
}

internal data class PineProgram(val statements: List<PineStmt>, val version: Int = 6)

internal data class PineArg(val name: String?, val value: PineExpr)
internal data class PineParameter(val name: String, val type: String?, val qualifier: String?, val default: PineExpr?, val line: Int)

internal sealed interface PineStmt {
    val line: Int

    data class Declare(
        val name: String,
        val initializer: PineExpr,
        val persistent: Boolean,
        override val line: Int,
        val declaredType: String? = null,
        val intrabar: Boolean = false,
    ) : PineStmt

    data class Assign(val name: String, val operator: String, val value: PineExpr, override val line: Int) : PineStmt
    data class Evaluate(val expression: PineExpr, override val line: Int) : PineStmt
    data class TupleDeclare(val names: List<String>, val initializer: PineExpr, override val line: Int) : PineStmt
    data class Function(val name: String, val parameters: List<PineParameter>, val body: List<PineStmt>, override val line: Int) : PineStmt
    data class While(val condition: PineExpr, val body: List<PineStmt>, override val line: Int) : PineStmt
    data class Break(override val line: Int) : PineStmt
    data class Continue(override val line: Int) : PineStmt

    data class If(
        val condition: PineExpr,
        val thenBranch: List<PineStmt>,
        val elseBranch: List<PineStmt>,
        override val line: Int,
    ) : PineStmt

    data class SwitchCase(val condition: PineExpr?, val body: List<PineStmt>, val line: Int)
    data class Switch(val subject: PineExpr?, val cases: List<SwitchCase>, override val line: Int) : PineStmt

    data class For(
        val variable: String,
        val from: PineExpr,
        val to: PineExpr,
        val step: PineExpr?,
        val body: List<PineStmt>,
        override val line: Int,
    ) : PineStmt

    data class ForEach(val variable: String, val collection: PineExpr, val body: List<PineStmt>, override val line: Int,
        val indexVariable: String? = null) : PineStmt
}

internal sealed interface PineExpr {
    val line: Int

    data class Literal(val value: Any?, override val line: Int) : PineExpr
    data class ColorLiteral(val hex: String, override val line: Int) : PineExpr
    data class Name(val path: String, override val line: Int) : PineExpr
    data class Unary(val operator: String, val value: PineExpr, override val line: Int) : PineExpr
    data class Binary(val left: PineExpr, val operator: String, val right: PineExpr, override val line: Int) : PineExpr
    data class Choose(val condition: PineExpr, val yes: PineExpr, val no: PineExpr, override val line: Int) : PineExpr
    data class Tuple(val values: List<PineExpr>, override val line: Int) : PineExpr
    data class LoopValue(val loop: PineStmt, override val line: Int) : PineExpr
    /** A multi-line conditional used as the value of a declaration or reassignment. */
    data class IfValue(val conditional: PineStmt.If, override val line: Int) : PineExpr
    data class SwitchValue(val conditional: PineStmt.Switch, override val line: Int) : PineExpr
    /** [id] identifies this history buffer within its program. */
    data class History(val value: PineExpr, val offset: PineExpr, override val line: Int, val id: Int) : PineExpr

    data class Call(val name: String, val arguments: List<PineArg>, val id: Int, override val line: Int) : PineExpr
}

private const val MAX_TOKENS = 8_192
private const val MAX_IDENTIFIER_LENGTH = 128
private const val MAX_NUMBER_LENGTH = 128
private const val MAX_PATH_LENGTH = 256
private const val MAX_DELIMITER_DEPTH = 32
private const val MAX_BLOCK_DEPTH = 32
private const val MAX_EXPRESSION_RECURSION = 64
private const val MAX_EXPRESSION_DEPTH = 64
private const val INDENT_WIDTH = 4

private enum class Kind { WORD, NUMBER, STRING, COLOR, SYMBOL, NEWLINE, INDENT, DEDENT, EOF }

private data class Token(val kind: Kind, val text: String, val line: Int) {
    fun isSyntax(value: String): Boolean = (kind == Kind.WORD || kind == Kind.SYMBOL) && text == value
    fun fail(message: String): Nothing = throw PineException(message, line)
}

private fun Char.isDigitAscii(): Boolean = this in '0'..'9'
private fun Char.isWordStart(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this == '_'
private fun Char.isWordPart(): Boolean = isWordStart() || isDigitAscii()
private fun Char.isLineBreak(): Boolean = this == '\r' || this == '\n'

private class PineLexer(private val source: String) {
    private val tokens = mutableListOf<Token>()
    private val delimiters = mutableListOf<Token>()
    private var position = if (source.startsWith('\uFEFF')) 1 else 0
    private var line = 1
    private var blockLevel = 0
    var version: Int? = null
        private set

    private val current: Char? get() = source.getOrNull(position)
    private val next: Char? get() = source.getOrNull(position + 1)
    private val atComment: Boolean get() = current == '/' && next == '/'

    fun lex(): List<Token> {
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
                if (delimiters.isEmpty()) indentation(width)
                codeLine()
                if (delimiters.isEmpty()) emit(Kind.NEWLINE)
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
        if (value != "6") fail("仅支持 Pine v6，请先将旧版本脚本转换为 v6")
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
        position++
        if (current == quote && next == quote) fail("暂不支持三引号字符串")
        val value = StringBuilder()
        while (true) {
            val ch = current ?: fail("字符串未闭合")
            if (ch.isLineBreak()) fail("字符串未闭合；请用 \\n 表示换行")
            position++
            when (ch) {
                quote -> {
                    emit(Kind.STRING, value.toString())
                    return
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
        if (ch == '/' && next == '*') fail("不支持块注释，请使用 // 注释")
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

    private fun emit(kind: Kind, text: String = "") {
        if (tokens.size >= MAX_TOKENS) fail("脚本记号数超过限制（$MAX_TOKENS）")
        tokens.add(Token(kind, text, line))
    }

    private fun fail(message: String): Nothing = throw PineException(message, line)
}

private val declarationTypes = setOf("int", "float", "bool", "string", "color", "line", "label", "box")
private val reassignmentOperators = setOf(":=", "+=", "-=", "*=", "/=", "%=")
private val unsupportedWords = setOf(
    "import", "export", "type", "enum", "method",
    "const", "simple",
)
private val syntaxWords = setOf("if", "else", "switch", "for", "while", "break", "continue", "to", "by", "in", "var", "varip", "series", "not", "and", "or", "true", "false")

private class PineParser(private val tokens: List<Token>) {
    private var position = 0
    private var nextCallId = 0
    private var nextHistoryId = 0
    private val current: Token get() = tokens[position]
    private val next: Token get() = tokens.getOrElse(position + 1) { tokens.last() }

    fun parse(): PineProgram {
        val result = statements(depth = 0)
        expect(Kind.EOF, "意外的代码块结束")
        return PineProgram(result)
    }

    private fun statements(depth: Int): List<PineStmt> = buildList {
        while (current.kind != Kind.EOF && current.kind != Kind.DEDENT) add(statement(depth))
    }

    private fun statement(depth: Int): PineStmt {
        val start = current
        return when {
            start.kind == Kind.INDENT -> start.fail("这里不应缩进；只有 if、else 和 for 后可开启代码块")
            match("if") -> conditional(start, depth)
            match("switch") -> switch(start, depth)
            match("for") -> loop(start, depth)
            match("while") -> whileLoop(start, depth)
            match("break") -> { expect(Kind.NEWLINE, "break 后应结束语句"); PineStmt.Break(start.line) }
            match("continue") -> { expect(Kind.NEWLINE, "continue 后应结束语句"); PineStmt.Continue(start.line) }
            isFunctionHeader() -> function(start, depth)
            start.isSyntax("[") && isTupleDeclaration() -> tupleDeclaration(start, depth)
            start.isSyntax("else") -> start.fail("else 没有匹配的 if")
            else -> simpleStatement(start, depth)
        }
    }

    private fun simpleStatement(start: Token, depth: Int, inline: Boolean = false): PineStmt {
        val series = match("series")
        val intrabar = match("varip")
        val persistent = intrabar || match("var")
        val typed = current.isIdentifier() && (next.isIdentifier() || current.text == "array" && next.isSyntax("<"))
        if (series && (!typed || persistent)) start.fail("series 须用于带类型的变量声明")
        var blockValue = false
        fun initializer(): PineExpr {
            return when {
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
            persistent || typed || current.isIdentifier() && next.isSyntax("=") -> {
                val typeName = if (typed) {
                    typeName()
                } else null
                val name = identifier("变量名")
                expect("=", "变量声明须用 '=' 初始化")
                PineStmt.Declare(name, initializer(), persistent, start.line, typeName, intrabar)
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
        if (!blockValue && !inline) expect(Kind.NEWLINE, "预期语句结束；此处语法不受支持")
        return result
    }

    private fun typeName(): String {
        val type = advance()
        if (type.text == "array" && match("<")) {
            val element = identifier("数组元素类型")
            if (element !in declarationTypes) type.fail("不支持的数组元素类型 $element")
            expect(">", "数组类型缺少 '>'")
            return "array<$element>"
        }
        if (type.text !in declarationTypes) type.fail("不支持类型标注 '${type.text}'")
        return type.text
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

    private fun function(start: Token, depth: Int): PineStmt.Function {
        if (depth != 0) start.fail("自定义函数只能在脚本顶层定义")
        val name = identifier("函数名")
        expect("(", "函数缺少 '('")
        val params = mutableListOf<PineParameter>()
        if (!match(")")) {
            do {
                val param = current
                val qualifier = if (match("simple")) "simple" else if (match("series")) "series" else null
                val typed = current.isIdentifier() && (next.isIdentifier() || current.text == "array" && next.isSyntax("<"))
                val type = if (typed) typeName() else null
                val paramName = identifier("函数参数名")
                val default = if (match("=")) expression().node else null
                params += PineParameter(paramName, type, qualifier, default, param.line)
            } while (match(","))
            expect(")", "函数参数缺少 ')'")
        }
        val arrow = current
        expect("=>", "函数定义缺少 '=>'")
        val body = if (current.kind == Kind.NEWLINE) block(arrow, depth + 1) else {
            val statements = mutableListOf<PineStmt>()
            do { statements += simpleStatement(current, depth + 1, inline = true) } while (match(","))
            expect(Kind.NEWLINE, "函数表达式后应结束语句")
            statements
        }
        return PineStmt.Function(name, params, body, start.line)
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
        if (!blockValue) expect(Kind.NEWLINE, "元组声明后应结束语句")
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
        val value = primary(depth)
        if (!current.isSyntax("[")) return value
        val bracket = advance()
        if (value.node is PineExpr.History) bracket.fail("同一值不能连续使用两次历史引用 '[]'")
        val id = nextHistoryId++
        val offset = expression(depth = depth + 1)
        expect("]", "历史引用缺少 ']'")
        if (current.isSyntax("[")) current.fail("同一值不能连续使用两次历史引用 '[]'")
        return branch(bracket, maxOf(value.depth, offset.depth)) {
            PineExpr.History(value.node, offset.node, bracket.line, id)
        }
    }

    private fun primary(depth: Int): Expr {
        val token = current
        val node = when (token.kind) {
            Kind.NUMBER -> {
                val number = token.text.toDoubleOrNull() ?: token.fail("无效的数字字面量")
                if (!number.isFinite()) token.fail("数字字面量超出范围")
                PineExpr.Literal(number, token.line)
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
                if (!member.isIdentifier()) member.fail("'.' 后须为名称")
                advance()
                if (length + 1 + member.text.length > MAX_PATH_LENGTH) {
                    member.fail("名称路径长度不能超过 $MAX_PATH_LENGTH 个字符")
                }
                append('.').append(member.text)
            }
        }
        if (path == "array.new" && match("<")) {
            val type = identifier("数组元素类型")
            if (type !in declarationTypes) origin.fail("不支持的数组元素类型 $type")
            expect(">", "数组类型缺少 '>'")
            path += "<$type>"
        }
        if (path.startsWith("array.new_")) {
            val type = path.removePrefix("array.new_")
            if (type in declarationTypes) path = "array.new<$type>"
        }
        if (!match("(")) return Expr(PineExpr.Name(path, origin.line))
        val id = nextCallId++
        val arguments = mutableListOf<PineArg>()
        var childDepth = 0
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
        val receiver = path.substringBefore('.')
        val method = path.substringAfter('.', "")
        val mapped = if (path.count { it == '.' } == 1 && receiver !in setOf("array", "box", "line", "label", "ta", "math", "color", "str", "input")) {
            when (method) {
                "push", "remove", "indexof", "lastindexof", "includes", "size", "shift", "get", "set", "pop", "clear",
                "unshift", "insert", "copy", "concat", "first", "last", "reverse", "sum", "avg", "min", "max" -> "array.$method"
                "get_top", "get_bottom", "get_left", "get_right", "set_top", "set_bottom", "set_left", "set_right" -> "box.$method"
                else -> null
            }
        } else null
        val finalArguments = if (mapped == null) arguments else listOf(PineArg(null, PineExpr.Name(receiver, origin.line))) + arguments
        return branch(origin, childDepth) { PineExpr.Call(mapped ?: path, finalArguments, id, origin.line) }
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

    private fun Token.isIdentifier(): Boolean = kind == Kind.WORD && text !in syntaxWords && text !in unsupportedWords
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
