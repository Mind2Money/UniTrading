package com.unitrading.app

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/** Layout choices only. Keep separate from execution, keyboard and confirmation preferences. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class DesktopDensity(
    val bodySp: Int, val numberSp: Int, val fieldDp: Int,
    val rowDp: Int, val railDp: Int, val gapDp: Int,
) {
    // Existing profiles keep their other appearance settings when retiring compact mode.
    @JsonNames("COMPACT")
    STANDARD(13, 16, 36, 40, 64, 12),
    COMFORTABLE(14, 18, 42, 48, 72, 16);

    companion object {
        @Deprecated("Use STANDARD", ReplaceWith("DesktopDensity.STANDARD"))
        val COMPACT: DesktopDensity get() = STANDARD
    }
}

@Serializable
internal data class DesktopAppearance(
    val density: DesktopDensity = DesktopDensity.STANDARD,
    val iconsOnly: Boolean = false,
    val preferChart: Boolean = true,
    val railOrder: List<String> = emptyList(),
    val hiddenRail: Set<String> = emptySet(),
) {
    val bodySp get() = density.bodySp
    val numberSp get() = density.numberSp
    val fieldDp get() = density.fieldDp
    val rowDp get() = density.rowDp
    val railDp get() = if (iconsOnly) 48 else density.railDp
    val gapDp get() = density.gapDp
}
