package com.unitrading.app

import com.unitrading.broker.TradeBubble
import kotlinx.serialization.Serializable

@Serializable
data class BubbleThresholds(val regular: Int, val extended: Int)

private val monthCode = Regex("[FGHJKMNQUVXZ][0-9]{1,4}$")
fun bubbleProduct(symbol: String) = symbol.uppercase().removePrefix("@").removeSuffix("1!").replace(monthCode, "")

@Serializable
data class TradeBubbleSettings(
    val enabled: Boolean = false,
    val automatic: Boolean = true,
    val strength: Int = 80,
    val showSize: Boolean = true,
    val transparency: Int = 77,
    val thresholds: Map<String, BubbleThresholds> = emptyMap(),
) {
    fun limits(product: String): BubbleThresholds = thresholds[product] ?: when (product) {
        "NQ" -> BubbleThresholds(120, 55)
        "ES" -> BubbleThresholds(350, 120)
        "GC" -> BubbleThresholds(80, 35)
        "CL" -> BubbleThresholds(100, 45)
        else -> BubbleThresholds(50, 25)
    }

    fun accepts(event: TradeBubble, limits: BubbleThresholds): Boolean {
        val rank = event.percentile
        return if (automatic && rank != null) event.size >= 2 && rank >= strength
        else event.size >= (if (event.usSession) limits.regular else limits.extended)
    }

    fun validate() {
        require(strength in 1..100 && transparency in 0..100)
        require(thresholds.all { (symbol, value) ->
            symbol.isNotBlank() && symbol.length <= 64 && value.regular > 0 && value.extended > 0
        })
    }
}
