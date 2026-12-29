package com.unitrading.chart.pine

internal enum class PineTablePosition {
    TOP_LEFT, TOP_CENTER, TOP_RIGHT, MIDDLE_LEFT, MIDDLE_CENTER, MIDDLE_RIGHT, BOTTOM_LEFT, BOTTOM_CENTER, BOTTOM_RIGHT
}

private fun PineArgs.tablePosition(): PineTablePosition {
    val value = text("position")
    return PineTablePosition.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
        ?: error("参数 position 的表格位置无效")
}

internal data class PineTableCell(
    val text: String, val color: Int?, val background: Int?, val size: Int,
    val horizontal: PineTextAlign, val vertical: PineTextVertical, val width: Float, val height: Float,
    val tooltip: String = "", val monospace: Boolean = false, val textFormatting: Int = 0,
)

private val defaultPineTableCell = PineTableCell(
    "", 0xFF131722.toInt(), null, 14, PineTextAlign.CENTER, PineTextVertical.CENTER, 0f, 0f,
)

private fun PineArgs.cellExtent(name: String): Float {
    val extent = number(name, 0.0)
    if (extent.isNaN()) return 0f
    if (extent !in 0.0..100.0) error("参数 $name 必须在 0–100 之间")
    return extent.toFloat()
}

private fun PineArgs.cellTextSize(): Int = when (this["text_size"]) {
    "auto" -> 0
    "tiny" -> 8
    "small" -> 10
    "normal" -> defaultPineTableCell.size
    "large" -> 20
    "huge" -> 36
    else -> namedSize("text_size") ?: integer("text_size", defaultPineTableCell.size, 0, Int.MAX_VALUE)
}

internal data class PineTableRegion(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(column: Int, row: Int) = column in left..right && row in top..bottom
    fun overlaps(other: PineTableRegion) = left <= other.right && other.left <= right && top <= other.bottom && other.top <= bottom
}

internal data class PineTable(
    val position: PineTablePosition, val columns: Int, val rows: Int, val background: Int?,
    val frameColor: Int?, val frameWidth: Int, val borderColor: Int?, val borderWidth: Int,
    val cells: Map<Int, PineTableCell> = emptyMap(), val merges: List<PineTableRegion> = emptyList(),
)

internal data class PineTableRef(val id: Int)

internal val pineTableSignatures = mapOf(
    "table.new" to pineSignature(3, "position", "columns", "rows", "bgcolor", "frame_color", "frame_width", "border_color", "border_width", "force_overlay"),
    "table.cell" to pineSignature(3, "table_id", "column", "row", "text", "width", "height", "text_color", "text_halign", "text_valign", "text_size", "bgcolor", "tooltip", "text_font_family", "text_formatting"),
    "table.cell_set_text_font_family" to pineSignature(4, "table_id", "column", "row", "text_font_family"),
    "table.cell_set_text_formatting" to pineSignature(3, "table_id", "column", "row", "text_formatting"),
    "table.cell_set_tooltip" to pineSignature(3, "table_id", "column", "row", "tooltip"),
    "table.cell_set_text" to pineSignature(3, "table_id", "column", "row", "text"),
    "table.cell_set_bgcolor" to pineSignature(3, "table_id", "column", "row", "bgcolor"),
    "table.cell_set_width" to pineSignature(3, "table_id", "column", "row", "width"),
    "table.cell_set_height" to pineSignature(3, "table_id", "column", "row", "height"),
    "table.cell_set_text_color" to pineSignature(3, "table_id", "column", "row", "text_color"),
    "table.cell_set_text_halign" to pineSignature(3, "table_id", "column", "row", "text_halign"),
    "table.cell_set_text_valign" to pineSignature(3, "table_id", "column", "row", "text_valign"),
    "table.cell_set_text_size" to pineSignature(3, "table_id", "column", "row", "text_size"),
    "table.clear" to pineSignature(3, "table_id", "start_column", "start_row", "end_column", "end_row"),
    "table.merge_cells" to pineSignature(5, "table_id", "start_column", "start_row", "end_column", "end_row"),
    "table.delete" to pineSignature(1, "table_id"),
    "table.set_position" to pineSignature(2, "table_id", "position"),
    "table.set_bgcolor" to pineSignature(1, "table_id", "bgcolor"),
    "table.set_frame_color" to pineSignature(1, "table_id", "frame_color"),
    "table.set_frame_width" to pineSignature(1, "table_id", "frame_width"),
    "table.set_border_color" to pineSignature(1, "table_id", "border_color"),
    "table.set_border_width" to pineSignature(1, "table_id", "border_width"),
)

internal class PineTables(private val overlay: Boolean) {
    private data class Entry(val onPrice: Boolean, var table: PineTable,
        val cells: MutableMap<Int, PineTableCell> = mutableMapOf(), val merges: MutableList<PineTableRegion> = mutableListOf())

    private var nextId = 0
    private val entries = mutableMapOf<Int, Entry>()

    fun ids(): List<PineTableRef> = entries.keys.map(::PineTableRef)

    fun hasReference(ref: PineTableRef): Boolean = ref.id in entries

    fun checkpoint() = PineTables(overlay).also { copy ->
        copy.nextId = nextId
        entries.forEach { (id, entry) ->
            copy.entries[id] = entry.copy(cells = entry.cells.toMutableMap(), merges = entry.merges.toMutableList())
        }
    }

    fun snapshot(onPrice: Boolean): List<PineTable> = entries.values
        .filter { it.onPrice == onPrice && it.cells.isNotEmpty() }
        .associateBy { it.table.position }.values
        .map { it.table.copy(cells = it.cells.toMap(), merges = it.merges.toList()) }

    fun call(name: String, args: PineArgs, charge: (Int) -> Unit): Any? {
        if (name == "table.new") {
            if (entries.size >= 9) args.error("每个脚本最多创建 9 个表格")
            val columns = args.integer("columns", 1, 1, 32)
            val rows = args.integer("rows", 1, 1, 128)
            if (columns * rows + entries.values.sumOf { it.table.columns * it.table.rows } > 1024)
                args.error("每个脚本的表格总容量不能超过 1024 个单元格")
            val id = nextId++
            entries[id] = Entry(overlay || args.bool("force_overlay"), PineTable(
                args.tablePosition(), columns, rows, args.color("bgcolor"),
                args.color("frame_color", 0xFF808080.toInt()), args.integer("frame_width", 0, 0, 20),
                args.color("border_color", 0xFF808080.toInt()), args.integer("border_width", 0, 0, 20)))
            return PineTableRef(id)
        }
        val ref = args["table_id"] as? PineTableRef ?: args.error("需要 table 引用")
        if (name == "table.delete") {
            entries.remove(ref.id)
            return null
        }
        val entry = entries[ref.id] ?: args.error("表格已删除")
        val table = entry.table
        when (name) {
            "table.set_position" -> entry.table = table.copy(position = args.tablePosition())
            "table.set_bgcolor" -> entry.table = table.copy(background = args.color("bgcolor"))
            "table.set_frame_color" -> entry.table = table.copy(frameColor = args.color("frame_color"))
            "table.set_frame_width" -> entry.table = table.copy(frameWidth = args.integer("frame_width", 0, 0, 20))
            "table.set_border_color" -> entry.table = table.copy(borderColor = args.color("border_color"))
            "table.set_border_width" -> entry.table = table.copy(borderWidth = args.integer("border_width", 0, 0, 20))
            "table.cell", "table.cell_set_tooltip", "table.cell_set_text", "table.cell_set_bgcolor",
            "table.cell_set_text_font_family", "table.cell_set_text_formatting", "table.cell_set_text_color",
            "table.cell_set_width", "table.cell_set_height", "table.cell_set_text_size",
            "table.cell_set_text_halign", "table.cell_set_text_valign" -> {
                val column = args.integer("column", 0, 0, table.columns - 1)
                val row = args.integer("row", 0, 0, table.rows - 1)
                val index = row * table.columns + column
                val cell = entry.cells[index] ?: defaultPineTableCell
                // Omitting the new value resets just that field to the local cell default.
                // An explicit na for a color clears it, including the foreground.
                entry.cells[index] = when (name) {
                    "table.cell_set_tooltip" -> cell.copy(tooltip = args.text("tooltip").take(MAX_PINE_STRING))
                    "table.cell_set_text" -> cell.copy(text = args.text("text").take(MAX_PINE_TEXT))
                    "table.cell_set_bgcolor" -> cell.copy(background = args.color("bgcolor"))
                    "table.cell_set_text_font_family" -> cell.copy(monospace = args.monospace())
                    "table.cell_set_text_formatting" -> cell.copy(textFormatting = args.textFormatting())
                    "table.cell_set_text_color" -> cell.copy(color = args.color("text_color", defaultPineTableCell.color))
                    "table.cell_set_width" -> cell.copy(width = args.cellExtent("width"))
                    "table.cell_set_height" -> cell.copy(height = args.cellExtent("height"))
                    "table.cell_set_text_size" -> cell.copy(size = args.cellTextSize())
                    "table.cell_set_text_halign" -> cell.copy(horizontal = args.textHorizontal("text_halign", defaultPineTableCell.horizontal))
                    "table.cell_set_text_valign" -> cell.copy(vertical = args.textVertical())
                    else -> PineTableCell(
                        args.text("text").take(MAX_PINE_TEXT), args.color("text_color", defaultPineTableCell.color),
                        args.color("bgcolor"), args.cellTextSize(),
                        args.textHorizontal("text_halign", defaultPineTableCell.horizontal), args.textVertical(),
                        args.cellExtent("width"), args.cellExtent("height"),
                        args.text("tooltip").take(MAX_PINE_STRING), args.monospace(), args.textFormatting(),
                    )
                }
            }
            "table.clear", "table.merge_cells" -> {
                val left = args.integer("start_column", 0, 0, table.columns - 1)
                val top = args.integer("start_row", 0, 0, table.rows - 1)
                val right = args.integer("end_column", left, left, table.columns - 1)
                val bottom = args.integer("end_row", top, top, table.rows - 1)
                val region = PineTableRegion(left, top, right, bottom)
                charge((right - left + 1) * (bottom - top + 1))
                if (name == "table.clear") {
                    for (row in top..bottom) for (column in left..right) entry.cells.remove(row * table.columns + column)
                } else if (region !in entry.merges) {
                    if (entry.merges.any(region::overlaps)) args.error("合并区域与已有合并区域重叠")
                    entry.merges.add(region)
                }
            }
        }
        return null
    }
}
