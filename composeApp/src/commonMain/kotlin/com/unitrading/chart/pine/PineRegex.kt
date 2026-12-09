package com.unitrading.chart.pine

/** Bound work from an interpreted script independently of the platform's regex cache. */
internal class PineRegex {
    private val patterns = mutableMapOf<String, Regex>()

    fun match(args: PineArgs, charge: (Int) -> Unit): String {
        val pattern = args.text("regex")
        if (pattern.length > 512) args.error("str.match 的正则表达式超过 512 个字符")
        val regex = patterns[pattern] ?: try {
            Regex(pattern).also { if (patterns.size < 32) patterns[pattern] = it }
        } catch (_: IllegalArgumentException) {
            args.error("str.match 的正则表达式无效")
        }
        val source = args.text("source")
        charge(source.length + pattern.length)
        var accesses = 0
        val bounded = object : CharSequence {
            override val length get() = source.length
            override fun get(index: Int): Char {
                if (++accesses > 65_536) args.error("str.match 超出匹配计算限制")
                if (accesses % 128 == 0) charge(128)
                return source[index]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = source.subSequence(startIndex, endIndex)
            override fun toString(): String = source
        }
        return regex.find(bounded)?.value.orEmpty()
    }
}
