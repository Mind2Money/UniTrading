package com.unitrading.cloud

import com.unitrading.app.TradingRuntime
import com.unitrading.ui.CommunityActions
import com.unitrading.ui.LayoutCatalog
import com.unitrading.ui.LayoutEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keep recent titles only for this signed-in session, just like the in-memory login. */
internal class RecentTabletLayouts {
    private var session: Long? = null
    private var titles = emptyList<String>()
    fun opened(epoch: Long?, title: String) {
        if (epoch == null) return
        titles = (listOf(title) + if (epoch == session) titles - title else emptyList()).take(16)
        session = epoch
    }
    fun ordered(epoch: Long?, entries: List<RemoteLayout>, current: String? = null): List<RemoteLayout> {
        val recent = if (epoch == session) titles else emptyList()
        return entries.sortedWith(compareByDescending<RemoteLayout> { it.title == current }
            .thenByDescending { it.favorite }
            .thenBy { recent.indexOf(it.title).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
            .thenByDescending { it.date })
    }
}

/** The desktop launcher owns the tab lifecycle. Only the transport and storage are Android-specific. */
internal fun tabletCatalog(runtime: TradingRuntime, layouts: AndroidLayouts, actions: CommunityActions): LayoutCatalog {
    val client = layouts.client
    val store = layouts.storage
    val links = LocalLayoutLinks(store)
    fun clear(id: String) {
        actions.names = actions.names - id
        actions.progress.remove(id)
    }
    return LayoutCatalog(
        list = list@{
            val epoch = client.sessionId() ?: return@list null
            val rows = withContext(Dispatchers.IO) { client.list() }
            check(client.sessionId() == epoch)
            layouts.recent.ordered(epoch, rows).map { LayoutEntry(it.title, it.rev, it.favorite, epoch) }
        },
        prepare = { from, to, item ->
            val owner = client.user
            val saver = checkNotNull(runtime.desktopWorkspaceSaver)
            fun current() = client.user == owner && client.sessionId() == item.session &&
                runtime.desktopLayoutTarget?.invoke() == from && runtime.desktopWorkspaceSaver === saver
            check(current())
            val incoming = withContext(Dispatchers.IO) {
                client.download(RemoteLayout(item.title, item.revision, 0L, 0, ""))
            }
            check(current() && saver() && current())
            val (before, after) = withContext(Dispatchers.IO) {
                val existing = store.capture(0)
                existing to incoming.appendTab(existing, from, to)
            }
            val install: () -> Unit = {
                check(current())
                val bound = links.load(owner)
                check(bound.values.none { it.title == item.title })
                // install also compares the snapshot and rolls back if reloading fails.
                store.install(0, before, after) { runtime.reloadChartWorkspace(false) }
                actions.forgetLocal?.invoke(to)
                val next = bound + (to to LocalLink(item.title, item.revision, incoming.flags, automatic = false))
                runCatching { links.save(owner, next) }.onFailure { actions.linkWarning = true }
                layouts.revisions[to] = item.title to item.revision
                actions.names = actions.names + (to to item.title)
                layouts.recent.opened(item.session, item.title)
            }
            install
        },
        close = ::clear,
        copied = { _, to -> clear(to) },
        template = { to, name -> clear(to); actions.names = actions.names + (to to "模板 · $name") },
    )
}
