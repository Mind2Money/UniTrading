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
    private val key = "local-layout-marks-v1"

    fun changed(name: String) {
        if (name == LocalLayoutLinks.KEY || CloudArchive.allowed("$name.json",3)) version.update { it + 1 }
    }

    private fun fingerprint(data: CloudArchive, tab: String): String {
        val files = data.transplant(tab,"main",emptyMap(),false).toMutableMap()
        val prefs = Json.parseToJsonElement(files.getValue(CloudArchive.PREF)).jsonObject.toMutableMap()
        val raw = Json.parseToJsonElement(data.files.getValue(CloudArchive.PREF)).jsonObject
        (raw["workspaceAxes"] as? JsonObject)?.get(tab)?.let { prefs["priceAxis"] = it }
        files[CloudArchive.PREF] = JsonObject(prefs).toString()
        val hash = MessageDigest.getInstance("SHA-256")
        for ((name,text) in files.toSortedMap()) {
            hash.update((name.length.toString()+":"+name+text.length+":").encodeToByteArray())
            hash.update(text.encodeToByteArray())
        }
        return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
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
        if (owner.isBlank()) return false
        val binding = LocalLayoutLinks(disk).load(owner)[tab] ?: return false
        val digest = fingerprint(CloudArchive(binding.flags,captureLayouts(disk,binding.flags)),tab)
        return synchronized(disk) {
            if (LocalLayoutLinks(disk).load(owner)[tab] != binding) return@synchronized false
            val known = read()[binding.revision]
            if (known == null) record(binding.revision,digest)
            known != null && known != digest
        }
    }
    suspend fun observe(tab: String, owner: () -> String, notify: (Boolean) -> Unit) {
        version.collectLatest {
            delay(280)
            notify(withContext(Dispatchers.IO) { runCatching { dirty(tab,owner()) }.getOrDefault(true) })
        }
    }
}
