package com.unitrading

import com.unitrading.app.ChartStoreProvider
import com.unitrading.app.SnapshotStore
import java.io.IOException

/** Journal the original workspace files while preserving the existing crash-safe autosave behavior. */
internal class DesktopWorkspaceSessionStore(
    private val delegate: SnapshotStore,
    private val deleteOriginal: (String) -> Unit,
) : SnapshotStore, ChartStoreProvider {
    val marks = com.unitrading.cloud.LayoutMarks(this)
    private var generation = Any()

    // Old chart effects may finish after an import. Never let them overwrite the new layout.
    @Synchronized override fun chartStoreView(): SnapshotStore {
        val created = generation
        val session = this
        return object : SnapshotStore by session {
            override fun write(key: String, value: String) = synchronized(session) {
                if (generation === created) session.write(key, value)
            }
            override fun delete(key: String) = synchronized(session) {
                if (generation === created) session.delete(key)
            }
        }
    }

    /** Only validated workspace JSON from Live.apply reaches this method. Never hold this lock across network I/O. */
    @Synchronized fun installLayout(before: Map<String, ByteArray>, after: Map<String, ByteArray>, reload: () -> Unit) {
        if (frozen) throw IOException("正在退出，请勿更换布局")
        val changes = (before.keys + after.keys).filter { !before[it].contentEquals(after[it]) }
        fun key(file: String) = file.removeSuffix(".json")
        val previous = changes.associateWith { delegate.read(key(it)) }
        for ((file, text) in previous) {
            if (!text?.encodeToByteArray().contentEquals(before[file])) throw IOException("本机布局已改变，请重新加载")
        }
        val old = generation
        val applied = mutableListOf<String>()
        try {
            for (file in changes) {
                val name = key(file)
                val value = after[file]?.decodeToString(throwOnInvalidSequence = true)
                if (name !in originals) originals[name] = previous[file]
                applied += file
                if (value == null) deleteOriginal(name) else delegate.write(name, value)
            }
            generation = Any()
            reload()
        } catch (failure: Exception) {
            generation = old
            var incomplete = false
            for (file in applied.asReversed()) {
                try {
                    val value = previous[file]
                    if (value == null) deleteOriginal(key(file)) else delegate.write(key(file), value)
                } catch (_: Exception) {
                    incomplete = true
                }
            }
            if (incomplete) throw IOException("布局回滚未完成，请核对本机工作区", failure)
            throw IOException("布局加载失败，已保留本机工作区", failure)
        }
    }

    private val originals = mutableMapOf<String, String?>()
    private var frozen = false

    private fun isWorkspace(key: String): Boolean = key == "chart-v1" || key == "desktop-layout-v1" ||
        key == com.unitrading.cloud.LocalLayoutLinks.KEY || key == "workspace-accounts-v1" || key == "indicators-v1" || key == "chart-views-v1" ||
        key.startsWith("chart-drawing") || key.matches(Regex("chart-[0-9a-f]+-.*"))

    @Synchronized override fun read(key: String): String? = delegate.read(key)
    @Synchronized override fun sizeBytes(key: String): Long? = delegate.sizeBytes(key)
    @Synchronized override fun keys(): List<String> = delegate.keys()
    @Synchronized override fun delete(key: String) { delegate.delete(key); marks.changed(key) }

    @Synchronized override fun write(key: String, value: String) {
        if (isWorkspace(key)) {
            if (frozen) return
            if (key !in originals) originals[key] = delegate.read(key)
        }
        delegate.write(key, value)
        marks.changed(key)
    }

    @Synchronized fun hasChanges(): Boolean = originals.any { (key, original) -> delegate.read(key) != original }

    @Synchronized fun resumeWrites() { frozen = false }

    /** Freeze further autosaves before restoring, so delayed background writes cannot reapply discarded edits. */
    @Synchronized fun discard() {
        frozen = true
        try {
            originals.forEach { (key, value) -> if (value == null) deleteOriginal(key) else delegate.write(key, value) }
        } catch (error: Exception) {
            frozen = false
            throw error
        }
    }
}
