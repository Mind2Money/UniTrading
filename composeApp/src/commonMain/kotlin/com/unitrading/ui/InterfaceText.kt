package com.unitrading.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text as MaterialText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import com.unitrading.app.InterfaceLanguage
import com.unitrading.app.TradingPreferencesController
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val LocalInterfaceLanguage = compositionLocalOf { InterfaceLanguage.CHINESE }

@Composable
internal fun ProvideInterfaceLanguage(preferences: TradingPreferencesController, content: @Composable () -> Unit) {
    val updates = remember(preferences) { preferences.preferences.map { it.language }.distinctUntilChanged() }
    val language by updates.collectAsState(preferences.preferences.value.language)
    CompositionLocalProvider(LocalInterfaceLanguage provides language, content = content)
}

@Composable
internal fun interfaceText(source: String): String = LocalInterfaceLanguage.current.text(source)

fun InterfaceLanguage.text(source: String): String =
    if (this == InterfaceLanguage.ENGLISH && source.hasHan()) EnglishText.translate(source) else source

private fun String.hasHan() = any { it in '\u3400'..'\u9FFF' }

/** Localizes presentation only. Original strings still drive requests, saved state and chart data. */
@Composable
internal fun LocalizedText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    MaterialText(text = interfaceText(text), modifier = modifier, color = color, fontSize = fontSize,
        fontStyle = fontStyle, fontWeight = fontWeight, fontFamily = fontFamily, letterSpacing = letterSpacing,
        textDecoration = textDecoration, textAlign = textAlign, lineHeight = lineHeight, overflow = overflow,
        softWrap = softWrap, maxLines = maxLines, minLines = minLines, onTextLayout = onTextLayout, style = style)
}

@Composable
internal fun LocalizedText(text: AnnotatedString, modifier: Modifier = Modifier, color: Color = Color.Unspecified,
    textAlign: TextAlign? = null, style: TextStyle = LocalTextStyle.current) {
    MaterialText(text, modifier, color, textAlign = textAlign, style = style)
}

private val placeholder = Regex("\\{(\\d+)\\}")

private class EnglishTemplate(source: String, private val target: String) {
    val prefix = source.take(1).takeUnless { it == "{" }
    private val parts = placeholder.findAll(source).toList()
    val specificity = source.length - parts.sumOf { it.value.length }
    private val indexes = parts.map { it.groupValues[1].toInt() }
    private val matcher = Regex(buildString {
        var start = 0
        for (part in parts) {
            append(Regex.escape(source.substring(start, part.range.first)))
            append("([\\s\\S]*?)")
            start = part.range.last + 1
        }
        append(Regex.escape(source.substring(start)))
    })

    fun translate(source: String, translateValue: (String) -> String): String? {
        val match = matcher.matchEntire(source) ?: return null
        return placeholder.replace(target) {
            val index = indexes.indexOf(it.groupValues[1].toInt())
            translateValue(match.groupValues[index + 1])
        }
    }
}

private object EnglishText {
    private val rows = englishInterfaceMessages().filter { it.isNotBlank() }
        .map { row -> row.substringBefore('\t').replace("\\n", "\n") to row.substringAfter('\t').replace("\\n", "\n") }.toList()
    private val labels = rows.filterNot { placeholder.containsMatchIn(it.first) }.toMap()
    private val templates = rows.filter { placeholder.containsMatchIn(it.first) }
        .map { (source, target) -> EnglishTemplate(source, target) }.sortedByDescending { it.specificity }.groupBy { it.prefix }

    fun translate(source: String, depth: Int = 0): String {
        labels[source]?.let { return it }
        if (depth >= 4 || source.length > 2_048 || !source.hasHan()) return source
        val translateValue: (String) -> String = { translate(it, depth + 1) }
        val trimmed = source.trim()
        if (trimmed.isNotEmpty() && trimmed != source) {
            val start = source.indexOf(trimmed)
            return source.substring(0, start) + translateValue(trimmed) + source.substring(start + trimmed.length)
        }
        for (template in templates[source.take(1)].orEmpty()) template.translate(source, translateValue)?.let { return it }
        for (template in templates[null].orEmpty()) template.translate(source, translateValue)?.let { return it }
        if (" · " in source) return source.split(" · ").joinToString(" · ", transform = translateValue)
        return source
    }
}
