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
    val horizontal: PineTextAlign, val vertical: PineTextVertical, val width: Int, val height: Int,
    val tooltip: String = "", val monospace: Boolean = false, val textFormatting: Int = 0,
)

private val defaultPineTableCell = PineTableCell(
    "", 0xFF131722.toInt(), null, 12, PineTextAlign.CENTER, PineTextVertical.CENTER, 0, 0,
)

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
    "table.cell_set_text_formatting" to pineSignature(4, "table_id", "column", "row", "text_formatting"),
    "table.cell_set_tooltip" to pineSignature(4, "table_id", "column", "row", "tooltip"),
    "table.cell_set_text" to pineSignature(4, "table_id", "column", "row", "text"),
    "table.cell_set_bgcolor" to pineSignature(4, "table_id", "column", "row", "bgcolor"),
    "table.clear" to pineSignature(3, "table_id", "start_column", "start_row", "end_column", "end_row"),
    "table.merge_cells" to pineSignature(5, "table_id", "start_column", "start_row", "end_column", "end_row"),
    "table.delete" to pineSignature(1, "table_id"),
    "table.set_position" to pineSignature(2, "table_id", "position"),
)

internal class PineTables(private val overlay: Boolean) {
    private data class Entry(val onPrice: Boolean, var table: PineTable,
        val cells: MutableMap<Int, PineTableCell> = mutableMapOf(), val merges: MutableList<PineTableRegion> = mutableListOf())

    private var nextId = 0
    private val entries = mutableMapOf<Int, Entry>()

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
            "table.cell", "table.cell_set_tooltip", "table.cell_set_text", "table.cell_set_bgcolor",
            "table.cell_set_text_font_family", "table.cell_set_text_formatting" -> {
                val column = args.integer("column", 0, 0, table.columns - 1)
                val row = args.integer("row", 0, 0, table.rows - 1)
                val index = row * table.columns + column
                val cell = entry.cells[index] ?: defaultPineTableCell
                entry.cells[index] = when (name) {
                    "table.cell_set_tooltip" -> cell.copy(tooltip = args.text("tooltip").take(MAX_PINE_STRING))
                    "table.cell_set_text" -> cell.copy(text = args.text("text").take(MAX_PINE_TEXT))
                    "table.cell_set_bgcolor" -> cell.copy(background = args.color("bgcolor"))
                    "table.cell_set_text_font_family" -> cell.copy(monospace = args.monospace())
                    "table.cell_set_text_formatting" -> cell.copy(textFormatting = args.textFormatting())
                    else -> PineTableCell(
                        args.text("text").take(MAX_PINE_TEXT), args.color("text_color", defaultPineTableCell.color),
                        args.color("bgcolor"), args.namedSize("text_size") ?: args.integer("text_size", defaultPineTableCell.size, 1, 96),
                        args.textHorizontal("text_halign", defaultPineTableCell.horizontal), args.textVertical(),
                        args.integer("width", 0, 0, 100), args.integer("height", 0, 0, 100),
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
