package com.unitrading.cloud

import com.unitrading.app.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One AtomicFile journal for a whole tab. Broker files and credentials never enter it. */
internal class MobileLayoutStore(private val disk: SnapshotStore) : SnapshotStore by disk, ChartStoreProvider {
    val marks = LayoutMarks(this)
    private val journal = "pending-cloud-tab-v1"
    private var epoch = Any()

    init {
        disk.read(journal)?.let {
            val before = Json.decodeFromString<Map<String,String?>>(it)
            require(before.keys.all { key -> CloudArchive.allowed("$key.json", 3) })
            restore(before)
        }
    }

    @Synchronized override fun chartStoreView(): SnapshotStore {
        val parent = this
        val generation = epoch
        return object : SnapshotStore by parent {
            override fun write(key: String, value: String) = synchronized(parent) {
                if (epoch === generation) parent.write(key, value)
            }
            override fun delete(key: String) = synchronized(parent) {
                if (epoch === generation) parent.delete(key)
            }
        }
    }

    @Synchronized override fun write(key: String, value: String) = disk.write(key, value).also { marks.changed(key) }
    @Synchronized override fun delete(key: String) = disk.delete(key).also { marks.changed(key) }
    @Synchronized override fun read(key: String) = disk.read(key)

    private fun restore(values: Map<String,String?>) {
        for ((key, value) in values) if (value == null) disk.delete(key) else disk.write(key, value)
        disk.delete(journal)
        check(disk.read(journal) == null)
    }

    @Synchronized fun capture(flags: Int) = captureLayouts(disk,flags)

    @Synchronized fun install(flags: Int, before: Map<String,String>, after: Map<String,String>, reload: () -> Unit) {
        require(CloudArchive.PREF in after && after.keys.all { CloudArchive.allowed(it, flags) })
        check(disk.read(journal) == null && capture(flags) == before)
        val changed = (before.keys + after.keys).filter { before[it] != after[it] }
        val originals = changed.associate { it.removeSuffix(".json") to before[it] }
        val old = epoch
        disk.write(journal, Json.encodeToString(originals))
        try {
            changed.forEach { file ->
                val key = file.removeSuffix(".json")
                val text = after[file]
                if (text == null) disk.delete(key) else disk.write(key, text)
                check(disk.read(key) == text)
            }
            epoch = Any()
            reload()
            marks.changed("chart-v1")
        } catch (failure: Throwable) {
            epoch = old
            restore(originals)
            throw failure
        }
        disk.delete(journal)
        check(disk.read(journal) == null)
    }
}

internal fun captureLayouts(disk: SnapshotStore, flags: Int): Map<String,String> {
        var remaining = CloudArchive.MAX
        return buildMap {
            for (key in disk.keys()) {
                val file = "$key.json"
                if (!CloudArchive.allowed(file, flags)) continue
                require(size < 2000 && (disk.sizeBytes(key) ?: 0) <= remaining)
                val text = requireNotNull(disk.read(key))
                remaining -= text.encodeToByteArray().size
                require(remaining >= 0)
                put(file, text)
            }
        }
    }
