package com.unitrading.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One device-wide guide, independent of broker and account. */
internal class BeginnerGuide(private val store: SnapshotStore) {
    private val visible = MutableStateFlow(false)
    val showing = visible.asStateFlow()
    private var started = false

    fun showFirstTime() {
        if (started) return
        started = true
        val completed = try { store.read("beginner-guide-v1") == "completed" } catch (_: Exception) { false }
        if (!completed) visible.value = true
    }

    fun open() { started = true; visible.value = true }

    fun finish() {
        visible.value = false
        try { store.write("beginner-guide-v1", "completed") } catch (_: Exception) { /* Guide remains available in settings. */ }
    }
}
