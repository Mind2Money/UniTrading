package com.unitrading.chart.pine

private const val MAX_OBJECTS_PER_KIND = 500
private const val MAX_TIME_MS = 9_007_199_254_740_991.0 // Largest exactly representable safe integer.

internal val pineObjectSignatures: Map<String, PineSignature> = buildMap {
    for (kind in listOf("line", "label", "box", "polyline")) put(kind, pineSignature(1, "x"))
    put("line.new", pineSignature(4, "x1", "y1", "x2", "y2", "xloc", "extend", "color", "style", "width", "force_overlay"))
    put("label.new", PineSignature(2,
        "x y text xloc yloc color style textcolor size textalign tooltip text_font_family force_overlay text_formatting".split(' ')))
    put("box.new", PineSignature(4,
        "left top right bottom border_color border_width border_style extend xloc bgcolor text text_size text_color text_halign text_valign text_wrap text_font_family force_overlay text_formatting".split(' ')))
    put("polyline.new", pineSignature(1, "points", "curved", "closed", "xloc", "line_color", "fill_color",
        "line_style", "line_width", "force_overlay"))
    put("linefill", pineSignature(1, "x"))
    put("linefill.new", pineSignature(3, "line1", "line2", "color"))

    fun member(namespace: String, name: String, vararg parameters: String) {
        put("$namespace.$name", pineSignature(1 + parameters.size, "id", *parameters))
    }
    for (namespace in listOf("line", "label", "box")) {
        member(namespace, "copy")
        member(namespace, "delete")
    }
    member("polyline", "delete")
    member("linefill", "delete")
    member("linefill", "set_color", "color")
    member("linefill", "get_line1")
    member("linefill", "get_line2")
    for (coordinate in listOf("x1", "y1", "x2", "y2")) {
        member("line", "get_$coordinate")
        member("line", "set_$coordinate", coordinate.take(1))
    }
    for (property in listOf("extend", "color", "style", "width")) member("line", "set_$property", property)
    member("line", "set_xy1", "x", "y")
    member("line", "set_xy2", "x", "y")
    member("line", "set_first_point", "point")
    member("line", "set_second_point", "point")
    member("line", "set_xloc", "x1", "x2", "xloc")
    member("line", "get_price", "x")

    for (property in listOf("x", "y", "text")) member("label", "get_$property")
    for (property in listOf("x", "y", "yloc", "text", "color", "style", "textcolor", "size")) {
        member("label", "set_$property", property)
    }
    member("label", "set_xy", "x", "y")
    member("label", "set_xloc", "x", "xloc")
    member("label", "set_tooltip", "tooltip")
    member("label", "set_textalign", "textalign")
    member("label", "set_text_font_family", "text_font_family")
    put("label.set_text_formatting", pineSignature(1, "id", "text_formatting"))
    member("label", "set_point", "point")

    for (coordinate in listOf("left", "top", "right", "bottom")) {
        member("box", "get_$coordinate")
        member("box", "set_$coordinate", coordinate)
    }
    member("box", "set_lefttop", "left", "top")
    member("box", "set_rightbottom", "right", "bottom")
    member("box", "set_top_left_point", "point")
    member("box", "set_bottom_right_point", "point")
    member("box", "set_xloc", "left", "right", "xloc")
    member("box", "set_extend", "extend")
    member("box", "set_border_color", "color")
    member("box", "set_border_style", "style")
    member("box", "set_border_width", "width")
    member("box", "set_bgcolor", "color")
    member("box", "set_text", "text")
    member("box", "set_text_color", "text_color")
    member("box", "set_text_halign", "text_halign")
    member("box", "set_text_valign", "text_valign")
    member("box", "set_text_size", "text_size")
    member("box", "set_text_wrap", "text_wrap")
    member("box", "set_text_font_family", "text_font_family")
    put("box.set_text_formatting", pineSignature(1, "id", "text_formatting"))
}

internal val pinePointDrawingSignatures = mapOf(
    "line.new" to listOf("first_point", "second_point"),
    "label.new" to listOf("point"),
    "box.new" to listOf("top_left", "bottom_right"),
).mapValues { (name, points) ->
    val numeric = pineObjectSignatures.getValue(name)
    PineSignature(points.size, points + numeric.parameters.drop(numeric.required), numeric.unsupported)
}

internal val pineDrawingEnumerations = setOf("box.all", "label.all", "line.all", "polyline.all", "linefill.all", "table.all")
internal val pineDrawingConstructors = setOf("line.new", "label.new", "box.new", "polyline.new", "linefill.new", "table.new")

internal class PineObjects(lineLimit: Int, labelLimit: Int, boxLimit: Int, polylineLimit: Int) {
    private enum class Kind(val namespace: String) { LINE("line"), LABEL("label"), BOX("box"), POLYLINE("polyline") }

    // History carries only the handle, not the drawing. Identity also isolates replay instances.
    private class Ref(val id: Long, val kind: Kind)
    private class FillRef(val pair: Pair<Ref, Ref>)
    private data class Fill(val ref: FillRef, val first: Ref, val second: Ref, val color: Int?)

    private val limits = listOf(lineLimit, labelLimit, boxLimit, polylineLimit).map { it.coerceIn(0, MAX_OBJECTS_PER_KIND) }
    private val objects = List(Kind.entries.size) { linkedMapOf<Ref, PineDrawing>() }
    private val fills = linkedMapOf<Pair<Ref, Ref>, Fill>()
    private val lines get() = objects[Kind.LINE.ordinal]
    private var nextId = 0L

    /** Drawing values are immutable; retain reference identity when cloning a committed bar. */
    fun checkpoint(): PineObjects = PineObjects(limits[0], limits[1], limits[2], limits[3]).also { copy ->
        copy.nextId = nextId
        objects.forEachIndexed { index, values -> copy.objects[index].putAll(values) }
        copy.fills.putAll(fills)
    }

    fun isReference(namespace: String, value: Any?): Boolean =
        if (namespace == "linefill") value is FillRef else value is Ref && value.kind.namespace == namespace
    fun ids(namespace: String): List<Any?> = if (namespace == "linefill") fills.values.map { it.ref }
        else objects[Kind.entries.first { it.namespace == namespace }.ordinal].keys.toList()

    fun call(name: String, args: PineArgs, overlay: Boolean, records: PineRecords, charge: (Int) -> Unit): Any? {
        if (name !in pineObjectSignatures) args.error("不支持的绘图对象函数 $name")
        if ('.' !in name) {
            val value = args["x"]
            if (pineNa(value)) return null
            if (!isReference(name, value)) args.error("需要 $name 对象或 na")
            return value
        }
        val namespace = name.substringBefore('.')
        val operation = name.substringAfter('.')
        if (namespace == "linefill") return fill(operation, args)
        val kind = Kind.entries.first { it.namespace == namespace }
        if (operation == "new") return add(kind, create(kind, args, args.bool("force_overlay") || overlay, records, charge))

        val id = args["id"]
        if (pineNa(id)) return null
        if (id !is Ref || id.kind != kind) args.error("参数 id 需要 ${kind.namespace} 对象")
        val current = objects[kind.ordinal]
        val drawing = current[id] ?: return null
        return when (operation) {
            "delete" -> { remove(current, id); null }
            "copy" -> add(kind, drawing) // Drawings are immutable; setters replace the value for one ID only.
            else -> {
                val result = when (drawing) {
                    is PineDrawing.Line -> line(operation, args, drawing, records)
                    is PineDrawing.Label -> label(operation, args, drawing, records)
                    is PineDrawing.Box -> box(operation, args, drawing, records)
                    is PineDrawing.Polyline -> args.error("不支持的绘图对象函数 $name")
                    is PineDrawing.LineFill -> error("linefill 应由独立的对象集合处理")
                }
                if (result is PineDrawing) {
                    current[id] = result
                    null
                } else result
            }
        }
    }

    fun snapshot(): List<PineDrawing> = buildList {
        for (fill in fills.values) {
            val first = lines[fill.first] as? PineDrawing.Line ?: continue
            val second = lines[fill.second] as? PineDrawing.Line ?: continue
            if (fill.color != null && first.onPrice == second.onPrice && first.visible() && second.visible()) {
                add(PineDrawing.LineFill(first, second, fill.color))
            }
        }
        addAll(objects.asSequence().flatMap { it.asSequence() }
            .filter { it.value.visible() }.sortedBy { it.key.id }.map { it.value }.asIterable())
    }

    private fun fill(operation: String, args: PineArgs): Any? {
        if (operation == "new") {
            fun lineRef(name: String): Ref? {
                val value = args[name]
                if (pineNa(value)) return null
                if (value !is Ref || value.kind != Kind.LINE) args.error("参数 $name 需要 line 对象")
                return value.takeIf { it in lines }
            }
            val first = lineRef("line1") ?: return null
            val second = lineRef("line2") ?: return null
            if (first === second) return null
            val pair = if (first.id < second.id) first to second else second to first
            val ref = FillRef(pair)
            val color = args.color("color")
            fills.remove(pair)
            if (fills.size == MAX_OBJECTS_PER_KIND) fills.remove(fills.keys.first())
            fills[pair] = Fill(ref, first, second, color)
            return ref
        }
        val value = args["id"]
        if (pineNa(value)) return null
        if (value !is FillRef) args.error("参数 id 需要 linefill 对象")
        val fill = fills[value.pair]?.takeIf { it.ref === value } ?: return null
        return when (operation) {
            "get_line1" -> fill.first
            "get_line2" -> fill.second
            "set_color" -> { fills[value.pair] = fill.copy(color = args.color("color")); null }
            "delete" -> { fills.remove(value.pair); null }
            else -> args.error("不支持的绘图对象函数 linefill.$operation")
        }
    }

    private fun remove(current: MutableMap<Ref, PineDrawing>, id: Ref) {
        current.remove(id)
        if (id.kind == Kind.LINE) fills.keys.removeAll { (first, second) -> first === id || second === id }
    }

    private fun add(kind: Kind, drawing: PineDrawing): Ref {
        val id = Ref(++nextId, kind)
        val limit = limits[kind.ordinal]
        if (limit > 0) {
            val current = objects[kind.ordinal]
            if (current.size == limit) remove(current, current.keys.first())
            current[id] = drawing
        }
        return id
    }

    private fun create(kind: Kind, args: PineArgs, onPrice: Boolean, records: PineRecords, charge: (Int) -> Unit): PineDrawing = with(args) {
        val byTime = byTime()
        fun coordinate(point: String, x: String, y: String) =
            if (has(point)) records.pointCoordinates(this[point], byTime, line) else PinePolylineVertex(number(x), number(y))
        when (kind) {
            Kind.LINE -> {
                val first = coordinate("first_point", "x1", "y1")
                val second = coordinate("second_point", "x2", "y2")
                PineDrawing.Line(first.x, first.y, second.x, second.y, byTime,
                    enum("extend", PineExtend.NONE), color("color", PINE_BLUE), lineStroke("style"),
                    integer("width", 1, 1, 100).toFloat(), onPrice, lineArrows("style"))
            }
            Kind.LABEL -> {
                val point = coordinate("point", "x", "y")
                PineDrawing.Label(point.x, point.y, byTime, labelLocation(), labelStyle(),
                    color("color", PINE_BLUE), text("text").take(MAX_PINE_TEXT), color("textcolor", PINE_WHITE), labelSize(), onPrice,
                    text("tooltip").take(MAX_PINE_STRING), textHorizontal("textalign", PineTextAlign.CENTER), monospace(), textFormatting())
            }
            Kind.BOX -> {
                val first = coordinate("top_left", "left", "top")
                val second = coordinate("bottom_right", "right", "bottom")
                PineDrawing.Box(first.x, first.y, second.x, second.y, byTime, enum("extend", PineExtend.NONE),
                    color("border_color", PINE_BLUE), stroke("border_style"), integer("border_width", 1, 0, 100).toFloat(),
                    color("bgcolor", PINE_BLUE), text("text").take(MAX_PINE_TEXT), color("text_color", 0xFF363A45.toInt()),
                    onPrice, textSize("text_size"), textHorizontal("text_halign", PineTextAlign.CENTER), textVertical(),
                    monospace(), textFormatting(), wrapText())
            }
            Kind.POLYLINE -> {
                val points = this["points"] as? PineArray ?: error("polyline.new 需要 array<chart.point>")
                if (points.type != "chart.point") error("polyline.new 需要 array<chart.point>")
                charge(points.values.size)
                val vertices = points.values.mapNotNull {
                    val point = records.pointCoordinates(it, byTime, line)
                    point.takeIf { it.x.validX(byTime) && it.y.isFinite() }
                }
                PineDrawing.Polyline(vertices, byTime, bool("curved"), bool("closed"), color("line_color", PINE_BLUE),
                    color("fill_color"), lineStroke("line_style"), integer("line_width", 1, 1, 100).toFloat(), onPrice, lineArrows("line_style"))
            }
        }
    }

    private fun line(op: String, args: PineArgs, d: PineDrawing.Line, records: PineRecords): Any = with(args) {
        when (op) {
            "get_x1" -> d.x1
            "get_y1" -> d.y1
            "get_x2" -> d.x2
            "get_y2" -> d.y2
            "get_price" -> linePrice(d)
            "set_x1" -> d.copy(x1 = number("x"))
            "set_y1" -> d.copy(y1 = number("y"))
            "set_x2" -> d.copy(x2 = number("x"))
            "set_y2" -> d.copy(y2 = number("y"))
            "set_xy1" -> d.copy(x1 = number("x"), y1 = number("y"))
            "set_xy2" -> d.copy(x2 = number("x"), y2 = number("y"))
            "set_first_point" -> records.pointCoordinates(this["point"], d.byTime, line).let { d.copy(x1 = it.x, y1 = it.y) }
            "set_second_point" -> records.pointCoordinates(this["point"], d.byTime, line).let { d.copy(x2 = it.x, y2 = it.y) }
            "set_xloc" -> d.copy(x1 = number("x1"), x2 = number("x2"), byTime = byTime())
            "set_extend" -> d.copy(extend = enum("extend", PineExtend.NONE))
            "set_color" -> d.copy(color = color("color"))
            "set_style" -> d.copy(pattern = lineStroke("style"), arrows = lineArrows("style"))
            "set_width" -> d.copy(width = integer("width", 1, 1, 100).toFloat())
            else -> error("不支持的绘图对象函数 line.$op")
        }
    }

    private fun label(op: String, args: PineArgs, d: PineDrawing.Label, records: PineRecords): Any = with(args) {
        when (op) {
            "get_x" -> d.x
            "get_y" -> d.y
            "get_text" -> d.text
            "set_x" -> d.copy(x = number("x"))
            "set_y" -> d.copy(y = number("y"))
            "set_xy" -> d.copy(x = number("x"), y = number("y"))
            "set_point" -> records.pointCoordinates(this["point"], d.byTime, line).let { d.copy(x = it.x, y = it.y) }
            "set_xloc" -> d.copy(x = number("x"), byTime = byTime())
            "set_yloc" -> d.copy(location = labelLocation())
            "set_text" -> d.copy(text = text("text").take(MAX_PINE_TEXT))
            "set_color" -> d.copy(color = color("color"))
            "set_style" -> d.copy(shape = labelStyle())
            "set_textcolor" -> d.copy(textColor = color("textcolor"))
            "set_size" -> d.copy(size = labelSize())
            "set_tooltip" -> d.copy(tooltip = text("tooltip").take(MAX_PINE_STRING))
            "set_textalign" -> d.copy(textAlign = textHorizontal("textalign", PineTextAlign.CENTER))
            "set_text_font_family" -> d.copy(monospace = monospace())
            "set_text_formatting" -> d.copy(textFormatting = textFormatting())
            else -> error("不支持的绘图对象函数 label.$op")
        }
    }

    private fun box(op: String, args: PineArgs, d: PineDrawing.Box, records: PineRecords): Any = with(args) {
        when (op) {
            "get_left" -> d.left
            "get_top" -> d.top
            "get_right" -> d.right
            "get_bottom" -> d.bottom
            "set_left" -> d.copy(left = number("left"))
            "set_top" -> d.copy(top = number("top"))
            "set_right" -> d.copy(right = number("right"))
            "set_bottom" -> d.copy(bottom = number("bottom"))
            "set_lefttop" -> d.copy(left = number("left"), top = number("top"))
            "set_rightbottom" -> d.copy(right = number("right"), bottom = number("bottom"))
            "set_top_left_point" -> records.pointCoordinates(this["point"], d.byTime, line).let { d.copy(left = it.x, top = it.y) }
            "set_bottom_right_point" -> records.pointCoordinates(this["point"], d.byTime, line).let { d.copy(right = it.x, bottom = it.y) }
            "set_xloc" -> d.copy(left = number("left"), right = number("right"), byTime = byTime())
            "set_extend" -> d.copy(extend = enum("extend", PineExtend.NONE))
            "set_border_color" -> d.copy(border = color("color"))
            "set_border_style" -> d.copy(borderPattern = stroke("style"))
            "set_border_width" -> d.copy(borderWidth = integer("width", 1, 0, 100).toFloat())
            "set_bgcolor" -> d.copy(background = color("color"))
            "set_text" -> d.copy(text = text("text").take(MAX_PINE_TEXT))
            "set_text_color" -> d.copy(textColor = color("text_color"))
            "set_text_halign" -> d.copy(textAlign = textHorizontal("text_halign", PineTextAlign.CENTER))
            "set_text_valign" -> d.copy(textVertical = textVertical())
            "set_text_size" -> d.copy(textSize = textSize("text_size"))
            "set_text_wrap" -> d.copy(wrapText = wrapText())
            "set_text_font_family" -> d.copy(monospace = monospace())
            "set_text_formatting" -> d.copy(textFormatting = textFormatting())
            else -> error("不支持的绘图对象函数 box.$op")
        }
    }
}

internal val pineSizeOptions = mapOf("tiny" to 8, "small" to 10, "normal" to 12, "large" to 16, "huge" to 20, "auto" to 12)

internal fun PineArgs.namedSize(name: String): Int? {
    val size = this[name] as? String ?: return null
    return pineSizeOptions[size] ?: error("参数 $name 的字号无效")
}

internal val pineLabelStyles = PineShape.entries.associateBy {
    when {
        it == PineShape.TEXT -> "none"
        it == PineShape.TEXT_OUTLINE -> "text_outline"
        it.name.startsWith("LABEL_") -> it.name.lowercase()
        else -> it.name.lowercase().replace("_", "")
    }
}

private fun PineArgs.labelStyle(): PineShape =
    (this["style"] as? String)?.let { pineLabelStyles[it] ?: error("参数 style 的标签样式无效") }
        ?: enum("style", PineShape.LABEL_DOWN)

internal fun PineArgs.textHorizontal(name: String, default: PineTextAlign): PineTextAlign {
    if (!has(name)) return default
    val value = text(name)
    return PineTextAlign.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: error("参数 $name 的对齐方式无效")
}

internal fun PineArgs.textVertical(): PineTextVertical {
    if (!has("text_valign")) return PineTextVertical.CENTER
    val value = text("text_valign")
    return PineTextVertical.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: error("参数 text_valign 的对齐方式无效")
}

private fun PineArgs.wrapText(): Boolean = when (text("text_wrap", "none")) {
    "none" -> false
    "auto" -> true
    else -> error("text_wrap 需要 text.wrap_none 或 text.wrap_auto")
}

private fun PineArgs.byTime() = enum("xloc", PineXloc.BAR_INDEX) == PineXloc.BAR_TIME

private fun PineArgs.lineArrows(name: String): PineLineArrows = when (this[name]) {
    "arrow_left" -> PineLineArrows.LEFT
    "arrow_right" -> PineLineArrows.RIGHT
    "arrow_both" -> PineLineArrows.BOTH
    else -> PineLineArrows.NONE
}

private fun PineArgs.lineStroke(name: String): PineStroke =
    if (lineArrows(name) == PineLineArrows.NONE) stroke(name) else PineStroke.SOLID

internal fun PineArgs.textFormatting(): Int {
    if (!has("text_formatting")) return 0
    return (this["text_formatting"] as? PineTextFormatting)?.bits ?: error("text_formatting 需要 text.format_* 选项")
}

internal fun PineArgs.monospace(): Boolean = when (text("text_font_family", "default")) {
    "default" -> false
    "monospace" -> true
    else -> error("字体需要 font.family_default 或 font.family_monospace")
}

private fun PineArgs.labelLocation(): PineLocation = when (val location = enum("yloc", PineLocation.ABSOLUTE)) {
    PineLocation.TOP, PineLocation.BOTTOM -> error("参数 yloc 需要 yloc.price、yloc.abovebar 或 yloc.belowbar")
    else -> location
}

private fun PineArgs.labelSize(): Float {
    return textSize("size")
}

private fun PineArgs.textSize(name: String): Float {
    val size = namedSize(name)?.toDouble() ?: number(name, 12.0)
    if (size !in 0.0..100.0) error("参数 $name 必须在 0–100 之间")
    return if (size == 0.0) 12f else size.toFloat()
}

private fun PineArgs.linePrice(line: PineDrawing.Line): Double {
    if (line.byTime) error("line.get_price 仅支持 xloc.bar_index")
    val x = number("x")
    if (!line.visible() || line.x1 == line.x2 || !x.validX(false)) return Double.NaN
    val t = (x - line.x1) / (line.x2 - line.x1)
    val y = when {
        line.y1 == line.y2 -> line.y1
        t in 0.0..1.0 -> line.y1 * (1.0 - t) + line.y2 * t
        else -> line.y1 + (line.y2 - line.y1) * t
    }
    return y.takeIf { it.isFinite() } ?: Double.NaN
}

// Keep coordinates representable without indexing or allocating a series by script-provided x.
private fun Double.validX(byTime: Boolean) = if (byTime) {
    this in -MAX_TIME_MS..MAX_TIME_MS
} else {
    this in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()
}

private fun PineDrawing.visible(): Boolean = when (this) {
    is PineDrawing.Line -> x1.validX(byTime) && x2.validX(byTime) && y1.isFinite() && y2.isFinite() && (x1 != x2 || y1 != y2)
    is PineDrawing.LineFill -> first.visible() && second.visible()
    is PineDrawing.Box -> left.validX(byTime) && right.validX(byTime) && top.isFinite() && bottom.isFinite()
    // For bar-relative labels the renderer resolves the candle and does not need an explicit price.
    is PineDrawing.Label -> x.validX(byTime) && (location != PineLocation.ABSOLUTE || y.isFinite())
    is PineDrawing.Polyline -> vertices.size >= 2
}
