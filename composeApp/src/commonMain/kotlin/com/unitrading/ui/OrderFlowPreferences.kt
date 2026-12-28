package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.unitrading.app.SnapshotStore
import com.unitrading.broker.Timeframe
import com.unitrading.broker.orderflow.BubbleWindow
import com.unitrading.broker.orderflow.ImbalanceSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.*

// A whitelist of settings. Never serialize an account, chart session, order, tape or cursor.
internal fun FlowControls.viewSettings(): JsonObject = buildJsonObject {
    put("tab", tab.name)
    period?.let { put("seconds", it.seconds) }
    put("ticks", ticks)
    put("metric", metric.name)
    put("net", net)
    put("threshold", threshold)
    put("tapeSide", tapeSide.name)
    put("grid", grid)
    put("merge", merge)
    put("sweep", sweep)
    put("placement", placement.name)
    put("window", window.name)
    put("autoGap", adjacentMs == null)
    adjacentMs?.let { put("adjacentMs", it) }
    put("sliding", sliding)
    put("minimum", minimum)
    put("bubbleSide", bubbleSide.name)
    put("details", details)
    put("bySize", bySize)
    putJsonObject("bubble") {
        with(bubble) {
            put("candle", candle); put("labels", labels); put("scale", scale)
            put("profile", profile); put("delta", delta)
            put("width", profileWidth); put("profileTransparency", profileTransparency)
            put("transparency", transparency); put("hideOverlaps", hideOverlaps)
            put("deltaFraction", deltaFraction); put("cvdCandles", cvdCandles)
        }
    }
    for (zone in BubbleZone.entries) putJsonObject(zone.name) {
        with(zones[zone]) {
            put("shape", shape.name); put("enabled", enabled)
            minimum?.let { put("minimum", it) }
            buy?.let { put("buy", it.toArgb()) }
            sell?.let { put("sell", it.toArgb()) }
            put("scale", scale); put("labels", labels)
            labelMinimum?.let { put("labelMinimum", it) }
        }
    }
    putJsonObject("footprint") {
        with(footprint) {
            put("candle", candle); put("poc", poc); put("profile", profile); put("cvd", cvd)
            put("heat", heat); put("showImbalance", showImbalance); put("volumeBars", volumeBars)
            put("deltaPercent", deltaPercent); put("patterns", patterns)
            put("mode", comparison.mode.name); put("ratio", comparison.ratioPercent)
            put("minVolume", comparison.minVolume); put("stack", comparison.stackSize)
            put("zero", comparison.includeZero)
        }
    }
    for (tool in FlowTool.entries) putJsonObject("panes-" + tool.name) {
        with(studiesFor(tool)) {
            put("split", split); put("cvd", cvd); put("delta", delta)
            putJsonArray("folded") { collapsed.filterValues { it }.keys.sorted().forEach { add(it) } }
        }
    }
}

private fun JsonObject.field(key: String) = get(key) as? JsonPrimitive
private fun JsonObject.flag(key: String, fallback: Boolean) = field(key)?.booleanOrNull ?: fallback
private fun JsonObject.number(key: String, fallback: Int, range: IntRange) =
    field(key)?.intOrNull?.takeIf { it in range } ?: fallback
private fun JsonObject.fraction(key: String, fallback: Float, range: ClosedFloatingPointRange<Float>) =
    field(key)?.floatOrNull?.takeIf { it in range } ?: fallback
private fun JsonObject.lots(key: String) = field(key)?.longOrNull?.takeIf { it > 0L }
private inline fun <reified T : Enum<T>> JsonObject.choice(key: String, fallback: T) =
    enumValues<T>().firstOrNull { it.name == field(key)?.contentOrNull } ?: fallback

internal fun FlowControls.restoreSettings(data: JsonObject) {
    tab = data.choice("tab", tab)
    data.field("seconds")?.intOrNull?.let { seconds ->
        runCatching { Timeframe.ofSeconds(seconds) }.getOrNull()?.let { period = it }
    }
    ticks = data.lots("ticks")?.takeIf { it in listOf(1L, 2L, 4L, 8L) } ?: ticks
    metric = data.choice("metric", metric)
    net = data.flag("net", net)
    threshold = data.lots("threshold")?.takeIf { it <= 999999 }?.toString() ?: threshold
    tapeSide = data.choice("tapeSide", tapeSide)
    grid = data.flag("grid", grid)
    merge = data.flag("merge", merge)
    sweep = data.flag("sweep", sweep)
    placement = data.choice("placement", placement)
    window = data.choice("window", window).takeUnless { it == BubbleWindow.SINGLE } ?: window
    adjacentMs = if (data.flag("autoGap", false)) null
        else data.lots("adjacentMs")?.takeIf { it <= 1000L } ?: adjacentMs
    sliding = data.flag("sliding", sliding)
    minimum = data.lots("minimum") ?: minimum
    bubbleSide = data.choice("bubbleSide", bubbleSide)
    details = data.flag("details", details)
    bySize = data.flag("bySize", bySize)
    (data["bubble"] as? JsonObject)?.let { v ->
        bubble = with(bubble) {
            copy(candle = v.flag("candle", candle), labels = v.flag("labels", labels),
                scale = v.fraction("scale", scale, .1f..5f), profile = v.flag("profile", profile),
                delta = v.flag("delta", delta), profileWidth = v.number("width", profileWidth, 5..50),
                profileTransparency = v.number("profileTransparency", profileTransparency, 0..100),
                transparency = v.number("transparency", transparency, 0..100),
                hideOverlaps = v.flag("hideOverlaps", hideOverlaps),
                deltaFraction = v.fraction("deltaFraction", deltaFraction, 0f..1f),
                cvdCandles = v.flag("cvdCandles", cvdCandles))
        }
    }
    fun rule(zone: BubbleZone): ZoneRule {
        val v = data[zone.name] as? JsonObject ?: return zones[zone]
        return with(zones[zone]) {
            copy(shape = v.choice("shape", shape), enabled = v.flag("enabled", enabled),
                minimum = v.lots("minimum"), scale = v.fraction("scale", scale, .1f..5f),
                labels = v.flag("labels", labels), labelMinimum = v.lots("labelMinimum"),
                buy = v.field("buy")?.intOrNull?.let { Color(it) }, sell = v.field("sell")?.intOrNull?.let { Color(it) })
        }
    }
    zones = BubbleZones(rule(BubbleZone.UPPER), rule(BubbleZone.LOWER), rule(BubbleZone.BODY))
    (data["footprint"] as? JsonObject)?.let { v ->
        footprint = with(footprint) {
            copy(candle = v.flag("candle", candle), poc = v.flag("poc", poc), profile = v.flag("profile", profile),
                cvd = v.flag("cvd", cvd), heat = v.fraction("heat", heat, .1f..5f),
                showImbalance = v.flag("showImbalance", showImbalance), volumeBars = v.flag("volumeBars", volumeBars),
                deltaPercent = v.flag("deltaPercent", deltaPercent), patterns = v.flag("patterns", patterns),
                comparison = ImbalanceSettings(v.choice("mode", comparison.mode),
                    v.number("ratio", comparison.ratioPercent, 100..10000), v.lots("minVolume") ?: comparison.minVolume,
                    v.number("stack", comparison.stackSize, 2..8), v.flag("zero", comparison.includeZero)))
        }
    }
    for (tool in FlowTool.entries) {
        val v = data["panes-" + tool.name] as? JsonObject ?: continue
        with(studiesFor(tool)) {
            split = v.fraction("split", split, 0f..1f)
            cvd = v.flag("cvd", cvd)
            delta = v.flag("delta", delta)
            collapsed.clear()
            (v["folded"] as? JsonArray)?.forEach { (it as? JsonPrimitive)?.contentOrNull?.let { id -> collapsed[id] = true } }
        }
    }
}

internal class FlowViewStore(private val store: SnapshotStore, id: String) {
    val templates = FlowTemplates(store)
    private val key = "view-v1-$id"
    private var last: String? = null
    fun restore(controls: FlowControls) {
        val saved = runCatching { store.read(key)?.let { Json.parseToJsonElement(it) as? JsonObject } }.getOrNull()
        if (saved != null) controls.restoreSettings(saved)
        last = saved?.toString()
    }
    fun save(data: JsonObject): Boolean {
        val next = data.toString()
        if (next == last) return true
        return runCatching { store.write(key, next); last = next }.isSuccess
    }
}

// Coalesce slider motion. Flush the current snapshot synchronously on tab/window disposal,
// even if the user exits before the debounce completes.
@Composable
internal fun SaveFlowSettings(tab: OrderFlowWorkspace, onFailure: () -> Unit) {
    val store = tab.preferences ?: return
    val failed by rememberUpdatedState(onFailure)
    LaunchedEffect(tab) {
        snapshotFlow { tab.controls.viewSettings() }.collectLatest { value ->
            delay(250)
            if (!store.save(value)) failed()
        }
    }
    DisposableEffect(tab) {
        onDispose { if (!store.save(tab.controls.viewSettings())) failed() }
    }
}
