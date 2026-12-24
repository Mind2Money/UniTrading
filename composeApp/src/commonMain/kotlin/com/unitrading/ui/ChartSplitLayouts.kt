package com.unitrading.ui

import androidx.compose.ui.geometry.Rect

internal sealed interface ChartLayoutPane {
    data object Cell : ChartLayoutPane

    data class Split(
        val sideBySide: Boolean,
        val first: ChartLayoutPane,
        val second: ChartLayoutPane,
        val fraction: Float = .5f,
        val savedId: String? = null,
    ) : ChartLayoutPane {
        fun bounds(content: Rect): Pair<Rect, Rect> =
            if (sideBySide) {
                val x = content.left + content.width * fraction
                content.copy(right = x) to content.copy(left = x)
            } else {
                val y = content.top + content.height * fraction
                content.copy(bottom = y) to content.copy(top = y)
            }
    }
}

internal const val PHONE_MAX_CHARTS = 3

/** Phone preferences store the number of panes. Reflow them without rewriting a synced desktop layout. */
internal fun phoneChartLayout(count: Int, landscape: Boolean): ChartSplitLayout = when (count) {
    1 -> ChartSplitLayout.SINGLE
    2 -> if (landscape) ChartSplitLayout.TWO_COLUMNS else ChartSplitLayout.TWO_ROWS
    else -> if (landscape) ChartSplitLayout.THREE_COLUMNS else ChartSplitLayout.THREE_ROWS
}

private val cell = ChartLayoutPane.Cell
private fun columns(vararg sheets: ChartLayoutPane) = split(sheets.asList(), sideBySide = true)
private fun rows(vararg sheets: ChartLayoutPane) = split(sheets.asList(), sideBySide = false)
private fun columns(count: Int) = split(List(count) { cell }, sideBySide = true)
private fun rows(count: Int) = split(List(count) { cell }, sideBySide = false)
private fun grid(columnCount: Int, rowCount: Int) = split(List(rowCount) { columns(columnCount) }, sideBySide = false)

private fun split(panes: List<ChartLayoutPane>, sideBySide: Boolean): ChartLayoutPane {
    if (panes.size == 1) return panes.single()
    val middle = panes.size / 2
    return ChartLayoutPane.Split(sideBySide, split(panes.subList(0, middle), sideBySide),
        split(panes.subList(middle, panes.size), sideBySide), middle.toFloat() / panes.size)
}

private fun legacySplit(id: String, sideBySide: Boolean, first: ChartLayoutPane, second: ChartLayoutPane) =
    ChartLayoutPane.Split(sideBySide, first, second, savedId = id)

/** The existing layouts retain their names and divider keys in saved user preferences. */
internal enum class ChartSplitLayout(val label: String, val panes: ChartLayoutPane, legacyOrder: List<String>? = null) {
    SINGLE("单图", cell),

    TWO_COLUMNS("双图 · 左右", legacySplit("two-columns", true, cell, cell)),
    TWO_ROWS("双图 · 上下", legacySplit("two-rows", false, cell, cell)),

    THREE_COLUMNS("三图 · 三列", columns(3)),
    THREE_ROWS("三图 · 三行", rows(3)),
    THREE_LEFT("三图 · 左大右二", legacySplit("three-left", true, cell,
        legacySplit("three-left-inner", false, cell, cell))),
    THREE_RIGHT("三图 · 左二右大", legacySplit("three-right", true,
        legacySplit("three-right-inner", false, cell, cell), cell), listOf("00", "01", "1")),
    THREE_BOTTOM("三图 · 上二下大", rows(columns(2), cell)),
    THREE_TOP("三图 · 上大下二", legacySplit("three-top", false, cell,
        legacySplit("three-top-inner", true, cell, cell))),

    FOUR_GRID("四图 · 两列两行", legacySplit("four", true,
        legacySplit("four-left", false, cell, cell), legacySplit("four-right", false, cell, cell))),
    FOUR_ROWS("四图 · 四行", rows(4)),
    FOUR_COLUMNS("四图 · 四列", columns(4)),
    FOUR_LEFT("四图 · 左大右三", columns(cell, rows(3))),
    FOUR_RIGHT("四图 · 左三右大", columns(rows(3), cell)),
    FOUR_TOP("四图 · 上大下三", rows(cell, columns(3))),
    FOUR_BOTTOM("四图 · 上三下大", rows(columns(3), cell)),
    FOUR_LAST_COLUMN("四图 · 末列两图", columns(cell, cell, rows(2))),
    FOUR_FIRST_COLUMN("四图 · 首列两图", columns(rows(2), cell, cell)),
    FOUR_FIRST_ROW("四图 · 首行两图", rows(columns(2), rows(2))),

    FIVE_TOP("五图 · 上大下四", rows(cell, columns(4))),
    FIVE_COLUMNS("五图 · 五列", columns(5)),
    FIVE_ROWS("五图 · 五行", rows(5)),
    FIVE_LEFT("五图 · 左大右四", columns(cell, rows(4))),
    FIVE_RIGHT("五图 · 左四右大", columns(rows(4), cell)),
    FIVE_TWO_ABOVE("五图 · 上二下三", rows(columns(2), columns(3))),
    FIVE_THREE_ABOVE("五图 · 上三下二", rows(columns(3), columns(2))),
    FIVE_BOTTOM("五图 · 上四下大", rows(columns(4), cell)),
    FIVE_LAST_COLUMN("五图 · 末列三图", columns(cell, cell, rows(3))),
    FIVE_FIRST_COLUMN("五图 · 首列三图", columns(rows(3), cell, cell)),

    SIX_GRID_WIDE("六图 · 三列两行", grid(3, 2)),
    SIX_COLUMNS("六图 · 六列", columns(6)),
    SIX_ROWS("六图 · 六行", rows(6)),
    SIX_GRID_TALL("六图 · 两列三行", grid(2, 3)),
    SIX_TWO_ABOVE("六图 · 上二下四", rows(columns(2), columns(4))),
    SIX_FOUR_ABOVE("六图 · 上四下二", rows(columns(4), columns(2))),

    SEVEN_GRID("七图 · 上四下三", rows(columns(4), columns(3))),
    SEVEN_COLUMNS("七图 · 七列", columns(7)),
    SEVEN_LEFT("七图 · 左大右六", columns(cell, rows(6))),

    EIGHT_GRID_WIDE("八图 · 四列两行", grid(4, 2)),
    EIGHT_GRID_TALL("八图 · 两列四行", grid(2, 4)),
    EIGHT_COLUMNS("八图 · 八列", columns(8)),
    EIGHT_ROWS("八图 · 八行", rows(8)),
    ;

    private val indices = (legacyOrder ?: buildList {
        fun addCells(pane: ChartLayoutPane, region: Rect, path: String) {
            when (pane) {
                ChartLayoutPane.Cell -> add(path to region.topLeft)
                is ChartLayoutPane.Split -> {
                    val (first, second) = pane.bounds(region)
                    addCells(pane.first, first, path + "0")
                    addCells(pane.second, second, path + "1")
                }
            }
        }
        addCells(panes, Rect(0f, 0f, 1f, 1f), "")
    }.sortedWith(compareBy({ it.second.y }, { it.second.x })).map { it.first })
        .withIndex().associate { (index, path) -> path to index }

    val count get() = indices.size
    fun cellId(path: String): String = splitChartId(indices.getValue(path))

    companion object {
        val byCount = entries.groupBy { it.count }
    }
}

internal fun splitChartId(index: Int): String = if (index == 0) "main" else "split$index"
