package com.unitrading.cloud

import com.unitrading.app.TradingRuntime
import com.unitrading.ui.AliasChange
import com.unitrading.ui.AliasSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.security.MessageDigest

internal fun aliasKey(owner: String, broker: String, account: String): String {
    val fields = listOf("alias-v1",owner.trim().lowercase(),broker,account)
    val text = fields.joinToString("") { it.length.toString() + ":" + it }
    return MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2,'0')
    }
}

internal suspend fun syncAliases(runtime: TradingRuntime, owner: String, save: Boolean,
                                  valid: () -> Boolean, send: (ByteArray) -> ByteArray): Int =
    syncSelectedAliases(runtime, owner, save, valid, { list -> list.map { it.key }.toSet() }, send)

internal suspend fun syncSelectedAliases(runtime: TradingRuntime, owner: String, save: Boolean,
    valid: () -> Boolean, select: AliasSelector, send: (ByteArray) -> ByteArray): Int = withContext(Dispatchers.IO) {
    check(owner.isNotBlank() && valid())
    fun targets() = buildMap {
        for (plugin in runtime.registry.plugins) {
            val broker = plugin.descriptor.id
            if (!broker.startsWith("tradovate-") && !broker.startsWith("rithmic-") && broker != "hyperprop-personal") continue
            for (account in plugin.catalog.value.accounts) {
                if (account.id.isNotBlank()) put(aliasKey(owner,broker,account.id),broker to account.id)
            }
        }
    }
    val connected = targets()
    val current = runtime.accountAliases.aliases.value
    val items = buildJsonObject {
        for ((id,key) in connected) {
            val name = current.accounts[key.first]?.get(key.second)
            if (!save || !name.isNullOrBlank()) put(id,if (save) name.orEmpty() else "")
        }
    }
    if (items.isEmpty()) return@withContext 0
    require(items.size <= 500 && valid())
    val body = buildJsonObject { put("op",if (save) "save" else "load"); put("items",items) }
    val reply = send(body.toString().encodeToByteArray()).decodeToString(throwOnInvalidSequence = true)
    check(valid())
    if (save) { check(reply == "OK"); return@withContext items.size }
    val changes = Json.decodeFromString<Map<String,String>>(reply).mapKeys { connected.getValue(it.key) }
    val preview = changes.mapNotNull { (key,value) ->
        val local = current.accounts[key.first]?.get(key.second).orEmpty()
        if (local == value || value.isBlank()) null else AliasChange(key,local,value)
    }
    if (preview.isEmpty()) return@withContext 0
    check(valid() && connected == targets())
    val selected = select(preview) ?: return@withContext -1
    val chosen = preview.filter { it.key in selected }.associate { it.key to it.cloud }
    if (chosen.isNotEmpty()) check(runtime.accountAliases.mergeAccounts(current,chosen) { valid() && connected == targets() })
    chosen.size
}
