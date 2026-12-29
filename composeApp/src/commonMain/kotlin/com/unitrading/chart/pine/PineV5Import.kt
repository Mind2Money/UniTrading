package com.unitrading.chart.pine

// Keep the Pine version truthful on export. A v5 source cannot silently enter the
// legacy interpreter when an old layout is restored. Versioned library imports are parsed separately.
internal const val PINE_V5_MARKER = "// unitrading:compat-v5"
private val v5Line = Regex("""(?m)^[ \t\uFEFF]*//@version[ \t]*=[ \t]*5[ \t]*(?://[^\r\n]*)?$""")
internal fun offersPineV5Import(source: String): Boolean {
    if ("//@version" !in source) return false
    // An example in a multiline string must not hide the Add action for a v6 script.
    for (raw in source.lineSequence()) {
        val line = raw.trimStart(' ', '\t', '\uFEFF')
        if (line.isEmpty()) continue
        if (!line.startsWith("//")) return false
        if (line.startsWith("//@version") && '=' in line)
            return v5Line.matches(line) && PINE_V5_MARKER !in line
    }
    return false
}

internal data class PineV5Import(val source: String, val notes: List<String>) {
    val nativeV6: Boolean get() = notes.isEmpty()
}

// Use the lexer's actual version offset, never rewrite quoted text, inline comments,
// library paths or line endings. The UI verifies the resulting program before replacing a draft.
internal fun preparePineV5Import(source: String): PineV5Import {
    if (source.length > MAX_PINE_SOURCE_LENGTH) throw PineException("脚本长度不能超过 $MAX_PINE_SOURCE_LENGTH 个字符", 1)
    val lexer = PineLexer(source, importingV5 = true)
    val tokens = lexer.lex()
    if (lexer.version != 5 || lexer.compatibilityMarker) throw PineException("请选择尚未转换的 Pine v5 指标", 1)
    val hasIndicator = tokens.indices.any { tokens[it].isSyntax("indicator") && tokens.getOrNull(it + 1)?.isSyntax("(") == true }
    val notes = linkedMapOf<String, Int>()
    for ((index, token) in tokens.withIndex()) {
        if (token.kind != Kind.WORD && token.kind != Kind.SYMBOL) continue
        val reason = when (token.text) {
            "strategy", "library" -> if (tokens.getOrNull(index + 1)?.isSyntax("(") == true)
                token.fail("v5 导入仅支持 indicator() 指标，不能转换策略或库") else null
            "import" -> if (hasIndicator) "分开处理指标和依赖库的 Pine 版本"
                else token.fail("导入库的 v5 指标需要 indicator() 声明")
            "transp" -> if (tokens.getOrNull(index + 1)?.isSyntax("=") == true && tokens.getOrNull(index - 1)?.isSyntax(",") == true)
                token.fail("请将 transp 参数改写为 color.new(颜色, 透明度) 后再转换") else null
            "and", "or" -> "逻辑运算两侧均求值"
            "request", "dynamic_requests" -> "按 v5 声明处理动态请求，默认关闭"
            "for" -> "计数循环只在进入时求终点"
            "bool", "if", "while", "?", "switch", "not", "na", "nz", "fixnan",
            "==", "!=", ">", "<", ">=", "<=", "[" -> "保留 v5 条件和布尔缺失值"
            "array" -> "数组不接受负索引"
            "/" -> "区分常量整数除法"
            "color", "label", "timeframe", "offset", "linewidth" -> "请复核颜色、周期和绘图参数"
            else -> null
        }
        if (reason != null && reason !in notes) notes[reason] = token.line
    }
    val start = lexer.versionOffset
    val suffix = if (source.startsWith("//", start + 1)) " " else ""
    val converted = if (notes.isEmpty()) source.replaceRange(start, start + 1, "6")
        else source.replaceRange(start, start + 1, "5 $PINE_V5_MARKER$suffix")
    if (converted.length > MAX_PINE_SOURCE_LENGTH) throw PineException("转换后源码超过长度上限", 1)
    return PineV5Import(converted, notes.map { (reason, line) -> "第 $line 行 · $reason" })
}
