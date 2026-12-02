package com.unitrading.chart

import com.unitrading.app.ChartStyle
import androidx.compose.ui.graphics.vector.VectorPath
import kotlin.test.Test
import kotlin.test.assertEquals

class ChartStyleIconsTest {
    @Test fun everyChartStyleHasItsOwnIcon() {
        val icons = ChartStyle.entries.map { ChartStyleIcons[it] }
        val paths = icons.map { icon ->
            (0 until icon.root.size).map { index -> (icon.root[index] as VectorPath).pathData }
        }
        assertEquals(ChartStyle.entries.size, paths.distinct().size)
    }
}
