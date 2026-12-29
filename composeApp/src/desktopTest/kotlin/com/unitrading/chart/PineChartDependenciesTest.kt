package com.unitrading.chart

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

@OptIn(ExperimentalTestApi::class)
class PineChartDependenciesTest {
    @Test fun unrelatedInstallationPreservesIntrabarStateWhileNestedChangesRestartTheWorker() =
        runDesktopComposeUiTest(width = 320, height = 240) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val state = ChartPineState(scope)
            val spec = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
            val source = """
                //@version=6
                indicator("Counter")
                import Local/Wrapper/1 as w
                varip int ticks = 0
                ticks += 1
                plot(w.read() + ticks)
            """.trimIndent()
            val indicators = listOf(IndicatorConfig("counter", IndicatorKind.PINE, pineSource = source))
            val wrapper = "//@version=6\nlibrary(\"Wrapper\")\nimport Local/Base/1 as b\nexport read() => b.price()"
            val base = "//@version=6\nlibrary(\"Base\")\nexport price() => close"
            val installed = mapOf("Local/Base/1" to base, "Local/Wrapper/1" to wrapper)
            val libraries = mutableStateOf(installed)
            val close = mutableStateOf(8L)
            val active = mutableStateOf(true)
            fun awaitValue(value: Double): ChartPineState.Worker {
                waitUntil(timeoutMillis = 15_000) {
                    state.snapshot.value.workers.values.singleOrNull()?.run?.result?.plots?.single()?.values?.last() == value
                }
                return state.snapshot.value.workers.values.single()
            }
            try {
                setContent {
                    if (active.value) CompositionLocalProvider(LocalChartPineState provides state) {
                        rememberChartPine("feed", spec, Timeframe.M1, indicators, setOf("counter"),
                            listOf(Candle(0L, 4, 20, 1, close.value)), 0, -1, false, true, null, libraries = libraries.value)
                    }
                }
                val worker = awaitValue(9.0)
                runOnIdle {
                    libraries.value = installed + ("Other/Unused/1" to "// unrelated")
                    close.value = 9L
                }
                assertSame(worker.owner, awaitValue(11.0).owner)
                assertEquals(installed, state.snapshot.value.workers.keys.single().libraries)
                runOnIdle { active.value = false }
                waitForIdle()
                runOnIdle { close.value = 10L; active.value = true }
                assertSame(worker.owner, awaitValue(13.0).owner)
                runOnIdle { libraries.value = installed + ("Local/Base/1" to base.replace("close", "open")) }
                assertNotSame(worker.owner, awaitValue(5.0).owner)
            } finally {
                scope.cancel()
            }
        }
}
