package com.unitrading

import com.unitrading.chart.pine.enableLicenses
import com.unitrading.app.TradingRuntime
import com.unitrading.license.Live
import com.unitrading.license.LayoutTabs
import com.unitrading.ui.LayoutCatalog
import com.unitrading.ui.LayoutEntry
import com.unitrading.ui.renderTradeImage
import kotlinx.coroutines.withContext
import com.unitrading.ui.CommunityActions
import java.io.IOException
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Desktop community bridge for Windows and macOS. No broker or login data is exposed to the layout client. */
internal class WindowsCommunity(
    private val runtime: TradingRuntime,
    private val session: DesktopWorkspaceSessionStore,
) : Live.Host {
    private val device = com.unitrading.cloud.DeviceLayouts(session)
    private val links = com.unitrading.cloud.LocalLayoutLinks(session)
    override fun uploaded(revision: String, archive: ByteArray) {
        session.marks.saved(revision,com.unitrading.cloud.CloudArchive.decode(archive))
    }
    override fun aliases(save: Boolean, session: Long): Int = runBlocking {
        com.unitrading.cloud.syncAliases(runtime,LayoutTabs.owner(),save,{ LayoutTabs.activeSession() == session }) {
            LayoutTabs.aliases(session,it)
        }
    }
    override fun readLinks(user: String) = links.load(user).mapValues { (_, b) ->
        Live.Link(b.title,b.revision,b.flags,b.automatic)
    }
    override fun saveLinks(user: String, links: Map<String,Live.Link>) {
        runCatching { this.links.save(user,links.mapValues { (_, b) ->
            com.unitrading.cloud.LocalLink(b.title(),b.revision(),b.flags(),b.automatic())
        }) }.onFailure { actions.linkWarning = true }
    }
    override fun forgetTab(tab: String) {
        runCatching { actions.localNames = device.forget(tab) }.onFailure { actions.linkWarning = true }
        runCatching { links.forget(tab) }.onFailure { actions.linkWarning = true }
    }
    val actions = CommunityActions(Live::openCommunity, Live::openLayouts).apply {
        reportRenderer = ::renderTradeImage
        saveLayout = Live::saveLayout
        authorName = { LayoutTabs.owner() }
        aliasSync = { epoch, save, select ->
            com.unitrading.cloud.syncSelectedAliases(runtime,LayoutTabs.owner(),save,
                { epoch >= 0 && LayoutTabs.activeSession() == epoch }, select) { LayoutTabs.aliases(epoch,it) }
        }
        observe = { tab, notify -> session.marks.observe(tab, { LayoutTabs.owner() }, notify) }
        localNames = device.links()
        pine = com.unitrading.ui.CommunityPine({ LayoutTabs.activeSession().takeIf { it >= 0 } }) { epoch, op, bytes ->
            try { com.unitrading.cloud.resolveMedia(op,LayoutTabs.pine(epoch,op,bytes)) }
            catch (e: LayoutTabs.PineError) { throw com.unitrading.ui.PineHttpError(e.status) }
        }.enableLicenses()
        drawingTemplates = com.unitrading.chart.drawing.AccountDrawingTemplates({ LayoutTabs.activeSession().takeIf { it >= 0 } }) { epoch, bytes ->
            withContext(Dispatchers.IO) {
                try { LayoutTabs.drawingTemplates(epoch,bytes) }
                catch (e: LayoutTabs.TemplateError) { throw com.unitrading.chart.drawing.TemplateFailure(e.status) }
            }
        }
        catalog = LayoutCatalog(
            list = { withContext(Dispatchers.IO) {
                if (!LayoutTabs.signedIn()) null else LayoutTabs.list().map {
                    LayoutEntry(it.title(), it.revision(), it.favorite(), it.session())
                }
            } },
            prepare = { from, to, item ->
                val prepared = withContext(Dispatchers.IO) {
                    LayoutTabs.prepare(from, to, LayoutTabs.Entry(item.title, item.revision, item.favorite, item.session))
                }
                val install: () -> Unit = { LayoutTabs.install(prepared) }
                install
            },
            close = LayoutTabs::closed, copied = LayoutTabs::copied, template = LayoutTabs::template,
        )
        anchored = { tab, box -> Live.openLayoutsAt(tab, box.left, box.top, box.right, box.bottom) }
    }

    override fun localTitles() = device.names()
    override fun localTitle(tab: String) = actions.localNames[tab].orEmpty()
    override fun deleteLocal(title: String) { actions.localNames = device.delete(title) }
    override fun prepareLocal(id: String, title: String, save: Boolean, replace: Boolean): Runnable {
        check(!SwingUtilities.isEventDispatchThread() && selectedTab() == id)
        if (save) device.save(id,title,false,replace)
        val pending = if (save) null else device.open(id,title,false)
        return Runnable {
            check(selectedTab()==id && SwingUtilities.isEventDispatchThread())
            if (pending!=null) {
                install(id,pending.first.mapValues { it.value.encodeToByteArray() },pending.second.mapValues { it.value.encodeToByteArray() })
                LayoutTabs.closed(id)
            }
            actions.localNames = device.bind(id,title)
        }
    }

    override fun focusTab(tab: String) = actions.focusTab?.invoke(tab) == true
    override fun layoutSaving(tab: String, title: String, epoch: Long, status: String) {
        actions.layoutSaving(tab,title,epoch,status)
    }
    override fun layoutNames(labels: Map<String,String>) { actions.names = labels.toMap() }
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
