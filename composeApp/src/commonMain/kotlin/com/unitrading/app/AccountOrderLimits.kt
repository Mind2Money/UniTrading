package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.serialization.Serializable

internal const val MAX_RESTRICTED_SYMBOLS = 200
private val symbolCode = Regex("[@A-Z0-9_./-]{1,48}")
private val futuresContract = Regex("([A-Z0-9]+?)[FGHJKMNQUVXZ][0-9]{1,4}")
private val symbolSeparators = Regex("[,，、;；\\s]+")

internal fun hasSymbolSeparator(text: String) = symbolSeparators.containsMatchIn(text)

internal fun restrictedContractRoot(code: String): String? = futuresContract.matchEntire(code)?.groupValues?.get(1)

internal fun parseRestrictedSymbols(text: String): Set<String>? {
    val codes = text.uppercase().split(symbolSeparators).filter(String::isNotEmpty).toSet()
    return codes.takeIf { it.size <= MAX_RESTRICTED_SYMBOLS && it.all(symbolCode::matches) }
}

/**
 * The unit a login's position cap is shown and typed in. Where every instrument the login lists trades whole contracts
 * (Tradovate, Rithmic) it is whole numbers of their own unit, 张; where any trades fractions, two decimals of 手 as on
 * the local demo. A login that lists none yet is a remote futures login whose contract specs have not loaded (the demo
 * always lists its instruments), so it is whole 张 too and the unit does not change under an open form. The cap itself
 * is kept in hundredths either way.
 */
internal class LotCapUnit private constructor(val whole: Boolean, val label: String) {
    /** [hundredths] in this unit. A whole unit drops a fraction, which whole contracts could not reach anyway. */
    fun format(hundredths: Long): String = if (whole) (hundredths / 100).toString() else formatFixed(hundredths, 2)

    /** A cap as typed, in hundredths; null for anything else, including a fraction where whole units are required. */
    fun parse(text: String): Long? =
        (if (whole) parseFixed(text, 0)?.let { runCatching { checkedMultiply(it, 100) }.getOrNull() } else parseFixed(text, 2))
            ?.takeIf { it in 1..999_999_999L }

    companion object {
        val LOTS = LotCapUnit(false, "手")

        fun of(instruments: List<Instrument>): LotCapUnit =
            if (instruments.isEmpty()) LotCapUnit(true, "张")
            else if (instruments.all { it.quantityDecimals == 0 }) LotCapUnit(true, instruments.first().quantityUnit)
            else LOTS
    }
}

@Serializable
internal data class AccountOrderLimits(
    val maxLots: Long? = null,
    val blockedSymbols: Set<String> = emptySet(),
) {
    fun valid() = (maxLots == null || maxLots in 1..999_999_999L) &&
        blockedSymbols.size <= MAX_RESTRICTED_SYMBOLS && blockedSymbols.all(symbolCode::matches)

    fun blockedCode(symbol: String, sourceSymbol: String? = null): String? {
        if (blockedSymbols.isEmpty()) return null
        val codes = listOfNotNull(symbol, sourceSymbol).map { it.uppercase() }
        return blockedSymbols.firstOrNull { code ->
            val root = code.removePrefix("@")
            codes.any { candidate ->
                candidate == code || candidate.removePrefix("@") == root ||
                    restrictedContractRoot(candidate) == root
            }
        }
    }

    /**
     * Why [request], a new order or a working one as an edit leaves it, is not allowed; null when it is. [effect] is
     * what the action does to the account's exposure. A blocked symbol takes only what [ExposureEffect.harmless] lets
     * through: an exit, a protective stop, or an order against the position moved or made smaller, whatever its size;
     * it does not judge where a stop goes. Over the cap nothing may raise the total, and an order placed or raised passes
     * only as an exit or a new protective stop, even where it leaves the total as it was, as a reversal can; any working
     * order may still be moved or made smaller there. An exit never raises the total. [unit] only words the cap.
     */
    fun refusal(request: OrderRequest, effect: ExposureEffect, unit: LotCapUnit = LotCapUnit.LOTS): String? {
        val blocked = blockedCode(request.symbol, request.sourceSymbol)
        if (blocked != null && !effect.harmless) return if (effect.reduces) EXITS_COVER_POSITION else "该子账户禁止交易品种 $blocked。"
        val limit = maxLots ?: return null
        if (request.lotsHundredths <= 0) return "手数必须大于零。"
        return if (effect.after > limit && (effect.after > effect.before || (effect.grows && !effect.exit && !effect.protective))) {
            "超过子账户最大持仓 ${unit.format(limit)} ${unit.label}（按持仓和全部挂单成交后的最大持仓计）。"
        } else null
    }
}
