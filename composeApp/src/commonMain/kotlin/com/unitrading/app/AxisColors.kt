package com.unitrading.app

import kotlinx.serialization.Serializable

/** Application colours stay independent of the scale and visibility stored in chart templates. */
@Serializable
data class AxisColors(
    val label: String? = null,
    val countdown: String? = null,
    val priceLine: String? = null,
    val askLine: String? = null,
    val reference: String? = null,
)
