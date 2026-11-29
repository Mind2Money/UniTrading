package com.unitrading.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.TextUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Inspect the rendered label, including the actual resolved style inside DropdownMenuItem. */
internal fun SemanticsNodeInteraction.assertMenuFontSize(expected: TextUnit) {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    assertEquals(expected, layouts.single().layoutInput.style.fontSize)
}

internal fun SemanticsNodeInteraction.assertMenuSingleLine() {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val result = layouts.single()
    assertEquals(1, result.lineCount, "Desktop menu labels must stay on one line")
    assertFalse(result.didOverflowWidth, "Desktop menu text must not be clipped horizontally: ${result.layoutInput.text}; " +
        "width=${result.size.width} lineRight=${result.getLineRight(0)} heightOverflow=${result.didOverflowHeight}")
}
