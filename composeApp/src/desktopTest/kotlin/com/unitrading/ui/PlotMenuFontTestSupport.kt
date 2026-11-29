package com.unitrading.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.TextUnit
import kotlin.test.assertEquals

/** Inspect the rendered label, including the actual resolved style inside DropdownMenuItem. */
internal fun SemanticsNodeInteraction.assertMenuFontSize(expected: TextUnit) {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    assertEquals(expected, layouts.single().layoutInput.style.fontSize)
}
