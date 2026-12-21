package com.unitrading

import com.unitrading.app.TradingRuntime
import com.unitrading.license.Live
import com.unitrading.ui.CommunityActions
import java.io.IOException
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Only the Windows app installs this bridge. No broker or login data is exposed to the layout client. */
internal class WindowsCommunity(
    private val runtime: TradingRuntime,
    private val session: DesktopWorkspaceSessionStore,
) : Live.Host {
    val actions = CommunityActions(Live::openCommunity, Live::openLayouts).apply {
        anchored = { tab, box -> Live.openLayoutsAt(tab, box.left, box.top, box.right, box.bottom) }
    }

    fun start() = Live.start(this)
    fun stop() = Live.stop()
    override fun dark(systemDark: Boolean) = runtime.theme.settings.value.preset.isDark(systemDark)
    override fun selectedTab(): String = runtime.desktopLayoutTarget?.invoke().orEmpty()

    // SwingWorker may wait for the main dispatcher. The main thread must never wait on itself.
    override fun save() {
        check(!SwingUtilities.isEventDispatchThread())
        runBlocking(Dispatchers.Main) {
            val tab = selectedTab()
            if (tab.isBlank()) throw IOException("请先打开图表并完成当前交易操作")
            val saver = runtime.desktopWorkspaceSaver
            if (saver?.invoke() != true || saver !== runtime.desktopWorkspaceSaver || selectedTab() != tab) {
                throw IOException("工作区已改变或保存失败，请核对后重试")
            }
        }
    }

    override fun install(tab: String, before: Map<String, ByteArray>, after: Map<String, ByteArray>) {
        check(SwingUtilities.isEventDispatchThread())
        if (tab.isBlank() || selectedTab() != tab) throw IOException("请先完成当前操作并核对标签页")
        session.installLayout(before, after) {
            runtime.reloadChartWorkspace("theme-v1.json" in after)
        }
    }
}
