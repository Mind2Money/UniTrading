package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.TimeSource

internal val LocalPersonalCalendar = staticCompositionLocalOf<PersonalCalendar?> { null }
internal enum class PrivateSync { READING, CURRENT, PENDING, OFFLINE, PAUSED, LOCKED, UPGRADE, LIMITED, DENIED }
internal enum class CalendarAction { REFRESH, PAUSE, RESUME, ERASE }
internal data class CalendarView(val status: PrivateSync, val result: CalendarResult? = null, val generation: Long? = null)
private data class Owner(val name: String, val epoch: Long)
private typealias ClientAccount = Pair<String, String>
private val CalendarAccount.id get() = login to child
private data class Command(val owner: Owner, val id: ClientAccount, val action: CalendarAction, val generation: Long?)
private class CalendarTask(val replica: CalendarReplica) {
    var lastRows: List<ClosedTrade>? = null
    var lastBook: List<ClosedTrade>? = null
    var lastRevision = ""
    var due = 0L
    var queued = false
    var paused = false
    var failures = 0
}

/**
 * One serial queue per workspace, separate from all broker calls. Reads only previously received
 * snapshots and supplements. Local caches are also the durable retry source after a restart.
 */
internal class PersonalCalendar(
    private val cache: AnalyticsTradeCache, private val api: CommunityPine,
    private val name: () -> String, private val accounts: () -> List<CalendarAccount>,
    private val clock: Clock = Clock.System, private val spacingMs: Long = 1_200,
) {
    private val commands = Channel<Command>(32)
    private val view = MutableStateFlow<Map<ClientAccount, CalendarView>>(emptyMap())
    val views = view.asStateFlow()
    val selected = MutableStateFlow<ClientAccount?>(null)
    private val active = MutableStateFlow<Owner?>(null)
    private fun owner(): Owner? {
        val epoch = api.session() ?: return null
        val user = name().trim().lowercase()
        return if (user.isEmpty() || api.session() != epoch) null else Owner(user, epoch)
    }
    fun current() = active.value != null && active.value == owner()
    fun submit(id: ClientAccount, action: CalendarAction, generation: Long? = null) {
        val user = active.value ?: return
        if (user == owner()) commands.trySend(Command(user, id, action, generation))
    }

    suspend fun run() = withContext(Dispatchers.Default) {
        // Session callbacks are supplied by both desktop and tablet hosts. They are not Compose state.
        flow {
            while (currentCoroutineContext().isActive) {
                emit(owner())
                delay(750L)
            }
        }.distinctUntilChanged().collectLatest { user ->
            view.value = emptyMap()
            active.value = user
            if (user != null) try { session(user) }
            finally { active.value = null; view.value = emptyMap() }
        }
    }

    private suspend fun session(user: Owner) {
        val tasks = mutableMapOf<ClientAccount, CalendarTask>()
        var blocked = 0L
        var window = calendarWindow(clock.now().toEpochMilliseconds())
        var lastRequest = TimeSource.Monotonic.markNow() - kotlin.time.Duration.parse("2s")
        var command: Command? = null
        var focused: ClientAccount? = null
        while (currentCoroutineContext().isActive && owner() == user) {
            val now = clock.now().toEpochMilliseconds()
            val current = accounts().associateBy { it.id }
            val bounds = calendarWindow(now)
            if (bounds != window) {
                tasks.clear()
                view.value = emptyMap()
                window = bounds
            }
            tasks.keys.retainAll(current.keys)
            view.value = view.value.filterKeys { it in current }
            val snapshot = cache.rows.value
            val supplements = cache.history.books.value
            val selection = selected.value
            val request = command?.takeIf { it.owner == user && it.id in current }
            command = null
            val changed = selection != focused
            focused = selection
            val cme = CmeTradingCalendars.snapshots.value
            for ((id, account) in current.entries.sortedBy { it.key != selection }) {
                if (request != null && request.id != id) continue
                val trades = snapshot[account.login]?.get(account.child).orEmpty()
                val extras = supplements[account.login]?.get(account.child)?.trades.orEmpty()
                if (trades.isEmpty() && extras.isEmpty() && id != selection && id !in tasks && request == null) continue
                val task = tasks.getOrPut(id) { CalendarTask(CalendarReplica(account)) }
                val previous = view.value[id]
                val action = request?.action
                fun show(state: CalendarView) {
                    if (owner() == user) view.value = view.value + (id to state)
                }
                if (task.paused && action == null) continue
                if (changed && selection == id && task.failures == 0) task.due = 0L
                if (action == null && task.due > now) {
                    if (task.failures == 0 && !task.queued &&
                        (trades !== task.lastRows || extras !== task.lastBook || cme.revision != task.lastRevision)) {
                        task.queued = true
                        task.due = minOf(task.due, now + 30_000L)
                        show((previous ?: CalendarView(PrivateSync.PENDING)).copy(status = PrivateSync.PENDING))
                    }
                    continue
                }
                try {
                    val link = cache.calendarBindings.link(account, user.name, when (action) {
                        CalendarAction.RESUME -> true
                        CalendarAction.PAUSE -> false
                        else -> null
                    })
                    task.paused = link != CalendarLink.ENABLED
                    if (task.paused) {
                        show(CalendarView(if (link == CalendarLink.PAUSED) PrivateSync.PAUSED else PrivateSync.LOCKED))
                        continue
                    }
                    if (blocked > now) {
                        task.due = blocked
                        show((previous ?: CalendarView(PrivateSync.LIMITED)).copy(status = PrivateSync.LIMITED))
                        continue
                    }
                    show((previous ?: CalendarView(PrivateSync.READING)).copy(status = PrivateSync.READING))
                    val exchange: CalendarExchange = { body ->
                        val wait = spacingMs - lastRequest.elapsedNow().inWholeMilliseconds
                        if (wait > 0) delay(wait)
                        currentCoroutineContext().ensureActive()
                        check(owner() == user && accounts().any { it == account })
                        lastRequest = TimeSource.Monotonic.markNow()
                        val reply = api.call(user.epoch, "pine-social", body)
                        check(owner() == user && accounts().any { it == account })
                        Json.parseToJsonElement(reply).jsonObject
                    }
                    if (action == CalendarAction.ERASE) {
                        task.replica.erase(checkNotNull(request.generation), exchange)
                        show(CalendarView(PrivateSync.READING))
                    }
                    val local = mergeHistory(trades, extras)
                    val result = task.replica.sync(local.rows, AnalysisDates(true, chicagoZone, cme), exchange)
                    task.lastRows = trades; task.lastBook = extras; task.lastRevision = cme.revision
                    task.failures = 0; task.queued = false
                    task.due = clock.now().toEpochMilliseconds() + if (selection == id) 90_000L else 600_000L
                    show(CalendarView(PrivateSync.CURRENT, result.copy(conflicts = result.conflicts + local.conflicts),
                        task.replica.generation))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    if (owner() != user) return
                    val status = when ((failure as? PineHttpError)?.status) {
                        400, 404 -> PrivateSync.UPGRADE
                        401, 403 -> PrivateSync.DENIED
                        429 -> PrivateSync.LIMITED
                        else -> PrivateSync.OFFLINE
                    }
                    task.failures = minOf(6, task.failures + 1)
                    val wait = when (status) {
                        PrivateSync.UPGRADE, PrivateSync.DENIED -> 900_000L
                        PrivateSync.LIMITED -> 65_000L
                        else -> 5_000L * (1L shl task.failures)
                    }
                    task.due = clock.now().toEpochMilliseconds() + wait
                    if (status == PrivateSync.LIMITED || status == PrivateSync.UPGRADE) blocked = task.due
                    show(if (action == CalendarAction.ERASE || status == PrivateSync.DENIED) CalendarView(status)
                        else (previous ?: CalendarView(status)).copy(status = status))
                }
                break // Give controls and session changes priority over background accounts.
            }
            command = withTimeoutOrNull(1000L) { commands.receive() }
        }
    }
}

@Composable
internal fun rememberPersonalCalendar(runtime: TradingRuntime): PersonalCalendar? {
    val actions = LocalCommunity.current
    val api = actions?.pine ?: return null
    val name = actions.authorName ?: return null
    return remember(runtime, api, name) {
        PersonalCalendar(runtime.analyticsCache, api, name, {
            runtime.registry.plugins.flatMap { broker ->
                broker.catalog.value.accounts.mapNotNull { calendarAccount(broker.descriptor, it.id, it.currency) }
            }
        })
    }
}

@Composable
internal fun PersonalCalendarWorker(manager: PersonalCalendar?, broker: String, child: String) {
    if (manager == null) return
    SideEffect { manager.selected.value = broker to child }
    LaunchedEffect(manager) {
        while (isActive) {
            try { manager.run() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { delay(30_000) }
        }
    }
}

@Composable
internal fun privateCalendarRows(scope: LedgerAccount?): List<ClosedTrade> {
    val manager = LocalPersonalCalendar.current ?: return emptyList()
    if (scope == null) return emptyList()
    // Observe the flow before checking the host's non-observable session. Otherwise a
    // page opened while signed out would never recompose on its first cloud pull.
    val views = manager.views.collectAsState().value
    if (!manager.current()) return emptyList()
    return views[scope.broker.id to scope.accountId]?.result?.trades.orEmpty()
}

@Composable
internal fun PrivateCalendarControls(data: AnalysisSnapshot) {
    val scope = data.history?.scope ?: return
    if (calendarAccount(scope.broker, scope.accountId, data.currency) == null) return
    val manager = LocalPersonalCalendar.current ?: return
    val views by manager.views.collectAsState()
    val id = scope.broker.id to scope.accountId
    val info = views[id]?.takeIf { manager.current() }
    val value = info?.result
    val status = when (info?.status) {
        null -> reviewText("登录社区后自动同步", "Sign in to sync")
        PrivateSync.READING -> reviewText("同步中…", "Syncing…")
        PrivateSync.PENDING -> reviewText("待同步", "Pending")
        PrivateSync.CURRENT -> reviewText("已同步 · ${value?.days?.size ?: 0} 天 · ${value?.trades?.size ?: 0} 笔",
            "Synced · ${value?.days?.size ?: 0} days · ${value?.trades?.size ?: 0} closes")
        PrivateSync.OFFLINE -> reviewText("同步未完成，稍后重试", "Sync incomplete · Will retry")
        PrivateSync.PAUSED -> reviewText("已暂停", "Paused")
        PrivateSync.LOCKED -> reviewText("本机此交易账户已绑定其他社区用户", "Linked to another community user on this device")
        PrivateSync.UPGRADE -> reviewText("需升级社区服务或核对数据格式", "Check server version or record format")
        PrivateSync.DENIED -> reviewText("请检查社区登录状态", "Check community sign-in")
        PrivateSync.LIMITED -> reviewText("服务暂缓同步，稍后重试", "Sync delayed · Will retry")
    }
    val c = TradingColors
    HorizontalDivider(Modifier.padding(vertical = 9.dp), color = c.Muted.copy(alpha = .22f))
    AnalysisLabel(reviewText("私人云端 · ", "Private cloud · ") + status, Modifier.testTag("calendar-cloud-state"), c.Ink)
    AnalysisLabel(reviewText("仅自己可见 · CME 上月和当月 · 不参与排行", "Only you · Previous and current CME months · No ranking"))
    if ((value?.conflicts ?: 0) > 0) AnalysisLabel(reviewText("${value?.conflicts} 笔资料不完整或冲突，待核对",
        "${value?.conflicts} incomplete or conflicting records"), color = c.Caution)
    if (info == null || info.status in listOf(PrivateSync.LOCKED, PrivateSync.READING, PrivateSync.DENIED)) return
    val paused = info.status == PrivateSync.PAUSED
    var ask by remember(id, info.generation) { mutableStateOf(false) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ manager.submit(id, if (paused) CalendarAction.RESUME else CalendarAction.PAUSE) },
            Modifier.testTag("calendar-cloud-toggle")) {
            Text(if (paused) reviewText("恢复同步", "Resume") else reviewText("暂停同步", "Pause"))
        }
        if (!paused) TextButton({ manager.submit(id, CalendarAction.REFRESH) }, Modifier.testTag("calendar-cloud-refresh")) {
            Text(reviewText("立即同步", "Sync now"))
        }
        if (!paused && info.generation != null) TextButton({ ask = true }, Modifier.testTag("calendar-cloud-delete")) {
            Text(reviewText("清除云端", "Clear cloud"), color = if (workspaceDialogs) c.Loss else c.Caution)
        }
    }
    if (ask) {
        val title = reviewText("清除当前子账户的云端记录？", "Clear cloud history for this account?")
        val message = reviewText("将删除该子账户云端的交易日历和平仓明细。本地记录保留，已清除的历史不会自动重传。此后新增平仓仍会同步。",
            "Removes the cloud calendar and closes for this account only. Local history stays. Only future closes will sync.")
        val label = reviewText("确认清除", "Clear")
        val cancel = reviewText("取消", "Cancel")
        fun dismiss() { ask = false }
        fun clear() { dismiss(); manager.submit(id, CalendarAction.ERASE, info.generation) }
        if (workspaceDialogs) ActionDialog(title, AppIcons.DeleteSweep, label, ::dismiss, ::clear,
            danger = true, tag = "calendar-cloud-confirm", cancel = cancel) { Text(message) }
        else AlertDialog(onDismissRequest = ::dismiss, title = { Text(title) }, text = { Text(message) },
            confirmButton = { TextButton(::clear, Modifier.testTag("calendar-cloud-confirm")) { Text(label) } },
            dismissButton = { TextButton(::dismiss) { Text(cancel) } })
    }
}
