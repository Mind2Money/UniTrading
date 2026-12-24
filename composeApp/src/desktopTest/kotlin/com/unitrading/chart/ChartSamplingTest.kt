package com.unitrading.chart

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import com.unitrading.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.SnapshotStore
import com.unitrading.ui.ChartSamplingRow
import com.unitrading.ui.TradingTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import com.unitrading.ui.OfflineOrderBroker
import com.unitrading.ui.TradingScreen
import com.unitrading.app.TradingRuntime
import androidx.compose.ui.input.key.Key
import com.unitrading.ui.CommunityActions
import com.unitrading.ui.LocalCommunity
import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.LocalChartPlatform
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ChartSamplingTest {
    private val pane = Rect(11f, 9f, 91f, 49f)
    private fun render(sampler: ChartSampler?, bounds: Rect = pane, scale: Float = 1f, paint: DrawScope.() -> Unit): IntArray {
        val bitmap = ImageBitmap(120, 72)
        CanvasDrawScope().draw(Density(scale), LayoutDirection.Ltr, Canvas(bitmap), Size(120f, 72f)) {
            drawRect(Color.White)
            clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) {
                drawChartContent(sampler, bounds, paint)
            }
        }
        return IntArray(120*72).also { bitmap.readPixels(it) }
    }

    @Test fun sampledResolutionAndBounds() {
        for (mode in ChartSampling.entries) for (monitor in listOf(1f,1.25f,1.5f,1.75f,2f)) {
            var count = 0
            val renderer = DesktopChartSampler(mode, ChartPixelBudget()) { w,h ->
                count++
                assertEquals(80*mode.quarters/4, w)
                assertEquals(40*mode.quarters/4, h)
                Surface.makeRasterN32Premul(w,h)
            }
            try {
                repeat(3) {
                    val pixels = render(renderer, scale=monitor) {
                        assertEquals(Size(120f,72f), size)
                        assertEquals(monitor,density)
                        drawRect(Color.Red,Offset(31f,17f),Size(24f,16f))
                    }
                    assertEquals(Color.Red.toArgb(),pixels[24*120+43])
                    assertEquals(Color.White.toArgb(),pixels[24*120+28])
                    assertEquals(Color.White.toArgb(),pixels[7*120+43])
                    assertEquals(mode,renderer.effective)
                }
                assertEquals(if (mode==ChartSampling.NATIVE) 0 else 1,count)
                assertTrue(render(renderer) {}.all { it == Color.White.toArgb() })
            } finally { renderer.release() }
        }
    }

    @Test fun resizeClippingAndNoGhosts() {
        val dims = mutableListOf<Pair<Int,Int>>()
        val sampler = DesktopChartSampler(ChartSampling.FINE, ChartPixelBudget()) { w,h ->
            dims += w to h
            Surface.makeRasterN32Premul(w,h)
        }
        try {
            val result = render(sampler,Rect(5.75f, 3.5f, 92.5f, 42.2f)) { drawRect(Color.Black) }
            assertEquals(Color.Black.toArgb(),result[7*120+8])
            assertEquals(Color.White.toArgb(),result[7*120+94])
            assertTrue(render(sampler) {}.all { it == Color.White.toArgb() })
            assertEquals(listOf(110 to 50,100 to 50),dims)
        } finally { sampler.release() }
    }

    @Test fun nativeBypassAndRealSupersampling() {
        fun picture(sampler: ChartSampler?) = render(sampler) {
            drawLine(Color.Black,Offset(15f,12f),Offset(88f,46f),1.7f)
        }
        val base = picture(null)
        for (mode in ChartSampling.entries) {
            val sampler = DesktopChartSampler(mode)
            try {
                val frame = picture(sampler)
                if (mode == ChartSampling.NATIVE) assertContentEquals(base,frame)
                else {
                    assertFalse(frame.contentEquals(base))
                    // Independent reference: supply enlarged coordinates and line width
                    // directly instead of applying the renderer's canvas transform.
                    val ratio = mode.quarters / 4f
                    val width = (80 * ratio).toInt()
                    val height = (40 * ratio).toInt()
                    val reference = ImageBitmap(width, height)
                    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(reference),
                        Size(width.toFloat(), height.toFloat())) {
                        drawRect(Color.White)
                        drawLine(Color.Black, Offset(4f * ratio, 3f * ratio),
                            Offset(77f * ratio, 37f * ratio), 1.7f * ratio)
                    }
                    val expected = render(null) {
                        drawImage(reference, dstOffset = IntOffset(11,9), dstSize = IntSize(80,40),
                            filterQuality = FilterQuality.Low)
                    }
                    // Premultiplied transparent layer vs opaque reference may round by one byte.
                    val delta = frame.indices.maxOf { kotlin.math.abs((frame[it] and 255) - (expected[it] and 255)) }
                    assertTrue(delta <= 1, "$mode maximum channel error $delta")
                    assertTrue(frame.any { (it and 255) in 1..254 })
                }
            } finally { sampler.release() }
        }
    }

    @Test fun budgetSharingAndFallback() {
        val shared = ChartPixelBudget(80L*40*4 + 100L*50)
        val first = DesktopChartSampler(ChartSampling.ULTRA, shared)
        val second = DesktopChartSampler(ChartSampling.ULTRA, shared)
        val third = DesktopChartSampler(ChartSampling.ULTRA, shared)
        try {
            render(first) {}; render(second) {}
            var calls = 0
            render(third) { calls++ }
            assertEquals(ChartSampling.ULTRA,first.effective)
            assertEquals(ChartSampling.FINE,second.effective)
            assertEquals(ChartSampling.NATIVE,third.effective)
            assertEquals(1,calls)
            first.release()
            render(third, Rect(8f, 10f, 68f, 40f)) {}
            assertEquals(ChartSampling.ULTRA,third.effective)
        } finally { first.release(); second.release(); third.release() }
        assertTrue(shared.acquire(80L*40*4 + 100L*50))
    }

    @Test fun allocationFailureFallsBackWithoutPaintingTwice() {
        val budget = ChartPixelBudget(50000)
        val sampler = DesktopChartSampler(ChartSampling.ULTRA,budget) { _,_ -> throw OutOfMemoryError("fixture") }
        var count = 0
        val frame = render(sampler) { count++; drawRect(Color.Blue) }
        assertEquals(1,count)
        assertEquals(Color.Blue.toArgb(), frame[25*120+48])
        assertEquals(ChartSampling.NATIVE,sampler.effective)
        sampler.release()
        assertTrue(budget.acquire(50000))
    }

    @Test fun highDensityUsesPhysicalPixelsWithoutMultiplyingByDpiAgain() {
        val cases = listOf(Triple(1920,1080,3840),Triple(3000,1800,4500),Triple(3840,2160,4800))
        for ((w,h,expected) in cases) {
            val attempted = mutableListOf<Int>()
            val renderer = DesktopChartSampler(ChartSampling.ULTRA,ChartPixelBudget()) { width,_ ->
                attempted += width
                throw IllegalStateException("record requests without allocating large surfaces")
            }
            CanvasDrawScope().draw(Density(2f),LayoutDirection.Ltr,Canvas(ImageBitmap(1,1)),
                Size(w.toFloat(),h.toFloat())) {
                drawChartContent(renderer,Rect(0f,0f,w.toFloat(),h.toFloat())) {}
            }
            assertEquals(expected, attempted.first())
            renderer.release()
        }
    }

    @Test fun selectionPersistsAndBadSettingsAreSafe() = runBlocking {
        val disk = MemorySnapshotStore()
        fun settings(store: SnapshotStore) = ChartSamplingSettings(store) { DesktopChartSampler(it) }
        assertEquals(ChartSampling.NATIVE,settings(disk).selected)
        settings(disk).select(ChartSampling.HIGH)
        assertEquals(ChartSampling.HIGH,settings(disk).selected)
        disk.write("chart-sampling-v1","bad")
        assertEquals(ChartSampling.NATIVE,settings(disk).selected)
        val fail = settings(object:SnapshotStore {
            override fun read(key: String) = "5"
            override fun write(key: String,value: String) { error("fixture") }
        })
        fail.select(ChartSampling.ULTRA)
        assertTrue(fail.failed)
        assertEquals(ChartSampling.FINE,fail.selected)
    }

    @Test fun allSettingsAreSelectable() = runDesktopComposeUiTest(width=480,height=280) {
        val settings=ChartSamplingSettings(MemorySnapshotStore()) { DesktopChartSampler(it) }
        setContent {
            val scope=rememberCoroutineScope()
            TradingTheme { ChartSamplingRow(settings) { scope.launch { settings.select(it) } } }
        }
        for (mode in listOf(ChartSampling.HIGH, ChartSampling.FINE, ChartSampling.ULTRA, ChartSampling.NATIVE)) {
            val option=onNodeWithTag("settings-chart-sampling-${mode.name}")
            option.assertIsDisplayed().performClick()
            waitUntil(timeoutMillis=10000) { settings.selected==mode && !settings.saving }
            option.assertIsSelected()
        }
    }

    @Test fun fullDesktopChartSwitchPreservesGeometryAndSaveKeys() = runDesktopComposeUiTest(width=1440,height=960) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(),listOf(broker)).apply { paused.value = true }
        val tabs = mutableListOf<String>()
        val actions = CommunityActions({},{}).apply { saveLayout = { tabs.add(it) } }
        val initial = desktopSampling
        val frames = mutableListOf<DesktopChartSampler>()
        val settings = ChartSamplingSettings(MemorySnapshotStore()) { mode ->
            DesktopChartSampler(mode).also { frames.add(it) }
        }
        try {
            desktopSampling = settings
            setContent {
                CompositionLocalProvider(LocalCommunity provides actions, LocalDensity provides Density(1f),
                    LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            val chart = onNodeWithTag("trading-chart")
            val bounds = chart.fetchSemanticsNode().boundsInRoot
            for (mode in listOf(ChartSampling.FINE, ChartSampling.HIGH, ChartSampling.ULTRA, ChartSampling.NATIVE)) {
                settings.select(mode)
                waitForIdle()
                chart.captureToImage()
                assertEquals(bounds,chart.fetchSemanticsNode().boundsInRoot)
                assertTrue(frames.any { it.effective==mode },mode.name)
                chart.performMouseInput { click(center) }
                chart.performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.S); keyUp(Key.CtrlLeft) }
            }
            runOnIdle { assertEquals(List(4) { "main" },tabs) }
            assertTrue(broker.placed.isEmpty())
            assertTrue(frames.all { it.effective==ChartSampling.NATIVE })
        } finally { desktopSampling = initial }
    }
}
