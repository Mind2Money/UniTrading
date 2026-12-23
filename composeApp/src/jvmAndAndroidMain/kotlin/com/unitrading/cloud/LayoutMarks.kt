package com.unitrading.cloud

import com.unitrading.app.SnapshotStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Compare the contents of just the linked tab. Only digests are retained, never another copy of the layout. */
internal class LayoutMarks(private val disk: SnapshotStore) {
    private val version = MutableStateFlow(0L)
    private val key = "local-layout-marks-v2"

    private fun tracked(name: String) = name == "chart-v1" || name.endsWith("indicators-v1") ||
        name.endsWith("chart-drawings-v1")

    fun changed(name: String) {
        if (name == LocalLayoutLinks.KEY || name == "device-tabs-v1" || name.startsWith("device-layout-v1-") ||
            tracked(name)) version.update { it + 1 }
    }

    // Do not read image data, templates, the watch list or chart views for a badge.
    private fun current() = CloudArchive(0, buildMap {
        for (key in disk.keys()) if (tracked(key) && CloudArchive.allowed("$key.json", 0)) {
            disk.read(key)?.let { put("$key.json", it) }
        }
    })

    private fun fingerprint(data: CloudArchive, tab: String): String {
        val files = data.transplant(tab,"main",emptyMap(),false)
        val prefs = Json.parseToJsonElement(files.getValue(CloudArchive.PREF)).jsonObject
        val parts = mutableListOf<String>()
        fun add(vararg fields: String) { parts += Json.encodeToString(fields.toList()) }
        val symbols = mutableSetOf<String>()
        fun symbolsOf(id: String, map: JsonElement?) {
            (map as? JsonObject)?.forEach { (source, value) ->
                val symbol = value.jsonPrimitive.content
                symbols += symbol
                add("symbol",id,source,symbol)
            }
        }
        symbolsOf("main",prefs["lastSymbols"])
        (prefs["workspaceCells"] as? JsonArray)?.forEach { cell ->
            val row = cell.jsonObject
            symbolsOf(row.getValue("id").jsonPrimitive.content,row["symbols"])
        }
        (prefs["candleColors"] as? JsonObject)?.forEach { (k,v) -> add("candle",k,v.jsonPrimitive.content.uppercase()) }
        for ((file,text) in files) when {
            file.endsWith("indicators-v1.json") -> {
                val list = Json.parseToJsonElement(text).jsonObject["indicators"] as? JsonArray ?: continue
                for (item in list) {
                    val obj = item.jsonObject
                    add("indicator",file,obj.getValue("id").jsonPrimitive.content,obj["kind"].toString())
                }
            }
            file.endsWith("chart-drawings-v1.json") -> {
                val global = file == GLOBAL
                for ((symbol,items) in Json.parseToJsonElement(text).jsonObject) {
                    if (global && symbol !in symbols) continue
                    for (item in items.jsonArray) {
                        val drawing = item.jsonObject
                        // Style, visibility, locking and layer order do not change the drawing's position.
                        val anchors = drawing["points"]?.jsonArray?.map { point ->
                            val p = point.jsonObject
                            listOf(p["timeMs"],p["price"],p["rangeAnchor"])
                        }
                        add("drawing",symbol,drawing.getValue("id").jsonPrimitive.content,anchors.toString())
                    }
                }
            }
        }
        val bytes = Json.encodeToString(parts.sorted()).encodeToByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
    }

    private companion object {
        val GLOBAL = "chart-" + "drawing-sync-global".encodeToByteArray().joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2,'0')
        } + "-chart-drawings-v1.json"
    }

    private fun read() = disk.read(key)?.let { Json.decodeFromString<Map<String,String>>(it) }.orEmpty()
    private fun record(rev: String, value: String) {
        val next = (read() - rev).entries.toList().takeLast(63).associate { it.toPair() } + (rev to value)
        disk.write(key,Json.encodeToString(next))
    }
    fun saved(rev: String, archive: CloudArchive) {
        // Badge failures must not turn a successful network write into a failed save.
        runCatching {
            val digest = fingerprint(archive,"main")
            synchronized(disk) { record(rev,digest) }
            version.update { it + 1 }
        }
    }
    internal fun dirty(tab: String, owner: String): Boolean {
        val binding = LocalLayoutLinks(disk).load(owner)[tab]
        if (binding == null) {
            val device = DeviceLayouts(disk)
            val name = device.links()[tab] ?: return false
            val snapshot = device.snapshot(name)
            val changed = fingerprint(snapshot,"main") != fingerprint(current(),tab)
            return changed && device.links()[tab] == name
        }
        val digest = fingerprint(current(),tab)
        return synchronized(disk) {
            if (LocalLayoutLinks(disk).load(owner)[tab] != binding) return@synchronized false
            val known = read()[binding.revision]
            if (known == null) record(binding.revision,digest)
            known != null && known != digest
        }
    }
    suspend fun observe(tab: String, owner: () -> String, notify: (Boolean) -> Unit) {
        version.collect {
            delay(280)
            withContext(Dispatchers.IO) { runCatching { dirty(tab,owner()) }.getOrNull() }?.let(notify)
        }
    }
}
