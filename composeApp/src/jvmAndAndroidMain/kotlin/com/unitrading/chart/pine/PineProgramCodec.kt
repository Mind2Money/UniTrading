package com.unitrading.chart.pine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * UTP1 program wire format. Explicit tags, no class names, reflection, source text or executable JVM code.
 * Retain names, string literals, numeric kinds, source line numbers and call/history site identities.
 * Optimizer flags and type bindings belong to the receiver's PineCompiler.
 */
internal object PineProgramCodec {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_ELEMENTS = 65_536
    private const val MAX_DEPTH = 96

    fun encode(program: PineProgram): ByteArray {
        require(program.version == 6 && program.libraryLocations.isEmpty() &&
            program.libraryImports.isEmpty() && program.libraryPrivateTypes.isEmpty()) {
            "本阶段仅支持不含 import 的独立 Pine v6 指标"
        }
        val out = object : ByteArrayOutputStream() {
            fun clear() = buf.fill(0)
        }
        return try {
            Writer(DataOutputStream(out)).apply {
                flag(program.usesWallClock)
                flag(program.usesRightEdge)
                block(program.statements)
            }
            require(out.size() <= MAX_BYTES)
            out.toByteArray()
        } finally { out.clear() }
    }

    /** Call only after verifying both signature and authenticated encryption. */
    fun decode(bytes: ByteArray): PineProgram {
        require(bytes.size in 1..MAX_BYTES)
        val input = DataInputStream(ByteArrayInputStream(bytes))
        return with(Reader(input)) {
            val clock = flag()
            val edge = flag()
            val statements = block(0)
            require(input.available() == 0)
            PineProgram(statements, 6, clock, edge)
        }
    }

    private class Writer(val out: DataOutputStream) {
        fun flag(value: Boolean) = out.writeBoolean(value)
        fun int(value: Int) = out.writeInt(value)
        fun text(value: String) {
            val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
            int(bytes.size)
            out.write(bytes)
        }
        fun optional(value: String?) {
            flag(value != null)
            if (value != null) text(value)
        }
        fun maybe(e: PineExpr?) {
            flag(e != null)
            if (e != null) expr(e)
        }
        fun <T> list(items: List<T>, emit: (T) -> Unit) {
            int(items.size)
            items.forEach(emit)
        }
        fun block(body: List<PineStmt>) = list(body, ::stmt)
        fun stmt(s: PineStmt) {
            int(s.line)
            when (s) {
                is PineStmt.Declare -> {
                    out.writeByte(1); text(s.name); expr(s.initializer); flag(s.persistent)
                    optional(s.declaredType); flag(s.intrabar); optional(s.qualifier)
                }
                is PineStmt.Assign -> { out.writeByte(2); text(s.name); text(s.operator); expr(s.value) }
                is PineStmt.FieldAssign -> { out.writeByte(3); text(s.path); text(s.operator); expr(s.value) }
                is PineStmt.Evaluate -> { out.writeByte(4); expr(s.expression) }
                is PineStmt.TupleDeclare -> { out.writeByte(5); list(s.names, ::text); expr(s.initializer) }
                is PineStmt.Function -> {
                    require(s.library == null && !s.exported)
                    out.writeByte(6); text(s.name)
                    list(s.parameters) { p -> text(p.name); optional(p.type); optional(p.qualifier); maybe(p.default); int(p.line) }
                    block(s.body); flag(s.isMethod)
                }
                is PineStmt.Enum -> {
                    out.writeByte(7); text(s.name)
                    list(s.members) { m -> text(m.name); text(m.title); int(m.line) }
                }
                is PineStmt.TypeDef -> {
                    out.writeByte(8); text(s.name)
                    list(s.fields) { f -> text(f.name); text(f.type); maybe(f.default); int(f.line); flag(f.intrabar) }
                }
                is PineStmt.While -> { out.writeByte(9); expr(s.condition); block(s.body) }
                is PineStmt.Break -> out.writeByte(10)
                is PineStmt.Continue -> out.writeByte(11)
                is PineStmt.If -> { out.writeByte(12); expr(s.condition); block(s.thenBranch); block(s.elseBranch) }
                is PineStmt.Once -> { out.writeByte(13); maybe(s.condition); block(s.body) }
                is PineStmt.Switch -> {
                    out.writeByte(14); maybe(s.subject)
                    list(s.cases) { c -> maybe(c.condition); block(c.body); int(c.line) }
                }
                is PineStmt.For -> {
                    out.writeByte(15); text(s.variable); expr(s.from); expr(s.to); maybe(s.step); block(s.body)
                }
                is PineStmt.ForEach -> {
                    out.writeByte(16); text(s.variable); expr(s.collection); block(s.body); optional(s.indexVariable)
                }
            }
        }

        fun expr(e: PineExpr) {
            int(e.line)
            when (e) {
                is PineExpr.Literal -> when (val v = e.value) {
                    is Double -> {
                        require(e.numericKind == "int" || e.numericKind == "float")
                        out.writeByte(if (e.numericKind == "int") 1 else 2); out.writeDouble(v)
                    }
                    is Boolean -> { out.writeByte(3); flag(v) }
                    is String -> { out.writeByte(4); text(v) }
                    else -> throw IllegalArgumentException("不支持的字面量")
                }
                is PineExpr.ColorLiteral -> { out.writeByte(5); text(e.hex) }
                is PineExpr.Name -> { out.writeByte(6); text(e.path) }
                is PineExpr.Field -> { out.writeByte(7); expr(e.receiver); text(e.name) }
                is PineExpr.Unary -> { out.writeByte(8); text(e.operator); expr(e.value) }
                is PineExpr.Binary -> { out.writeByte(9); expr(e.left); text(e.operator); expr(e.right) }
                is PineExpr.Choose -> { out.writeByte(10); expr(e.condition); expr(e.yes); expr(e.no) }
                is PineExpr.Tuple -> { out.writeByte(11); list(e.values, ::expr) }
                is PineExpr.LoopValue -> { out.writeByte(12); stmt(e.loop) }
                is PineExpr.IfValue -> { out.writeByte(13); stmt(e.conditional) }
                is PineExpr.SwitchValue -> { out.writeByte(14); stmt(e.conditional) }
                is PineExpr.History -> { out.writeByte(15); expr(e.value); expr(e.offset); int(e.id) }
                is PineExpr.Call -> {
                    require(e.library == null)
                    out.writeByte(16); text(e.name)
                    list(e.arguments) { a -> optional(a.name); expr(a.value) }
                    int(e.id); flag(e.isMethod)
                }
            }
        }
    }

    private class Reader(val input: DataInputStream) {
        private var nodes = MAX_ELEMENTS
        private var items = MAX_ELEMENTS * 2
        private val calls = mutableSetOf<Int>()
        private val history = mutableSetOf<Int>()
        private fun int() = input.readInt()
        private fun tag() = input.readUnsignedByte()
        fun flag() = tag().also { require(it <= 1) } == 1
        private fun line() = int().also { require(it in 1..MAX_PINE_SOURCE_LENGTH) }
        private fun site(ids: MutableSet<Int>) = int().also { require(it in 0 until MAX_ELEMENTS && ids.add(it)) }
        private fun text(): String {
            val size = int()
            require(size in 0..minOf(input.available(), MAX_PINE_SOURCE_LENGTH * 4))
            return ByteArray(size).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
        }
        private fun optional() = if (flag()) text() else null
        private fun maybe(d: Int) = if (flag()) expr(d) else null
        private fun <T> list(read: () -> T): List<T> {
            val count = int()
            require(count in 0..minOf(items, MAX_ELEMENTS, input.available()))
            items -= count
            return List(count) { read() }
        }
        fun block(depth: Int): List<PineStmt> = list { stmt(depth) }
        private fun stmt(depth: Int): PineStmt {
            require(depth <= MAX_DEPTH && --nodes >= 0)
            val d = depth + 1
            val l = line()
            return when (tag()) {
                1 -> PineStmt.Declare(text(), expr(d), flag(), l, optional(), flag(), optional())
                2 -> PineStmt.Assign(text(), text(), expr(d), l)
                3 -> PineStmt.FieldAssign(text(), text(), expr(d), l)
                4 -> PineStmt.Evaluate(expr(d), l)
                5 -> PineStmt.TupleDeclare(list(::text), expr(d), l)
                6 -> PineStmt.Function(text(), list {
                    PineParameter(text(), optional(), optional(), maybe(d), line())
                }, block(d), l, flag())
                7 -> PineStmt.Enum(text(), list { PineEnumMember(text(), text(), line()) }, l)
                8 -> PineStmt.TypeDef(text(), list { PineTypeField(text(), text(), maybe(d), line(), flag()) }, l)
                9 -> PineStmt.While(expr(d), block(d), l)
                10 -> PineStmt.Break(l)
                11 -> PineStmt.Continue(l)
                12 -> PineStmt.If(expr(d), block(d), block(d), l)
                13 -> PineStmt.Once(maybe(d), block(d), l)
                14 -> PineStmt.Switch(maybe(d), list { PineStmt.SwitchCase(maybe(d), block(d), line()) }, l)
                15 -> PineStmt.For(text(), expr(d), expr(d), maybe(d), block(d), l)
                16 -> PineStmt.ForEach(text(), expr(d), block(d), l, optional())
                else -> throw IllegalArgumentException()
            }
        }
        private fun expr(depth: Int): PineExpr {
            require(depth <= MAX_DEPTH && --nodes >= 0)
            val d = depth + 1
            val l = line()
            return when (val type = tag()) {
                1, 2 -> PineExpr.Literal(input.readDouble().also { require(it.isFinite()) }, l).also {
                    it.numericKind = if (type == 1) "int" else "float"
                }
                3 -> PineExpr.Literal(flag(), l)
                4 -> PineExpr.Literal(text(), l)
                5 -> PineExpr.ColorLiteral(text(), l)
                6 -> PineExpr.Name(text(), l)
                7 -> PineExpr.Field(expr(d), text(), l)
                8 -> PineExpr.Unary(text(), expr(d), l)
                9 -> PineExpr.Binary(expr(d), text(), expr(d), l)
                10 -> PineExpr.Choose(expr(d), expr(d), expr(d), l)
                11 -> PineExpr.Tuple(list { expr(d) }, l)
                12 -> PineExpr.LoopValue(stmt(d).also {
                    require(it is PineStmt.While || it is PineStmt.For || it is PineStmt.ForEach)
                }, l)
                13 -> PineExpr.IfValue(stmt(d) as PineStmt.If, l)
                14 -> PineExpr.SwitchValue(stmt(d) as PineStmt.Switch, l)
                15 -> PineExpr.History(expr(d), expr(d), l, site(history))
                16 -> PineExpr.Call(text(), list { PineArg(optional(), expr(d)) }, site(calls), l, flag())
                else -> throw IllegalArgumentException()
            }
        }
    }
}
