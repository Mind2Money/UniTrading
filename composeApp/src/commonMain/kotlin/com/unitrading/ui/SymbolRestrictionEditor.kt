package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.unitrading.app.MAX_RESTRICTED_SYMBOLS
import com.unitrading.app.hasSymbolSeparator
import com.unitrading.app.parseRestrictedSymbols
import com.unitrading.app.restrictedContractRoot
import com.unitrading.broker.Instrument
import com.unitrading.ui.LocalizedText as Text

/** Only the form's Save commits to the account. Include a final code even without a separator. */
internal class SymbolRestrictions(initial: Set<String>) {
    var selected by mutableStateOf(initial.sorted().toSet())
        private set
    var draft by mutableStateOf("")
        private set

    private fun merge(input: String): Set<String>? {
        val incoming = parseRestrictedSymbols(input) ?: return null
        // MES and @MES are equivalent. Keep existing spellings and any explicit months on file.
        val known = selected.mapTo(mutableSetOf()) { it.removePrefix("@") }
        return (selected + incoming.filter { known.add(it.removePrefix("@")) })
            .takeIf { it.size <= MAX_RESTRICTED_SYMBOLS }
    }
    val forSave get() = if (draft.isBlank()) selected else merge(draft)

    fun type(value: String) {
        draft = value
        // Accept a whole paste atomically. Invalid input stays editable and blocks Save.
        if (hasSymbolSeparator(value)) add()
    }

    fun add(value: String = draft) {
        selected = merge(value) ?: return
        draft = ""
    }

    fun remove(code: String) { selected = selected - code }
}

private fun dated(code: String) = restrictedContractRoot(code.removePrefix("@")) != null

@Composable
internal fun SymbolRestrictionEditor(editor: SymbolRestrictions, instruments: List<Instrument>, enabled: Boolean) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val focus = remember { FocusRequester() }
    val caption = LocalLanguage.current.render("禁止交易品种")
    val pending = editor.draft
    val codes = editor.forSave
    val query = pending.uppercase().removePrefix("@")
    val hint = when {
        codes == null -> "请检查代码格式，每个最多 48 个字符，合计最多 200 个。"
        pending.isBlank() -> "空格、逗号或回车添加，可一次粘贴多个代码。"
        codes == editor.selected -> "已在列表中"
        dated(pending.uppercase()) -> "仅指定合约"
        else -> "连续及所有月份"
    }
    val available = remember(instruments) {
        instruments.flatMap { listOfNotNull(it.symbol, it.tradeSymbol) }.map { it.uppercase().removePrefix("@") }
            .filter { it.isNotEmpty() && parseRestrictedSymbols(it)?.singleOrNull() == it }
            .distinct().sorted()
    }
    fun commit(value: String) {
        editor.add(value)
        focus.requestFocus()
    }
    OutlinedTextField(pending, editor::type, Modifier.fillMaxWidth().testTag("account-blocked-symbols")
        .semantics { contentDescription = caption }.focusRequester(focus)
        .onPreviewKeyEvent { event ->
            if (event.key != Key.Enter && event.key != Key.NumPadEnter) false
            else {
                if (enabled && event.type == KeyEventType.KeyDown) editor.add()
                true
            }
        }, enabled = enabled, singleLine = true, isError = codes == null, shape = MaterialTheme.shapes.small,
        colors = settingsFieldColors(), textStyle = type.bodyMedium,
        placeholder = { Text("输入代码，如 MES、MNQ 或 MESZ6", style = type.bodyMedium) },
        trailingIcon = {
            TextButton({ commit(pending) }, enabled = enabled && pending.isNotBlank() && codes != null,
                modifier = Modifier.testTag("account-blocked-add")) {
                Icon(AppIcons.Add, null, Modifier.size(16.dp))
                Text("添加")
            }
        },
        supportingText = { Text(hint, Modifier.testTag("account-blocked-hint")) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { editor.add() }))
    if (query.isNotEmpty() && codes != null && editor.selected.size < MAX_RESTRICTED_SYMBOLS) {
        val suggestions = available.filter { symbol ->
            symbol.startsWith(query) && symbol != query && symbol !in editor.selected && "@$symbol" !in editor.selected
        }.take(4)
        if (suggestions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (symbol in suggestions) SuggestionChip(onClick = { commit(symbol) }, enabled = enabled,
                label = { Text(symbol) }, modifier = Modifier.testTag("account-blocked-suggest-$symbol"))
        }
    }
    val (months, roots) = editor.selected.partition(::dated)
    @Composable
    fun group(title: String, tag: String, entries: List<String>) {
        if (entries.isEmpty()) return
        Column(Modifier.fillMaxWidth().testTag("account-blocked-$tag")) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = type.labelMedium, color = colors.Muted)
                Text(entries.size.toString(), style = type.labelMedium, color = colors.Muted)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (code in entries) key(code) {
                    InputChip(selected = true, onClick = { editor.remove(code) }, enabled = enabled,
                        modifier = Modifier.testTag("account-blocked-remove-$code"),
                        label = { Text(code, style = type.labelLarge) },
                        trailingIcon = { Icon(AppIcons.Close, LocalLanguage.current.render("移除") + " $code", Modifier.size(15.dp)) },
                        colors = InputChipDefaults.inputChipColors(selectedContainerColor = colors.Selection,
                            selectedLabelColor = colors.Ink, selectedTrailingIconColor = colors.Muted))
                }
            }
        }
    }
    group("连续及所有月份", "roots", roots)
    group("仅指定合约", "contracts", months)
}
