package com.unitrading.android

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.unitrading.app.DesktopPanel
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.ui.TradingScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Read the actual Android windows. A host-only test cannot detect a Popup
 * which reverts to device density when the window manager attaches it. */
@SdkSuppress(minSdkVersion = 29)
class TabletWindowBoundsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun find(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        for (child in node.children) find(child, tag)?.let { return it }
        return null
    }

    private fun find(view: View, tag: String): SemanticsNode? {
        if (view is RootForTest) return find(view.semanticsOwner.unmergedRootSemanticsNode, tag)
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            find(view.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    // The chart toolbar scrolls horizontally on narrow workspaces. Bring the
    // tagged control into view before clicking, just as a user would by swiping.
    private fun revealInToolbar(node: SemanticsNode) {
        var ancestor = node.parent
        while (ancestor != null) {
            val config = ancestor.config
            if (config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null) {
                val target = node.positionInRoot.x + node.size.width / 2f
                val center = ancestor.boundsInRoot.center.x
                config.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(target - center, 0f)
                return
            }
            ancestor = ancestor.parent
        }
    }

    private fun withVisible(tag: String, action: (SemanticsNode) -> Unit) {
        val deadline = SystemClock.uptimeMillis() + 18000
        do {
            var done = false
            var failure: Throwable? = null
            instrumentation.runOnMainSync {
                try {
                    val node = WindowInspector.getGlobalWindowViews().asReversed()
                        .firstNotNullOfOrNull { find(it, tag) }
                    if (node != null && node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0) {
                        action(node)
                        done = true
                    } else if (node != null && node.size.width > 0) {
                        revealInToolbar(node)
                    }
                } catch (e: Throwable) {
                    failure = e
                }
            }
            failure?.let { throw it }
            if (done) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing tablet control $tag")
    }

    private fun click(tag: String) = withVisible(tag) { node ->
        check(node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true) { "Can't open $tag" }
    }

    @Test fun tabletWindowsUseDevicePixelBounds() {
        val context = instrumentation.targetContext
        assumeTrue(context.packageName.endsWith(".credentialtest"))
        assumeTrue(context.resources.configuration.smallestScreenWidthDp >= 600)
        val dp = context.resources.displayMetrics.density
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        runtime.desktopLayout.setOpen(DesktopPanel.ORDER, false)
        runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
        runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        fun measured(tag: String, maxWidth: Float, maxHeight: Float) {
            withVisible(tag) { }
            instrumentation.waitForIdleSync()
            withVisible(tag) { node ->
                val width = node.boundsInRoot.width / dp
                val height = node.boundsInRoot.height / dp
                val message = "$tag = $width x $height dp at density $dp"
                android.util.Log.i("TabletWindowTest", message)
                check(width in 200f..maxWidth && height in 100f..maxHeight) { message }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { TradingScreen(runtime) } }
            withVisible("tablet-workspace-header") { }
            click("open-settings")
            measured("settings-window", 611f, 695f)
            click("close-settings")
            click("chart-layout-menu")
            measured("chart-layout-choices", 380f, 514f)
            click("chart-layout-SINGLE")
            click("chart-indicators")
            measured("indicator-picker", 519f, 507f)
            click("indicator-section-pine")
            withVisible("indicator-pine-add-source") { }
            measured("indicator-picker", 519f, 507f)
            click("close-indicator-picker")
            click("chart-new-workspace")
            measured("workspace-new-menu", 246f, 594f)
            withVisible("workspace-copy") { }
            click("workspace-blank")
            withVisible("workspace-tab-c1") { }
        }
    }
}
