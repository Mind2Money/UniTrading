package com.unitrading.chart

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.unitrading.app.SnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Device preference, independent of the saved chart, the layout and the monitor's DPI.
internal enum class ChartSampling(val quarters: Int, val label: String) {
    NATIVE(4, "1×"), FINE(5, "1.25×"), HIGH(6, "1.5×"), ULTRA(8, "2×")
}

internal interface ChartSampler {
    fun draw(destination: DrawScope, bounds: Rect, paint: DrawScope.() -> Unit)
    fun release()
}

internal class ChartSamplingSettings(
    private val disk: SnapshotStore,
    val create: (ChartSampling) -> ChartSampler,
) {
    private val key = "chart-sampling-v1"
    var selected by mutableStateOf(runCatching {
        val value = disk.read(key)?.trim()?.toIntOrNull()
        ChartSampling.entries.firstOrNull { it.quarters == value }
    }.getOrNull() ?: ChartSampling.NATIVE)
        private set
    var saving by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun select(mode: ChartSampling) {
        if (saving || selected == mode) return
        saving = true
        try {
            withContext(Dispatchers.IO) { disk.write(key, mode.quarters.toString()) }
            selected = mode
            failed = false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } finally {
            saving = false
        }
    }
}

// All desktop windows use one setting, including independent replay windows.
// No controller is installed on mobile.
internal var desktopSampling by mutableStateOf<ChartSamplingSettings?>(null)

@Composable
internal fun rememberChartSamplers(desktop: Boolean, count: Int): List<ChartSampler> {
    val settings = if (desktop) desktopSampling else null
    val quality = settings?.selected ?: ChartSampling.NATIVE
    if (settings == null || quality == ChartSampling.NATIVE) return emptyList()
    val samplers = remember(settings, quality, count) { List(count) { settings.create(quality) } }
    DisposableEffect(samplers) { onDispose { samplers.forEach { it.release() } } }
    return samplers
}

internal fun DrawScope.drawChartContent(sampler: ChartSampler?, bounds: Rect, paint: DrawScope.() -> Unit) {
    if (sampler == null) paint() else sampler.draw(this, bounds, paint)
}
