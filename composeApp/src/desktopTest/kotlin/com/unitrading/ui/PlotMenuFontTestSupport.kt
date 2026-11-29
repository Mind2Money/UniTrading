package com.unitrading.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.TextUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
    // didOverflowWidth also flags an oversized paragraph constraint even when the actual text fits.
    // Compare the rendered glyph line with the Text box, which is what the user can see.
    assertTrue(result.getLineLeft(0) >= -.5f && result.getLineRight(0) <= result.size.width + .5f,
        "Desktop menu text must fit: ${result.layoutInput.text}; width=${result.size.width}, " +
            "line=${result.getLineLeft(0)}..${result.getLineRight(0)}")
}
