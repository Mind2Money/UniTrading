package com.unitrading.chart

import com.unitrading.chart.pine.MAX_PINE_INPUTS
import com.unitrading.chart.pine.MAX_PINE_STRING
import com.unitrading.chart.pine.PINE_CALCULATED_BARS_INPUT
import com.unitrading.chart.pine.PINE_STRICT_REQUESTS_INPUT
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

// Older versions read the Pine source directly. The trailing comment carries input overrides
// and is removed before the source is shown or edited.
private const val PINE_SETTINGS_MARKER = "\n// unitrading:pinesettings:v1:"
private val pineInputKey = Regex("[0-9]{1,5}:[A-Za-z_][A-Za-z0-9_]{0,127}(?::[1-9][0-9]{0,2})?")

internal fun validPineInputs(inputs: Map<String, String>): Boolean {
    val scriptInputCount = inputs.keys.count { it != PINE_CALCULATED_BARS_INPUT && it != PINE_STRICT_REQUESTS_INPUT }
    return scriptInputCount <= MAX_PINE_INPUTS && inputs.all { (key, value) ->
        if (key == PINE_STRICT_REQUESTS_INPUT) value == "true" || value == "false"
        else (key == PINE_CALCULATED_BARS_INPUT || key.matches(pineInputKey)) && value.length <= MAX_PINE_STRING
    }
}

internal fun sourceWithPineInputs(source: String, inputs: Map<String, String>): String {
    if (inputs.isEmpty()) return source
    val json = Json.encodeToString(inputs)
    val alphabet = "0123456789abcdef"
    val encoded = buildString(json.length * 2) {
        for (byte in json.encodeToByteArray()) {
            val value = byte.toInt() and 0xff
            append(alphabet[value shr 4])
            append(alphabet[value and 15])
        }
    }
    return source + PINE_SETTINGS_MARKER + encoded
}

private fun sourceAndPineInputs(source: String?): Pair<String?, Map<String, String>> {
    if (source == null) return null to emptyMap()
    val start = source.lastIndexOf(PINE_SETTINGS_MARKER)
    if (start < 0) return source to emptyMap()
    val encoded = source.substring(start + PINE_SETTINGS_MARKER.length)
    if (encoded.isEmpty() || encoded.length % 2 != 0 || encoded.any { it !in '0'..'9' && it !in 'a'..'f' }) {
        return source to emptyMap()
    }
    val inputs = runCatching {
        val bytes = ByteArray(encoded.length / 2) { index ->
            encoded.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        Json.decodeFromString<Map<String, String>>(bytes.decodeToString(throwOnInvalidSequence = true))
    }.getOrNull()?.takeIf { it.isNotEmpty() && validPineInputs(it) } ?: return source to emptyMap()
    return source.substring(0, start) to inputs
}

@Serializable
private data class StoredIndicatorConfig(
    val id: String,
    val kind: IndicatorKind,
    val params: Map<String, Double> = emptyMap(),
    val colors: Map<String, String> = emptyMap(),
    val visible: Boolean = true,
    val referenceLevels: List<Double>? = null,
    val referenceColors: Map<String, String> = emptyMap(),
    val lineStyles: Map<String, IndicatorLineStyle> = emptyMap(),
    val pineSource: String? = null,
    val visibility: IndicatorVisibility = IndicatorVisibility(),
    val pineStyles: Map<Int, PineOutputStyle> = emptyMap(),
    val volumeOnPrice: Boolean = false,
)

internal object IndicatorConfigSerializer : KSerializer<IndicatorConfig> {
    override val descriptor: SerialDescriptor = StoredIndicatorConfig.serializer().descriptor

    override fun serialize(encoder: Encoder, value: IndicatorConfig) {
        val source = value.pineSource?.let { sourceWithPineInputs(it, value.pineInputs) }
        val stored = StoredIndicatorConfig(value.id, value.kind, value.params, value.colors, value.visible,
            value.referenceLevels, value.referenceColors, value.lineStyles, source, value.visibility, value.pineStyles, value.volumeOnPrice)
        encoder.encodeSerializableValue(StoredIndicatorConfig.serializer(), stored)
    }

    override fun deserialize(decoder: Decoder): IndicatorConfig {
        val stored = decoder.decodeSerializableValue(StoredIndicatorConfig.serializer())
        val (source, inputs) = if (stored.kind == IndicatorKind.PINE) sourceAndPineInputs(stored.pineSource)
            else stored.pineSource to emptyMap()
        return IndicatorConfig(stored.id, stored.kind, stored.params, stored.colors, stored.visible,
            stored.referenceLevels, stored.referenceColors, stored.lineStyles, source, inputs, stored.visibility, stored.pineStyles, stored.volumeOnPrice)
    }
}
