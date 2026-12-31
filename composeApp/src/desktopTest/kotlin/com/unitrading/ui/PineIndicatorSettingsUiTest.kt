package com.unitrading.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.PineIndicatorPack
import com.unitrading.chart.PineOutputStyle
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.pine.outputSpecs
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorInterval
import com.unitrading.chart.IndicatorIntervalRange
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.indicatorTitle
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.compilePine
import com.unitrading.chart.pine.pineInputAnchors
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PineIndicatorSettingsUiTest {
    private val store = MemorySnapshotStore()
    private val controller = IndicatorController(store)
    private val edited = """//@version=6
indicator("Custom", overlay=false)
plot(close, "Close")"""

    private fun ComposeUiTest.render(source: String = DEFAULT_PINE_SOURCE, hidden: Boolean = false, other: Boolean = false) {
        val first = IndicatorConfig("pine", IndicatorKind.PINE, visible = !hidden, pineSource = source)
        val configs = listOfNotNull(first, if (other) first.copy(id = "other", pineSource = edited) else null)
        runBlocking { controller.apply(IndicatorSettings(configs)) }
        setContent {
            TradingTheme {
                var open by remember { mutableStateOf(false) }
                TextButton({ open = true }, Modifier.testTag("open-indicators")) { Text("Pine 设置") }
                if (open) IndicatorSettingsDialog(controller, "pine", first.indicatorTitle()) { open = false }
            }
        }
        openIndicators()
    }

    private fun ComposeUiTest.openIndicators() = onNodeWithTag("open-indicators").performClick()
    private fun ComposeUiTest.source() = onNodeWithTag("indicator-pine-source-0").performScrollTo()

    private fun ComposeUiTest.pickChartAnchor() {
        val chart = onNodeWithTag("trading-chart")
        val geometry = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        val top = geometry.substringAfter("plotTop:").substringBefore(';').toFloat()
        val bottom = geometry.substringAfter("plotBottom:").substringBefore(';').toFloat()
        chart.performMouseInput { click(Offset(width * .65f, top + (bottom - top) * .55f)) }
    }

    @Test fun packagedEmaStyleSurvivesReopeningAndCancelOnANarrowScreen() = runDesktopComposeUiTest(width = 360, height = 780) {
        val pack = PineIndicatorPack()
        val source = runBlocking { pack.source(pack.entries().single { it.id == "exponential-moving-average" }) }
        val id = compilePine(source).outputSpecs(emptyMap()).single().id
        val tag = "pine-output-$id"
        fun styleTab() {
            onNodeWithTag("indicator-settings-tab-style").performClick()
            waitUntilExactlyOneExists(hasTestTag(tag), timeoutMillis = 5_000)
        }
        fun close(button: String) {
            onNodeWithTag(button).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        }
        render(source)
        styleTab()
        onNodeWithTag("$tag-width-3").performClick()
        onNodeWithTag("$tag-pattern-DASHED").performClick()
        onNodeWithTag("$tag-swatch-805AD5").performScrollTo().performClick()
        close("indicators-save")
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals(source, saved.pineSource)
        assertTrue(saved.pineInputs.isEmpty())
        assertEquals(mapOf(id to PineOutputStyle(0x805AD5, 3, IndicatorLinePattern.DASHED)), saved.pineStyles)
        openIndicators()
        styleTab()
        onNodeWithTag("$tag-width-3").assertIsSelected()
        onNodeWithTag("$tag-pattern-DASHED").assertIsSelected()
        onNodeWithTag("indicator-settings-reset").performClick()
        close("indicator-settings-close")
        assertEquals(saved, IndicatorController(store).settings.value.indicators.single())
        openIndicators()
        styleTab()
        onNodeWithTag("indicator-settings-reset").performClick()
        onNodeWithTag("$tag-width-1").assertIsSelected()
        close("indicators-save")
        assertTrue(IndicatorController(store).settings.value.indicators.single().pineStyles.isEmpty())
    }

    @Test fun selectingFromTheChartPersistsBothAnchorsAndUpdatesTheChart() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        val source = """
            //@version=6
            indicator("Price anchor", overlay=true, precision=2)
            from = input.time(timestamp("2020-01-01T00:00:00Z"), "Date", inline="P")
            level = input.price(5500, "Level", inline="P")
            plot(time >= from ? level : na)
        """.trimIndent()
        val anchors = pineInputAnchors(compilePine(source).inputs).single()
        val time = requireNotNull(anchors.time)
        val price = requireNotNull(anchors.price)
        val saved = runtime.indicatorsForChart("main")
        runBlocking { assertTrue(saved.apply(IndicatorSettings(listOf(IndicatorConfig("anchor", IndicatorKind.PINE, pineSource = source))))) }
        setContent { TradingTheme { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) } } }
        val row = onNodeWithTag("indicator-row-anchor")
        fun readoutIs(text: String) = onAllNodes(hasAnyAncestor(hasTestTag("indicator-row-anchor")) and hasText(text),
            useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        waitUntil(conditionDescription = "Initial indicator value", timeoutMillis = 10_000) { readoutIs("5500.00") }
        row.performMouseInput { moveTo(center) }
        onNodeWithTag("indicator-row-settings-anchor").performClick()
        val picker = "pine-anchor-pick-0-${anchors.key}"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(picker).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(picker).performScrollTo().performClick()
        onNodeWithTag("pine-anchor-prompt").assertIsDisplayed()
        pickChartAnchor()
        waitUntil(conditionDescription = "Chart selection reopens the indicator settings", timeoutMillis = 5_000) {
            onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { saved.settings.value.indicators.single().pineInputs.size == 2 }
        val persisted = runtime.indicatorsForChart("main").settings.value.indicators.single().pineInputs
        val selectedTime = time.parse(persisted.getValue(time.key)) as Double
        val selectedPrice = price.parse(persisted.getValue(price.key)) as Double
        assertTrue(broker.history(broker.spec.symbol, Timeframe.M5).any { it.timeMs == selectedTime.toLong() })
        assertTrue(selectedPrice.isFinite())
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("pine-anchor-prompt").fetchSemanticsNodes().isEmpty() }
        val readout = broker.spec.formatPrice(requireNotNull(broker.spec.parsePrice(selectedPrice.toString())))
        waitUntil(conditionDescription = "Recalculated indicator value", timeoutMillis = 5_000) { readoutIs(readout) }
    }

    @Test fun confirmsSourceAndEnumBeforeAddingTheIndicator() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        val source = """
            //@version=6
            indicator("Confirmed settings", overlay=true, precision=0)
            enum Mode
                fast = "Fast mode"
                slow = "Slow mode"
                hidden = "Hidden mode"
            price = input.source(close, "Price source", confirm=true)
            mode = input.enum(Mode.fast, "Speed", options=[Mode.fast, Mode.slow], group="Signals", confirm=true)
            plot(price == high and mode == Mode.slow ? 42 : 7)
        """.trimIndent()
        val (price, mode) = compilePine(source).inputs
        val controller = runtime.indicatorsForChart("main")
        setContent { TradingTheme { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) } } }
        onNodeWithTag("chart-indicators").performClick()
        onNodeWithTag("indicator-import-open").performClick()
        onNodeWithTag("indicator-import-paste-tab").performClick().assertIsSelected()
        onNodeWithTag("indicator-import-apply").assertIsOn()
        onNodeWithTag("indicator-pine-add-source").performTextInput(source)
        onNodeWithTag("indicator-pine-add").performClick()
        waitUntilExactlyOneExists(hasTestTag("pine-input-confirmation"), timeoutMillis = 10_000)
        assertTrue(controller.settings.value.indicators.isEmpty())
        onNodeWithTag("pine-input-0-${price.key}").performClick()
        onNodeWithText("high", substring = false).performClick()
        onNodeWithTag("pine-input-0-${mode.key}").performClick()
        onNodeWithText("Hidden mode").assertDoesNotExist()
        onNodeWithText("Slow mode").performClick()
        onNodeWithTag("pine-input-confirm").performClick()
        waitUntil(timeoutMillis = 5_000) { controller.settings.value.indicators.size == 1 }
        val persisted = controller.settings.value.indicators.single()
        assertEquals(mapOf(price.key to "high", mode.key to "Mode.slow"), persisted.pineInputs)
        onNodeWithTag("close-indicator-picker").performClick()
        waitUntilAtLeastOneExists(hasAnyAncestor(hasTestTag("indicator-row-${persisted.id}")) and hasText("42"), timeoutMillis = 8_000)
        val restored = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).indicatorsForChart("main")
        assertEquals(persisted.pineInputs, restored.settings.value.indicators.single().pineInputs)
    }

    @Test fun importingAnIndicatorPromptsForItsConfirmedAnchorsInOrder() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        val source = """
            //@version=6
            indicator("Anchor confirmation", overlay=true)
            from = input.time(timestamp("2020-01-01T00:00:00Z"), "Date", inline="P", confirm=true)
            level = input.price(5500.0, "Level", inline="P", confirm=true)
            other = input.price(5510.0, "Other level", confirm=true)
            plot(time >= from ? level : other)
        """.trimIndent()
        val anchors = pineInputAnchors(compilePine(source).inputs)
        assertEquals(2, anchors.size)
        val controller = runtime.indicatorsForChart("main")
        setContent { TradingTheme { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) } } }
        onNodeWithTag("chart-indicators").performClick()
        onNodeWithTag("indicator-import-open").performClick()
        onNodeWithTag("indicator-import-paste-tab").performClick().assertIsSelected()
        onNodeWithTag("indicator-import-apply").assertIsOn()
        onNodeWithTag("indicator-pine-add-source").performTextInput(source)
        onNodeWithTag("indicator-pine-add").performClick()
        for (anchor in anchors) {
            val prompt = hasTestTag("pine-anchor-prompt") and hasText("点击图表设置 ${anchor.title}")
            waitUntil(conditionDescription = anchor.title, timeoutMillis = 10_000) {
                onAllNodes(prompt).fetchSemanticsNodes().isNotEmpty()
            }
            pickChartAnchor()
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { controller.settings.value.indicators.single().pineInputs.size == 3 }
        assertEquals(anchors.flatMap { listOfNotNull(it.time?.key, it.price?.key) }.toSet(),
            runtime.indicatorsForChart("main").settings.value.indicators.single().pineInputs.keys)
    }

    @Test fun editingOnePineScriptLeavesOtherInstancesIntactAndCancelRestoresItsSource() =
        runDesktopComposeUiTest(width = 360, height = 480) {
            render(other = true)
            source().assertTextContains(DEFAULT_PINE_SOURCE)
            source().performTextReplacement(edited.replace("Custom", "Edited"))
            onNodeWithTag("indicators-save").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
            val saved = IndicatorController(store).settings.value.indicators
            assertEquals(listOf(edited.replace("Custom", "Edited"), edited), saved.map { it.pineSource })
            openIndicators()
            source().assertTextContains(edited.replace("Custom", "Edited"))
            source().performTextReplacement(DEFAULT_PINE_SOURCE)
            onNodeWithTag("indicators-cancel").performClick()
            assertEquals(saved, IndicatorController(store).settings.value.indicators)
        }

    @Test fun syntaxAndUnsupportedApiErrorsIdentifyTheHiddenScriptWithoutSaving() = runDesktopComposeUiTest(width = 360, height = 360) {
        render(hidden = true)
        val baseline = controller.settings.value
        val stored = store.read("indicators-v1")

        fun reject(line: String, expectedText: String) {
            source().performTextReplacement("//@version=6\nindicator(\"Broken\")\n$line")
            onNodeWithTag("indicators-save").assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("indicator-pine-error").assertIsDisplayed().assertTextContains("第 3 行", substring = true)
                .assertTextContains(expectedText, substring = true)
            onNodeWithTag("indicators-save").assertIsNotEnabled()
            assertEquals(baseline, controller.settings.value)
            assertEquals(stored, store.read("indicators-v1"))
        }
        reject("plot(close", "未闭合")
        reject("plot(request.unsupported())", "request.unsupported")
        onNodeWithTag("indicators-cancel").assertIsEnabled().performClick()
        onNodeWithTag("indicator-settings").assertDoesNotExist()
    }

    @Test fun anOversizedPasteLeavesTheSourceIntactAndBlankSourceCannotBeSaved() = runDesktopComposeUiTest(width = 360, height = 480) {
        render()
        source().performTextReplacement("x".repeat(MAX_PINE_SOURCE_LENGTH + 1))
        source().assertTextContains(DEFAULT_PINE_SOURCE)
        onNodeWithText("超长输入未应用", substring = true, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        source().performTextReplacement("")
        onNodeWithTag("indicators-save").assertIsNotEnabled()
        onNodeWithText("请输入 Pine 源码。", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun searchExpandsMatchesWithoutLosingCollapsedGroupsOrEditingTheDraft() = runDesktopComposeUiTest(width = 420, height = 680) {
        val script = """
            indicator("Averages")
            fast = input.int(5, "Fast", group="Periods")
            slow = input.int(21, "Slow", group="Periods")
            plot(close)
        """.trimIndent()
        val tags = compilePine(script).inputs.associate { it.title to "pine-input-0-${it.key}" }
        val fast = tags.getValue("Fast")
        val slow = tags.getValue("Slow")
        render(script)
        waitUntilExactlyOneExists(hasTestTag(fast), timeoutMillis = 5_000)
        onNodeWithTag(fast).performTextReplacement("9")
        onNodeWithText("Periods").performClick()
        onNodeWithTag(fast).assertDoesNotExist()
        onNodeWithTag("pine-search").performTextReplacement("sLoW")
        onNodeWithTag(slow).assertExists()
        onNodeWithTag(fast).assertDoesNotExist()
        onNodeWithTag("pine-search-clear").performClick()
        onNodeWithTag(slow).assertDoesNotExist()
        onNodeWithTag("pine-changed-only").performClick().assertIsOn()
        onNodeWithTag(fast).assertTextContains("9")
        onNodeWithTag(slow).assertDoesNotExist()
        onNodeWithTag("pine-search").performTextReplacement("Periods")
        onNodeWithTag(fast).performTextReplacement("5")
        onNodeWithTag("pine-empty-filter").assertIsDisplayed()
        onNodeWithTag("indicators-cancel").performClick()
        val restored = IndicatorController(store)
        assertEquals(1, restored.pineCollapsedGroups("pine").size)
        assertTrue(restored.pineCollapsedGroups("other").isEmpty())
        assertTrue(restored.settings.value.indicators.single().pineInputs.isEmpty())
        openIndicators()
        waitUntilExactlyOneExists(hasText("Periods"), timeoutMillis = 5_000)
        onNodeWithTag(fast).assertDoesNotExist()
        onNodeWithText("Periods").performClick()
        onNodeWithTag(fast).assertTextContains("5")
    }

    @Test fun invalidSourceKeepsLastInputsAndQuickSaveRebindsAfterLineMove() = runDesktopComposeUiTest(width = 520, height = 710) {
        val script = """
            indicator("Original")
            period = input.int(8, "Period")
            plot(ta.sma(close, period))
        """.trimIndent()
        val field = "pine-input-0-" + compilePine(script).inputs.single().key
        render(script)
        waitUntilExactlyOneExists(hasTestTag(field), timeoutMillis = 5_000)
        onNodeWithTag(field).performTextReplacement("13")
        onNodeWithTag("pine-source-disclosure-0").performScrollTo().performClick()
        source().performTextReplacement(script + "\nplot(close")
        waitUntilExactlyOneExists(hasTestTag("indicator-pine-error"), timeoutMillis = 5_000)
        onNodeWithTag("indicator-pine-error").assertTextContains("Original", substring = true).assertTextContains("第 4 行", substring = true)
        onNodeWithTag(field).assertTextContains("13")
        assertEquals(script, controller.settings.value.indicators.single().pineSource)
        val moved = "//@version=6\n$script"
        source().performTextReplacement(moved)
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals(moved, saved.pineSource)
        assertEquals(mapOf(compilePine(moved).inputs.single().key to "13"), saved.pineInputs)
    }

    @Test fun scalarInputsCanBeEditedValidatedSavedAndRestored() = runDesktopComposeUiTest(width = 480, height = 650) {
        val inputSource = """
            //@version=6
            indicator("Options", overlay=true)
            count = input.int(6, "Blocks", minval=1, maxval=10)
            show = input.bool(false, "Show signals")
            tint = input.color(color.rgb(194, 25, 25), "Tint")
            plot(show ? close : na, color=tint)
        """.trimIndent()
        val keys = compilePine(inputSource).inputs.associate { it.title to it.key }
        render(inputSource)
        val countTag = "pine-input-0-${keys.getValue("Blocks")}"
        val showTag = "pine-input-0-${keys.getValue("Show signals")}"
        val tintTag = "pine-input-0-${keys.getValue("Tint")}"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(countTag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().performTextReplacement("11")
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().performTextReplacement("8")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag(showTag).performScrollTo().performClick().assertIsOn()
        onNodeWithTag("indicator-settings-tab-style").performClick()
        onNodeWithTag(tintTag).performScrollTo().performTextReplacement("#112233")
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals(inputSource, saved.pineSource)
        assertEquals(mapOf(keys.getValue("Blocks") to "8", keys.getValue("Show signals") to "true", keys.getValue("Tint") to "#112233"), saved.pineInputs)
        openIndicators()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(countTag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().assertTextContains("8")
        onNodeWithTag(showTag).performScrollTo().assertIsOn()
        onNodeWithTag("indicator-settings-tab-style").performClick()
        onNodeWithTag(tintTag).performScrollTo().assertTextContains("#112233")
        onNodeWithTag("indicator-settings-tab-inputs").performClick()
        onNodeWithTag("indicator-settings-reset").performClick()
        onNodeWithTag(countTag).performScrollTo().assertTextContains("6")
    }

    @Test fun fibInputsKeepEachSwitchValueAndColorTogetherAndResetOnlyThisScript() =
        runDesktopComposeUiTest(width = 780, height = 900) {
            val pack = PineIndicatorPack()
            val source = runBlocking { pack.source(pack.entries().single { it.id == "auto-fib-extension" }) }
            val keys = compilePine(source).inputs.associate { it.title to it.key }
            fun tag(variable: String) = "pine-input-0-" + keys.getValue(variable)
            fun field(variable: String) = onNodeWithTag(tag(variable))
            render(source, hidden = true, other = true)
            waitUntilExactlyOneExists(hasTestTag(tag("show_0_65")), timeoutMillis = 5_000)
            onNodeWithText("show_0_65").assertDoesNotExist()
            val toggle = field("show_0_65").performScrollTo().assertIsOff()
            val number = field("value_0_65").assertIsNotEnabled()
            val color = onNodeWithTag("pick-" + tag("color_0_65")).assertIsNotEnabled()
            val cell = number.fetchSemanticsNode().boundsInRoot
            assertEquals(cell.center.y, toggle.fetchSemanticsNode().boundsInRoot.center.y, 1f)
            assertEquals(cell.center.y, color.fetchSemanticsNode().boundsInRoot.center.y, 1f)
            val left = field("value_0_618").fetchSemanticsNode().boundsInRoot
            assertTrue(left.right < cell.left)
            assertEquals(left.center.y, cell.center.y, 1f)
            toggle.performClick().assertIsOn()
            color.assertIsEnabled()
            number.assertIsEnabled().performTextReplacement("0.667")
            toggle.assertIsOn()
            color.assertIsEnabled().performClick()
            val palette = "pick-" + tag("color_0_65")
            onNodeWithTag("$palette-swatch-805AD5").performScrollTo().performClick()
            onNodeWithTag("$palette-close").performScrollTo().performClick()
            onNodeWithTag("indicator-settings-tab-visibility").performClick()
            onNodeWithTag("indicator-visibility-days").performScrollTo().performClick()
            onNodeWithTag("indicators-save").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
            val saved = controller.settings.value.indicators
            assertEquals("0.667", saved.first().pineInputs[keys.getValue("value_0_65")])
            assertTrue(saved.first().pineInputs.getValue(keys.getValue("color_0_65")).startsWith("#805AD5"))
            assertFalse(saved.first().visibility.intervals.getValue(IndicatorInterval.DAYS).enabled)
            openIndicators()
            waitUntilExactlyOneExists(hasTestTag(tag("value_0_65")), timeoutMillis = 5_000)
            field("value_0_65").assertTextContains("0.667")
            onNodeWithTag("indicator-settings-reset").performClick()
            field("value_0_65").assertTextContains("0.65").assertIsNotEnabled()
            onNodeWithTag("indicators-save").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
            val reset = IndicatorController(store).settings.value.indicators
            assertEquals(IndicatorConfig("pine", IndicatorKind.PINE, visible = false, pineSource = source), reset.first())
            assertEquals(saved.last(), reset.last())
        }

    @Test fun customInlineInputsStackOnPhoneAndKeepAlphaAndGroupBoundaries() =
        runDesktopComposeUiTest(width = 360, height = 700) {
            val script = """
                //@version=6
                indicator("Custom ranges")
                east = input.bool(true, "", inline="one", group="Session")
                ink = input.color(#00FF0080, "", group="Session", inline="one", active=east)
                top = input.float(0.75, "", group="Session", inline="one", active=east)
                west = input.bool(false, "", inline="one", group="Session")
                bottom = input.int(2, "", inline="one", group="Session", active=west)
                unrelated = input.int(12, "Length", inline="one", group="Other")
                plot(east ? close + top : na, color=ink)
            """.trimIndent()
            val keys = compilePine(script).inputs.associate { it.title to it.key }
            fun tag(name: String) = "pine-input-0-" + keys.getValue(name)
            render(script)
            waitUntilExactlyOneExists(hasTestTag(tag("top")), timeoutMillis = 5_000)
            val first = onNodeWithTag(tag("top")).fetchSemanticsNode().boundsInRoot
            val next = onNodeWithTag(tag("bottom")).assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
            assertTrue(first.bottom < next.top)
            onNodeWithTag(tag("Length")).assertTextContains("12")
            val palette = "pick-" + tag("ink")
            onNodeWithTag(palette).performScrollTo().performClick()
            onNodeWithTag("$palette-hex").performScrollTo().performTextReplacement("#112233")
            onNodeWithTag("$palette-close").performScrollTo().performClick()
            onNodeWithTag(tag("west")).performScrollTo().performClick()
            onNodeWithTag(tag("bottom")).assertIsEnabled().performTextReplacement("3")
            onNodeWithTag("indicators-save").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
            val saved = controller.settings.value.indicators.single()
            assertEquals("#11223380", saved.pineInputs[keys.getValue("ink")])
            assertEquals("3", saved.pineInputs[keys.getValue("bottom")])
            assertEquals("true", saved.pineInputs[keys.getValue("west")])
            assertEquals(script, saved.pineSource)
        }

    @Test fun mixedInlineBooleanInputsUseCheckboxesAndRestoreSavedValues() = runDesktopComposeUiTest(width = 360, height = 600) {
        val inputSource = """
            //@version=6
            indicator("Mixed inputs")
            showBand = input.bool(true, "Show band", inline="band", tooltip="Show the upper band")
            width = input.int(2, "Width", inline="band")
            showLevels = input(false, "Show levels", inline="levels")
            mode = input.string("false", "Mode", options=["false", "true"], inline="levels")
            plot(showBand or showLevels ? close + width : na)
        """.trimIndent()
        val keys = compilePine(inputSource).inputs.associate { it.title to it.key }
        fun tag(title: String) = "pine-input-0-${keys.getValue(title)}"
        fun field(title: String) = onNodeWithTag(tag(title))
        render(inputSource)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag("Show band")).fetchSemanticsNodes().isNotEmpty() }
        field("Show band").performScrollTo().assertIsOn().performTouchInput { click() }
        field("Show band").assertIsOff()
        field("Show levels").performScrollTo().assertIsOff().performClick().assertIsOn()
        field("Width").performScrollTo().assertTextContains("2")
        field("Mode").performScrollTo().assertTextContains("false")
        onNodeWithTag("pine-help-${keys.getValue("Show band")}").performScrollTo().performClick()
        onNodeWithText("Show the upper band").assertIsDisplayed()
        onNodeWithText("关闭").performClick()
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals(mapOf(keys.getValue("Show band") to "false", keys.getValue("Show levels") to "true"), saved.pineInputs)

        openIndicators()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag("Show band")).fetchSemanticsNodes().isNotEmpty() }
        field("Show band").performScrollTo().assertIsOff()
        field("Show levels").performScrollTo().assertIsOn()
    }

    @Test fun enumInputCanBeChangedAndRestored() = runDesktopComposeUiTest(width = 480, height = 650) {
        val inputSource = """
            //@version=6
            indicator("Enum")
            enum Direction
                Up = "上涨"
                Down = "下跌"
            selected = input.enum(Direction.Up, "方向")
            plot(selected == Direction.Up ? 1 : -1)
        """.trimIndent()
        val key = compilePine(inputSource).inputs.single().key
        val tag = "pine-input-0-$key"
        render(inputSource)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().assertTextContains("上涨").performClick()
        onNodeWithText("下跌").performClick()
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        assertEquals("Direction.Down", IndicatorController(store).settings.value.indicators.single().pineInputs[key])
        openIndicators()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().assertTextContains("下跌")
    }

    @Test fun liqSweepSettingsShowTheOriginalEnglishText() = runDesktopComposeUiTest(width = 680, height = 720) {
        val source = checkNotNull(javaClass.getResourceAsStream("/pine-v6/liq-sweep-ifvg.pine")).bufferedReader().use { it.readText() }
        val program = compilePine(source)
        val ny = program.inputs.single { it.title == "NY levels" }
        render(source)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ny.title).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("LiqSweep+iFVG 设置").assertIsDisplayed()
        onNodeWithText(ny.group).assertIsDisplayed()
        onNodeWithTag("pine-help-${ny.key}").performClick()
        onNodeWithText(ny.tooltip).assertIsDisplayed()
        onNodeWithText("关闭").performClick()
        val trigger = program.inputs.single { it.title == "Trigger after a raid" }
        val field = onNodeWithTag("pine-input-0-${trigger.key}").performScrollTo()
        field.assertTextContains("iFVG inversion").performClick()
        onNodeWithText("Return through level").performClick()
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals("Return through level", saved.pineInputs[trigger.key])
        assertEquals(source, saved.pineSource)
    }

    @Test fun groupedSessionTimeEditorsKeepOvernightAndStoredDays() = runDesktopComposeUiTest(width = 400, height = 720) {
        val script = """
            //@version=6
            indicator("Sessions")
            grp = "America/New_York"
            on = input.bool(true, "Asia levels", inline="asia", group=grp)
            session = input.session("2000-0100:23456", "", inline="asia", group=grp)
            plot(on and not na(time(timeframe.period, session)) ? close : na)
        """.trimIndent()
        val specs = compilePine(script).inputs
        assertEquals(listOf("America/New_York", "America/New_York"), specs.map { it.group })
        assertEquals(listOf("asia", "asia"), specs.map { it.inline })
        assertFalse(specs[1].showTitle)
        render(script)
        val tag = "pine-input-0-${specs[1].key}"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("$tag-start").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("America/New_York").assertIsDisplayed()
        val row = onNodeWithTag("pine-input-0-${specs[0].key}").fetchSemanticsNode().boundsInRoot
        val field = onNodeWithTag("$tag-start").assertTextContains("20:00").fetchSemanticsNode().boundsInRoot
        assertTrue(row.left < field.left && row.top < field.bottom && field.top < row.bottom)
        onNodeWithTag("$tag-end").assertTextContains("01:00").performTextReplacement("01:30")
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val restored = IndicatorController(store).settings.value.indicators.single()
        assertEquals("2000-0130:23456", restored.pineInputs[specs[1].key])
    }

    @Test fun visibilityRangesPersistAndUseTheDisplayedIntervalUnits() = runDesktopComposeUiTest(width = 840, height = 680) {
        render()
        onNodeWithTag("indicator-settings-tab-visibility").performClick()
        onNodeWithTag("indicator-visibility-minutes-from").performTextReplacement("5")
        onNodeWithTag("indicator-visibility-minutes-through").performTextReplacement("2")
        onNodeWithTag("indicators-save").assertIsNotEnabled()
        onNodeWithTag("indicator-visibility-minutes-through").performTextReplacement("15")
        onNodeWithTag("indicator-visibility-range").performClick().assertIsOff()
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val range = IndicatorController(store).settings.value.indicators.single().visibility
        assertEquals(IndicatorIntervalRange(true, 5, 15), range.range(IndicatorInterval.MINUTES))
        assertFalse(range.includes(Timeframe.M1, false))
        assertTrue(range.includes(Timeframe.M5, false))
        assertTrue(range.includes(Timeframe.H1, false))
        assertFalse(range.includes(Timeframe.M5, true))
    }

}
