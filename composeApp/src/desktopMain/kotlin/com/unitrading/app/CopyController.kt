package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import kotlinx.serialization.encodeToString
import java.util.UUID

@Serializable
private data class SavedRatio(val key: CopyAccount, val ratio: Int)

@Serializable
private data class SavedTrial(val symbol: String, val contract: String, val ratios: List<SavedRatio>,
                              val continuousSymbol: String? = null, val additional: List<CopyTrialContract> = emptyList()) {
    fun setup(g: CopyGroup) = CopyTrialSetup(symbol, ratios.filter { it.key in g.members() }.associate { it.key to it.ratio },
        contract, continuousSymbol, additional)
}

@Serializable
private data class CopyFile(
    val groups: List<CopyGroup> = emptyList(),
    val logs: List<String> = emptyList(),
    val limits: List<StoredCopyLimit> = emptyList(),
    val trials: Map<String, SavedTrial> = emptyMap(),
    val separateLimits: Boolean = false,
    val preferences: CopyPreferences = CopyPreferences(),
)

/** Owns all groups in the primary desktop window. No subscriptions or active orders are restored. */
internal class CopyController(
    private val runtime: TradingRuntime,
    private val store: SnapshotStore,
    private val lockPath: Path = Path.of(System.getProperty("user.home"), ".unitrading-local-copy.lock")
) : AutoCloseable {
    // Accessed only on the controller dispatcher. Each follower owns its own discovery,
    // connection monitors and all contract workers, so siblings never need to restart.
    private val jobs = mutableMapOf<String, MutableMap<CopyAccount, Job>>()
    private val queues = mutableMapOf<CopyAccount, CopyWriteQueue>()
    private val exitBook = CopyExitBook()
    private val held = mutableMapOf<CopyRouteKey, CopyHolding>()
    private val recovering = mutableMapOf<CopyAccount, Job>()
    private val searches = mutableMapOf<String, Mutex>()
    private val actions = Mutex()
    private val warming = mutableSetOf<String>()
    private val quoteSets = mutableMapOf<String, Map<CopyAccount, Set<String>>>()
    private class RouteControl(val group: String, val quoted: suspend () -> Boolean, val resume: () -> Boolean)
    private val controls = mutableMapOf<CopyRouteKey, RouteControl>()

    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val liveChecks = mutableMapOf<CopyAccount, Mutex>()
    private val mutable = MutableStateFlow(CopyView())
    val state = mutable.asStateFlow()
    private var disk = CopyFile()
    private var loaded = false
    private var channel: FileChannel? = null
    private val storageKey = "desktop-copy-v1"
    private val limitsKey = "desktop-copy-limits-v2"
    private val journal = CopyJournal(store)
    private var recent = emptyList<String>()
    private val signalFilter = CopySignalFilter()
    private val lastConnected = mutableMapOf<CopyAccount, AccountSnapshot>()
    private class PendingNotice(val key: CopyAccount, orders: List<String>) {
        val message = "操作未完成 · 主账户委托回报待确认 · ${orders.joinToString(" / ")}。请同步账户后重试"
    }
    private class PendingLeader(val notice: PendingNotice) : IllegalStateException(notice.message)
    private var pendingNotice: PendingNotice? = null

    private var limitsDamaged = false

    // Keep a small backup of explicit ceilings with the group. It is never a
    // valid trial and can only tighten the result of a fresh broker check.
    private fun List<StoredCopyLimit>.manualBackup() = mapNotNull { item ->
        val max = item.manualCeiling ?: return@mapNotNull null
        item.copy(value = CopyCapacity(max, "自定义 · 待核对", 1, valid = false),
            brokerMax = null, userCeiling = max)
    }

    private fun readFile(): CopyFile {
        val file = store.read(storageKey)?.let { Json.decodeFromString(CopyFile.serializer(), it) } ?: CopyFile()
        limitsDamaged = false
        if (!file.separateLimits) return file
        return try {
            val limits = Json.decodeFromString<List<StoredCopyLimit>>(requireNotNull(store.read(limitsKey)))
            require(limits.distinctBy { Triple(it.key, it.environment, it.contract) }.size == limits.size)
            file.copy(limits = limits)
        } catch (_: Exception) {
            limitsDamaged = true
            // Membership and risk exclusion belong to the primary configuration.
            // Never let a broken trial cache turn a follower into an ordinary account.
            file.copy(limits = file.limits.manualBackup(), separateLimits = false)
        }
    }

    private suspend fun collectJournal() {
        while (currentCoroutineContext().isActive) {
            val locked = channel != null
            val settings = disk.preferences
            val legacy = disk.logs
            try {
                val reload = withContext(Dispatchers.IO) {
                    journal.sync(locked, legacy, settings.eventLimit)
                }
                if (reload || state.value.archiveError) recent = journal.preview()
                mutable.update { it.copy(logs = recent, events = journal.snapshot,
                    archiveError = false, archiveLoading = false) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutable.update { it.copy(archiveError = true) } }
            delay(if (locked) 250 else 1000)
        }
    }

    private val policy = DesktopCopyPolicy(runtime.registry, state, ::interrupt, ::rejection,
        refreshLive = { group -> refreshBeforeEntry(group) })
    private val trialRequests = ConcurrentHashMap.newKeySet<CopyAccount>()
    private val pauses = ConcurrentHashMap<String, Long>()
    private val rmsRevision = mutableMapOf<CopyAccount, Pair<BrokerPlugin, String?>>()

    init {
        // Restore bindings before another desktop window can submit its first command.
        try {
            disk = readFile()
            require(disk.groups.distinctBy { it.id }.size == disk.groups.size)
            disk.groups.forEach { it.validateStored(disk.groups) }
            require(disk.limits.distinctBy { Triple(it.key, it.environment, it.contract) }.size == disk.limits.size)
            val preview = runCatching { journal.latest() }
            val latest = preview.getOrDefault(emptyList())
            recent = if (latest.isEmpty()) disk.logs.take(COPY_PREVIEW_LIMIT) else latest.map { it.line }
            mutable.update { it.copy(events = latest, archiveError = preview.isFailure, archiveLoading = true) }
            loaded = true
            publish(when {
                limitsDamaged -> "额度缓存读取失败，已保留复制组及风控互斥。请核对手动上限，重新试算或确认额度。"
                disk.groups.isEmpty() -> ""
                else -> "启动后默认暂停。请先核对券商挂单和仓位。"
            })
        } catch (_: Exception) {
            loaded = false
            disk = CopyFile()
            publish("本机复制配置读取失败，已禁止启动和覆盖")
        }
        runtime.accountRisk.copyPolicy.value = policy
        runtime.accountRisk.copyBindingChanged()
        if (loaded) scope.launch { collectJournal() }
        scope.launch {
            while (isActive) {
                val choices = runtime.registry.plugins.filter { it.supported() }.flatMap { broker ->
                    broker.accounts.filterNot { it.readOnly }.map { choice(broker, it) }
                }
                for (g in disk.groups) reconcile(g.master)
                val cached = capacities()
                val refreshed = summaries(cached)
                val before = state.value
                val message = refreshNotice(before.message)
                mutable.update { it.copy(accounts = choices, capacities = cached, limits = refreshed, previewLimits = previewLimits(), trialContracts = contracts(),
                    message = if (it.message == before.message) message else it.message).withDisplayBooks() }
                if (before.limits != refreshed) runtime.accountRisk.copyBindingChanged()
                delay(1200)
            }
        }
    }

    private fun BrokerPlugin.supported() = descriptor.environment in setOf(BrokerEnvironment.LIVE,
        BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER,
        BrokerEnvironment.RITHMIC_LIVE) && !capabilities.hedging

    private fun takeLock() {
        if (channel != null) return
        val candidate = FileChannel.open(lockPath, CREATE, WRITE)
        if (runCatching { candidate.tryLock() }.getOrNull() == null) {
            candidate.close()
            error("另一个窗口正在使用复制功能，请关闭该窗口后重试")
        }
        // A different process may have saved while this window was idle.
        val latest = try {
            val file = readFile()
            file.groups.forEach { it.validateStored(file.groups) }
            require(file.groups.distinctBy { it.id }.size == file.groups.size)
            file
        } catch (e: Exception) {
            candidate.close()
            throw e
        }
        channel = candidate
        if (disk != latest) {
            disk = latest
            runtime.accountRisk.copyBindingChanged()
            error("配置已在另一窗口更新，请重新核对")
        }
    }

    private fun plugin(key: CopyAccount) = runtime.registry.plugins.singleOrNull { it.descriptor.id == key.broker && it.supported() }

    private suspend fun reconcile(key: CopyAccount) {
        val broker = plugin(key) ?: return
        try {
            val session = broker.openSession(key.account)
            val snapshot = session.state.value
            if (snapshot.accountId != key.account || !snapshot.holdingsComplete || !broker.market.value.connected) return
            policy.reservations.reconcileTerminal(key, snapshot) { symbol, id ->
                val lots = broker.copyTerminal(key, symbol, id) ?: return@reconcileTerminal null
                // Reading the broker book can suspend. A newer fill, holding or
                // working order must be reconciled on its own account frame.
                val now = session.state.value
                lots.takeIf { plugin(key) === broker && broker.market.value.connected &&
                    now.accountId == key.account && now.holdingsComplete && now.orders == snapshot.orders &&
                    now.positions == snapshot.positions && now.executions == snapshot.executions }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Keep uncertain writes reserved until the next verified snapshot. */ }
    }

    /** Update only the failed start's banner. Keep the audit row and never
     * replay the start or unpause any member after a late acknowledgement. */
    private fun refreshNotice(message: String): String {
        val notice = pendingNotice ?: return message
        if (message != notice.message) {
            pendingNotice = null
            return message
        }
        val key = notice.key
        if (plugin(key)?.market?.value?.connected != true) return message
        val snapshot = localSnapshot(key) ?: return message
        val remaining = policy.reservations.uncertain(key, snapshot)
        pendingNotice = if (remaining.isEmpty()) null else PendingNotice(key, remaining)
        return pendingNotice?.message.orEmpty()
    }

    private fun book(key: CopyAccount, setup: CopyTrialSetup?,
                     prices: MutableMap<CopyRouteKey, CopyPositionPrices>? = null,
                     closed: MutableMap<CopyAccount, List<ClosedTrade>>? = null): CopyBook {
        val broker = plugin(key) ?: return CopyBook()
        if (!broker.market.value.connected) return CopyBook()
        val snapshot = runCatching { broker.openSession(key.account).state.value }
            .getOrNull()?.takeIf { it.accountId == key.account } ?: return CopyBook()
        val result = runCatching { snapshot.copyBook(setup) }.getOrNull() ?: return CopyBook()
        if (closed != null && result.complete && snapshot.trades.isNotEmpty()) closed[key] = snapshot.trades
        // Resolve decimals locally on the owning login. An incomplete or ambiguous
        // position has no display price. The execution and review paths skip this work.
        if (prices != null && result.complete) for (row in result.rows) {
            if (row.positionId == null || row.unresolved) continue
            val position = snapshot.positions.singleOrNull { it.id == row.positionId && it.symbol == row.symbol } ?: continue
            val spec = broker.instruments.singleOrNull { it.symbol == row.symbol && it.copyEligible() } ?: continue
            prices[CopyRouteKey(key, row.symbol)] = CopyPositionPrices(spec.formatPrice(position.entryPrice),
                position.stopLoss?.let(spec::formatPrice), position.takeProfit?.let(spec::formatPrice))
        }
        return result
    }

    private fun CopyView.withDisplayBooks(): CopyView {
        val prices = mutableMapOf<CopyRouteKey, CopyPositionPrices>()
        val closed = mutableMapOf<CopyAccount, List<ClosedTrade>>()
        val snapshots = books(prices, closed)
        val lost = disconnects.filter { (key, value) ->
            groups.any { g -> g.id == value.group && g.followers.any { it.account == key && !it.paused } }
        }.mapValues { (key, value) ->
            val snapshot = localSnapshot(key)
            if (snapshot == null || snapshots[key]?.complete != true) value else value.copy(
                newFills = snapshot.executions.filter { it.id !in value.fillsBefore }.map { it.id })
        }
        val next = copy(books = snapshots, positionPrices = prices, disconnects = lost, closed = closed)
        return next.copy(alerts = signalFilter.update(next))
    }

    private fun localSnapshot(key: CopyAccount): AccountSnapshot? = runCatching {
        plugin(key)?.openSession(key.account)?.state?.value?.takeIf { it.accountId == key.account && it.holdingsComplete }
    }.getOrNull()

    private fun rememberConnected(p: Participant, snapshot: AccountSnapshot) {
        // Capture the immutable book by reference. Only calculate the comparison on a disconnect.
        if (snapshot.holdingsComplete && snapshot.accountId == p.key.account && p.plugin.market.value.connected)
            lastConnected[p.key] = snapshot
    }

    private fun disconnected(g: CopyGroup, child: CopyAccount) {
        if (child in state.value.disconnects || child in policy.stopped || child !in jobs[g.id].orEmpty()) return
        val trial = setup(g)
        val before = lastConnected[child]
        val entry = CopyDisconnect(System.currentTimeMillis(), g.id, lastConnected[g.master]?.copyBook(trial) ?: CopyBook(),
            before?.copyBook(trial) ?: CopyBook(), before?.executions.orEmpty().mapTo(hashSetOf()) { it.id })
        mutable.update { it.copy(disconnects = it.disconnects + (child to entry)) }
        val text = "${g.name} · ${child.account} · 连接中断，重连将核对原复制残仓。主账户已平仓且归属明确时自动平仓，不自动恢复复制"
        record(text, event = CopyEvent(entry.time, text, CopyEventKind.DISCONNECT, g.id, child))
    }

    private fun books(prices: MutableMap<CopyRouteKey, CopyPositionPrices>? = null,
                      closed: MutableMap<CopyAccount, List<ClosedTrade>>? = null) = disk.groups.flatMap { group ->
        val setup = setup(group)
        group.members().map { key -> key to book(key, setup, prices, closed) }
    }.toMap()

    private fun contracts() = disk.groups.map { it.master.broker }.distinct().associateWith { id ->
        runtime.registry.plugins.singleOrNull { it.descriptor.id == id && it.supported() }
            ?.instruments.orEmpty().filter { it.isContinuous || it.copyEligible() }
    }

    private fun setup(g: CopyGroup) = disk.trials[g.id]?.setup(g)
    private fun membership(key: CopyAccount) = disk.groups.singleOrNull { key in it.members() }
    private fun capacities() = buildMap {
        for (g in disk.groups) {
            val selected = setup(g) ?: continue
            for (key in g.members()) {
                val values = selected.selections.mapNotNull { item ->
                    saved(key, item.contract)?.forDisplay(item.symbol, selected.ratios[key])?.takeIf { it.max in 0..COPY_QTY_CEILING }?.let { item.contract to it }
                }.toMap()
                selected.sharedCapacity(key, values)?.let { put(key, it) }
            }
        }
    }

    private fun summaries(cache: Map<CopyAccount, CopyCapacity>) = disk.groups.mapNotNull { g ->
        val setup = setup(g) ?: return@mapNotNull null
        val snapshot = runCatching { plugin(g.master)?.openSession(g.master.account)?.state?.value }.getOrNull()
        val limit = g.limit(cache, setup, snapshot, policy.reservations) ?: return@mapNotNull null
        g.id to if (policy.restricted(state.value, g) != null) limit.copy(
            remaining = 0, miniRemaining = 0, microRemaining = 0, miniRoom = 0, microRoom = 0) else limit
    }.toMap()

    // Read-only inputs for group editing. Do not open a session or start a trial.
    private fun previewLimits() = disk.limits.filter {
        it.value.checkedAt > 0 && it.contract.isNotBlank() && plugin(it.key)?.descriptor?.environment == it.environment
    }

    private fun publish(message: String) {
        lastConnected.keys.retainAll(disk.groups.flatMap { it.members() }.toSet())
        val cached = capacities()
        val refreshed = summaries(cached)
        val before = state.value
        mutable.update {
            it.copy(groups = disk.groups, logs = recent, preferences = disk.preferences, message = message, active = jobs.keys.toSet(),
                capacities = cached, limits = refreshed, previewLimits = previewLimits(), runningFollowers = jobs.mapValues { (_, running) -> running.keys.toSet() },
                preparing = warming.toSet(),
                routes = it.routes.filterKeys { key -> jobs.values.any { running -> key.account in running } },
                trialContracts = contracts(), trialSetups = disk.groups.mapNotNull { g -> setup(g)?.let { g.id to it } }.toMap(),
                startedGroups = it.startedGroups + jobs.keys).withDisplayBooks()
        }
        if (before.limits != refreshed || before.active != state.value.active) runtime.accountRisk.copyBindingChanged()
    }

    private fun record(text: String, groups: List<CopyGroup> = disk.groups, limits: List<StoredCopyLimit> = disk.limits,
                       required: Boolean = false, trials: Map<String, SavedTrial> = disk.trials,
                       preferences: CopyPreferences = disk.preferences, event: CopyEvent? = null, notify: Boolean = true) {
        val row = event ?: CopyEvent(System.currentTimeMillis(), text, if (text.startsWith("操作未完成") ||
            "暂停 ·" in text || "仅管理持仓" in text || "未确认" in text || "未通过" in text)
                CopyEventKind.REVIEW else CopyEventKind.INFO)
        val configChanged = groups != disk.groups || trials != disk.trials || preferences != disk.preferences
        val limitsChanged = disk.limits != limits
        val persist = configChanged || limitsChanged || required
        val next = if (persist) CopyFile(groups, disk.logs, limits,
            trials.filterKeys { id -> groups.any { it.id == id } }, true, preferences) else disk
        var saveFailed = false
        if (persist) try {
            // Switch v1 to the sidecar only after the complete legacy cache was saved.
            if (limitsChanged || !disk.separateLimits) store.write(limitsKey, Json.encodeToString(limits))
            if (configChanged || !disk.separateLimits || required && !limitsChanged ||
                limitsChanged && limits.manualBackup() != disk.limits.manualBackup())
                store.write(storageKey, Json.encodeToString(next.copy(logs = emptyList(), limits = limits.manualBackup())))
            limitsDamaged = false
        } catch (_: Exception) {
            if (required) error("复制配置保存失败，请检查本地存储")
            saveFailed = true
        }
        disk = if (saveFailed) next.copy(separateLimits = disk.separateLimits) else next
        recent = (listOf(row.line) + recent).take(COPY_PREVIEW_LIMIT)
        journal.add(row)
        if (persist) publish(if (saveFailed) "$text · 复制记录写入失败，请核对" else text)
        else mutable.update { it.copy(logs = recent, message = if (notify) text else it.message) }
    }

    fun preferences(settings: CopyPreferences) = runAction {
        record("复制日志和提醒设置已保存", required = true, preferences = settings)
    }

    // Last attempted write per route survives an abrupt exit, independent of batched diagnostics.
    // This is evidence for review, never a replay instruction or proof that a write was sent.
    private fun trace(group: CopyGroup, route: CopyRouteKey, id: String, action: String, growth: Boolean) {
        val name = UUID.nameUUIDFromBytes(Json.encodeToString(listOf(
            route.account.broker, route.account.account, route.symbol)).toByteArray())
        val event = CopyEvent(System.currentTimeMillis(), "$action · $id", CopyEventKind.INTENT,
            group.id, route.account, route.symbol)
        try { store.write("desktop-copy-write-$name", Json.encodeToString(CopyWriteTrace(id, event))) }
        catch (_: Exception) {
            if (growth) error("无法保存复制指令，已阻止增加持仓")
            mutable.update { it.copy(message = "复制指令记录失败，请核对委托") }
        }
    }

    private fun status(key: CopyAccount, message: String) {
        mutable.update { it.copy(status = it.status + (key to message)) }
    }

    private fun runAction(lock: Boolean = true, block: suspend () -> Unit): Job =
        scope.launch {
            actions.withLock {
                try {
                    check(loaded) { "配置未成功加载" }
                    if (lock) takeLock()
                    try {
                        block()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (!lock) throw e
                        pendingNotice = (e as? PendingLeader)?.notice
                        record(pendingNotice?.message ?: "操作未完成 · ${e.message ?: "请核对账户"}")
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { publish(e.message ?: "操作失败，请核对账户") }
            }
        }

    private fun group(id: String) = requireNotNull(disk.groups.singleOrNull { it.id == id }) { "请选择已保存的复制组" }

    /** openSession reads the existing broker flow. It does not request a balance refresh. */
    private fun choice(broker: BrokerPlugin, a: AccountInfo): CopyChoice {
        val aliases = runtime.accountAliases.aliases.value
        val login = aliases.login(broker.descriptor)
        val id = broker.descriptor.id
        val alias = aliases.account(id, a)
        val market = broker.market.value
        val session = runCatching { broker.openSession(a.id) }.getOrNull()
        val snapshot = session?.state?.value?.takeIf { it.accountId == a.id && market.connected }
        val risk = runtime.accountRisk
        val rule = risk.rule(broker, a.id)
        val summary = when {
            risk.storageUnreadable.value -> "风控记录读取失败"
            rule.brackets.enabled -> "金额保护与复制冲突"
            else -> session?.let { risk.restriction(broker, it) } ?: buildList {
                rule.orderLimits.maxLots?.let { add("上限 ${it / 100.0} 张") }
                if (rule.orderLimits.blockedSymbols.isNotEmpty()) add("品种限制")
                if (rule.limits != null) add("日盈亏")
                rule.cooldown?.let { add("冷静 ${it.minutes} 分钟") }
            }.joinToString(" · ").ifBlank { "未开启" }
        }
        return CopyChoice(CopyAccount(id, a.id), "$login · $alias (${a.id})", broker.descriptor.environment.live,
            broker.copyReady(a.id) && snapshot != null && snapshot.holdingsComplete && a.currency == "USD",
            alias, snapshot?.takeIf { a.currency == "USD" && it.balanceKnown && it.balanceConfirmed }?.balanceMicros,
            summary, session == null || risk.copyConflict(broker, session, true) != null, login,
            snapshot?.let { copyExposure(it.positions.isNotEmpty(), it.orders) } ?: CopyExposure.REVIEW,
            risk.storageUnreadable.value || session == null || risk.copyConflict(broker, session, false) != null)
    }

    private inner class Participant(val key: CopyAccount) {
        val plugin = runtime.registry.plugins.singleOrNull { it.descriptor.id == key.broker && it.supported() }
            ?: error("请先登录 ${key.account} 所属通道")
        val account = requireNotNull(plugin.accounts.singleOrNull { it.id == key.account && !it.readOnly }) { "账户不存在或只读" }
        val session = runtime.accountRisk.guard(plugin, plugin.openSession(key.account))
        private lateinit var baseline: AccountSnapshot

        init {
            require(session.account == account && account.currency == "USD" && session.state.value.accountId == key.account) {
                "账户不匹配或不支持该币种"
            }
        }

        fun current() = runtime.registry.plugins.any { it === plugin } && plugin.accounts.contains(account) &&
            plugin.market.value.connected && session.state.value.accountId == key.account

        fun admit(leader: Boolean) {
            require(current() && plugin.copyReady(key.account) && session.state.value.holdingsComplete) {
                "${key.account} 交易或持仓数据未就绪"
            }
            require(!runtime.accountRisk.storageUnreadable.value) { "风控记录读取失败" }
            for (login in runtime.registry.plugins) {
                if (login.descriptor.environment != plugin.descriptor.environment ||
                    login.accounts.none { it.id == key.account }) continue
                val candidate = if (login === plugin) session else login.openSession(key.account)
                runtime.accountRisk.copyConflict(login, candidate, !leader)?.let { error("${key.account} · $it") }
            }
        }

        val firstSeen = ConcurrentHashMap<String, Long>()
        private var history = emptySet<String>()
        fun observe(snapshot: AccountSnapshot) {
            for (fill in snapshot.executions) if (fill.id !in history) firstSeen.putIfAbsent(fill.id, System.nanoTime())
        }

        fun newActivity(snapshot: AccountSnapshot, symbol: String): Boolean =
            snapshot.positions.any { it.symbol == symbol } ||
                snapshot.orders.any { it.request.symbol == symbol } ||
                snapshot.executions.any { it.id !in history && it.symbol == symbol }

        fun arm(leader: Boolean) {
            admit(leader)
            // Re-read the broker flow at confirmation. The panel can be one refresh behind.
            val now = session.state.value
            require(current() && now.accountId == key.account && plugin.copyReady(key.account) && now.holdingsComplete) {
                "${key.account} 交易或持仓数据未就绪"
            }
            val exposure = copyExposure(now.positions.isNotEmpty(), now.orders)
            if (leader) {
                require(exposure != CopyExposure.POSITION) { "主账户 ${key.account} 仍有持仓，请在全部合约空仓后重试" }
                require(exposure.leaderReady) { "主账户 ${key.account} 存在待核对的委托，请先核对券商回报" }
            } else {
                require(exposure == CopyExposure.FLAT) { "跟随账户 ${key.account} 须全部合约空仓且无挂单" }
                require(policy.reservations.outstanding(key, now) == 0L) { "${key.account} 仍有在途委托，请先核对" }
            }
            exitBook.requireSettled(key, now)
            baseline = now
            history = now.executions.mapTo(hashSetOf()) { it.id }
        }

        fun endpoint(symbol: String): CopyEndpoint {
            val spec = plugin.instruments.singleOrNull { it.symbol == symbol && it.copyEligible() }
                ?: error("通道缺少可交易到期合约 $symbol")
            return CopyEndpoint(plugin, session, spec, queues.getOrPut(key) { CopyWriteQueue() }, exitBook) {
                current() && plugin.instruments.any { it == spec }
            }
        }

        fun initial(symbol: String) = CopyFrame(null, baseline.orders.filter { it.request.symbol == symbol },
            baseline.executions.filter { it.symbol == symbol })

        suspend fun match(source: Instrument, selector: String): CopyEndpoint {
            val match = CopyMatch(source, selector)
            var dest = match.resolve(plugin.instruments)
            if (dest == null) {
                // Share a cold search across followers on the same login. Never change the selected chart.
                val done = withTimeoutOrNull(10000) {
                    searches.getOrPut(key.broker) { Mutex() }.withLock {
                        if (match.resolve(plugin.instruments) == null) plugin.searchInstruments(match.query)
                    }
                    true
                }
                check(done == true) { "查询 ${match.query} 合约超时" }
                dest = match.resolve(plugin.instruments)
            }
            return endpoint(requireNotNull(dest) { "找不到与 ${source.symbol} 对应的 ${match.query} 同月合约" }.symbol)
        }
    }

    private fun endpoint(key: CopyAccount, symbol: String) = Participant(key).endpoint(symbol)

    private fun forgetHolding(account: CopyAccount) {
        recovering.remove(account)?.cancel()
        held.keys.removeAll { it.account == account }
    }

    private fun clearBindings(g: CopyGroup) {
        g.followers.forEach { forgetHolding(it.account) }
        val keys = g.members().toSet()
        mutable.update { it.copy(bound = it.bound - keys, status = it.status - keys,
            routes = it.routes.filterKeys { route -> route.account !in keys }, startedGroups = it.startedGroups - g.id) }
    }

    private fun bind(main: CopyEndpoint, child: CopyEndpoint) {
        mutable.update {
            it.copy(bound = it.bound + mapOf(
                main.key to (it.bound[main.key].orEmpty() + main.spec.symbol),
                child.key to (it.bound[child.key].orEmpty() + child.spec.symbol)))
        }
        updateQuotes()
    }

    fun save(group: CopyGroup) {
        runAction {
            check(group.id !in jobs) { "请先暂停复制" }
            group.validate(disk.groups)
            val old = disk.groups.indexOfFirst { it.id == group.id }
            val groups = disk.groups.toMutableList().apply { if (old >= 0) set(old, group) else add(group) }
            val previous = disk.groups.getOrNull(old)
            runtime.accountRisk.withCopyBinding {
                checkMembers(group, previous)
                record("已保存 · ${group.name}", groups, required = true)
            }
            previous?.let(::clearBindings)
        }
    }

    fun remove(id: String) = reviewed(id) {
        check(id !in jobs) { "请先暂停复制" }
        val previous = group(id)
        runtime.accountRisk.withCopyBinding {
            record("已移除 · ${previous.name}，券商委托保持不变", disk.groups.filterNot { it.id == id }, required = true)
        }
        clearBindings(previous)
    }

    private fun updateQuotes() {
        val demand = disk.groups.flatMap { g ->
            val running = jobs[g.id]
            if (running == null && g.id !in warming) {
                quoteSets.remove(g.id)
                return@flatMap emptyList()
            }
            quoteSets[g.id].orEmpty().filterKeys { key ->
                g.id in warming || key == g.master || running?.containsKey(key) == true
            }.flatMap { (key, symbols) -> symbols.map { key.broker to it } }
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        runtime.alerts.setCopyDemand(demand)
    }

    private fun reviewed(id: String, block: suspend () -> Unit) {
        val shown = state.value.groups.singleOrNull { it.id == id }
        runAction {
            require(shown != null && group(id) == shown) { "复制组已变化，请重新确认" }
            block()
        }
    }

    private fun compatible(child: Participant): Boolean {
        val risk = runtime.accountRisk
        val rule = risk.rule(child.plugin, child.key.account)
        return !risk.storageUnreadable.value && !rule.brackets.enabled && rule.cooldown == null &&
            rule.orderLimits.maxLots == null && rule.orderLimits.blockedSymbols.isEmpty() &&
            risk.restriction(child.plugin, child.session) == null
    }

    private fun checkMembers(g: CopyGroup, old: CopyGroup?) {
        val others = disk.groups.filterNot { it.id == g.id }.flatMap { it.members() }
        val seen = others.mapNotNull { key -> plugin(key)?.let { it.descriptor.environment to key.account } }.toMutableSet()
        for (key in g.members()) {
            val channel = plugin(key)
            if (channel == null && old?.followers?.any { it.account == key && it.paused } == true &&
                g.followers.any { it.account == key && it.paused }) continue
            val account = Participant(key)
            require(seen.add(account.plugin.descriptor.environment to key.account)) { "不同登录重复绑定了同一交易账户" }
            account.admit(key == g.master)
            require(key == g.master || !account.plugin.descriptor.environment.live ||
                runtime.registry.get(g.master.broker).descriptor.environment.live) { "模拟账户不能带实盘" }
        }
    }

    private fun prepareLeader(g: CopyGroup): Participant {
        checkMembers(g, g)
        return Participant(g.master)
    }

    private suspend fun prepareChild(main: Participant, rule: CopyFollower): Participant {
        val child = Participant(rule.account)
        reconcile(child.key)
        child.arm(leader = false)
        require(main.plugin.descriptor.environment.live || !child.plugin.descriptor.environment.live) { "模拟账户不能带实盘" }
        require(compatible(child)) { "${rule.account.account} 的交易风控与复制冲突" }
        return child
    }

    private fun saved(key: CopyAccount, contract: String): StoredCopyLimit? {
        if (contract.isEmpty()) return null
        val current = plugin(key)
        return disk.limits.singleOrNull { it.key == key && it.contract == contract &&
            (current == null || current.descriptor.environment == it.environment) && it.value.checkedAt > 0 }
    }

    private fun cache(limit: StoredCopyLimit, message: String, required: Boolean = true) {
        val remaining = disk.limits.filterNot {
            it.key == limit.key && it.environment == limit.environment && it.contract == limit.contract
        }
        record("${limit.key.account} · $message", limits = remaining + limit, required = required)
    }

    private fun rejection(key: CopyAccount, reason: String, symbol: String) {
        val why = copyDenial(reason)
        if (why.manage) policy.manageOnly.add(key)
        scope.launch {
            val old = membership(key)?.let(::setup)?.selections.orEmpty().mapNotNull { saved(key, it.contract) }
            if (key in policy.manageOnly) status(key, "仅管理持仓 · ${reason.take(100)}")
            val invalid = why.affected(old, symbol)
            if (invalid.isNotEmpty()) for (limit in invalid) cache(limit.copy(value = limit.value.copy(valid = false)),
                "${limit.contract} 额度待核对 · ${reason.take(100)}", required = false)
            else record("${key.account} · 指令未通过 · ${reason.take(100)}")
        }
    }

    private fun editable(key: CopyAccount): Participant {
        val group = requireNotNull(disk.groups.singleOrNull { key in it.members() }) { "账户已移除" }
        require(group.id !in jobs) { "请先暂停复制组" }
        return Participant(key).also { it.admit(group.master == key) }
    }

    private fun reviewedSetup(key: CopyAccount, view: CopyView, contract: String?): CopyTrialSetup {
        val group = requireNotNull(membership(key)) { "账户已移除" }
        val setup = requireNotNull(setup(group)) { "请先在启动时选择试算合约" }
        require(view.groups.singleOrNull { it.id == group.id } == group && view.trialSetups[group.id] == setup &&
            setup.selections.all { it.contract == copyDelivery(it.symbol) } &&
            setup.ratios[key] in 1..100) { "请重新核对复制组及试算合约" }
        return requireNotNull(setup.trials().singleOrNull { contract == null || it.contract == contract }) { "请选择要核对的合约" }
    }

    private suspend fun trialSpec(p: Participant, setup: CopyTrialSetup): Instrument {
        val g = requireNotNull(membership(p.key))
        val main = Participant(g.master)
        require(setup.bindingCurrent(main.plugin.instruments)) { COPY_BINDING_CHANGED }
        val source = main.endpoint(setup.symbol).spec
        val dest = if (p.key == g.master) source else p.match(source, COPY_AUTO).spec
        require(copyDelivery(dest.symbol) == setup.contract) { "试算合约月份不符" }
        CopyPlan(source, dest, CopyFollower(p.key, symbol = dest.symbol))
        return dest
    }

    private fun CopyCapacity.native(setup: CopyTrialSetup, key: CopyAccount): Int {
        val quota = quota(setup.symbol, setup.ratios.getValue(key)) ?: return 0
        return (quota.remaining(setup.symbol, 0) / 100).toInt()
    }

    fun confirmLimit(account: CopyAccount, max: Int, contract: String? = null) {
        val view = state.value
        runAction {
            require(max in 1..COPY_QTY_CEILING) { "请输入 1 至 $COPY_QTY_CEILING 张" }
            val participant = editable(account)
            val setup = reviewedSetup(account, view, contract)
            val plugin = participant.plugin
            val spec = trialSpec(participant, setup)
            val rms = (plugin as? RithmicBroker)?.copyRms(account.account, spec, manual = true)
            val ceiling = if (plugin is RithmicBroker) rms?.native(setup, account)
                else saved(account, setup.contract)?.brokerMax
            require(ceiling == null || max <= ceiling) { "不能超过已知额度 $ceiling 张，请先重新试算" }
            cache(StoredCopyLimit(account, plugin.descriptor.environment, CopyCapacity(max, "自定义 · ${spec.symbol}",
                System.currentTimeMillis(), unit = if (isCopyMicro(spec.symbol)) "Micro" else "Mini", rms = rms?.rms,
                liveBalanceMicros = if (plugin.descriptor.environment.live) participant.session.state.value.copyBalance() else null),
                ceiling, setup.contract, userCeiling = max), "已确认 ${spec.symbol} 本地上限 $max 张")
        }
    }

    private suspend fun trial(p: Participant, setup: CopyTrialSetup, spec: Instrument, clearManual: Boolean = false) {
        val key = p.key
        val old = saved(key, setup.contract)
        publish("${key.account} · 正在试算 ${spec.symbol} 账户额度")
        val result = try {
            probeCopyLimit(key, p.plugin, p.session, runtime.orderCapacity, old, spec, setup, clearManual = clearManual)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (old != null && saved(key, setup.contract) == old) cache(old.copy(value = old.value.copy(valid = false)), "额度待核对", required = false)
            error("${key.account} · ${e.message ?: "无法取得额度"}")
        }
        require(p.current() && p.endpoint(spec.symbol).spec == spec && saved(key, setup.contract) == old) {
            "账户、额度或合约已变化，请重新核对"
        }
        cache(result, "${result.value.source} · 试算上限 ${result.value.max} ${result.value.unit}")
        require(result.value.valid) { "${key.account} 没有可用额度" }
    }

    /** Called only before an increase. The order guard invokes this before acquiring
     * its write locks. Each account serializes checks across all selected contracts. */
    private suspend fun refreshBeforeEntry(g: CopyGroup, follower: CopyAccount? = null) = withContext(dispatcher) {
        val current = group(g.id)
        val epoch = pauses[g.id] ?: 0L
        val selected = requireNotNull(setup(current)) { "复制范围待核对" }
        val running = jobs[g.id]?.keys?.toSet() ?: error("复制已暂停")
        require(current.master == g.master && (follower == null || follower in running)) { "复制组已变化" }
        val keys = if (follower == null) listOf(current.master) + running else listOf(follower)
        fun active() = scope.isActive && current == group(g.id) && (pauses[g.id] ?: 0L) == epoch &&
            jobs[g.id]?.keys == running && setup(current) == selected
        for (key in keys) {
            val broker = plugin(key) ?: error("${key.account} 账户离线")
            if (!broker.descriptor.environment.live) continue
            liveChecks.getOrPut(key) { Mutex() }.withLock {
                require(active()) { "复制组已变化，请重新确认" }
                val p = Participant(key)
                val cash = p.session.state.value.copyBalance()
                for (trial in selected.trials()) {
                    val previous = requireNotNull(saved(key, trial.contract)?.takeIf { it.value.valid }) { "${key.account} 额度待核对" }
                    if (cash == previous.value.liveBalanceMicros) continue
                    require(active()) { "复制组已变化，请重新确认" }
                    p.admit(key == current.master)
                    val spec = trialSpec(p, trial)
                    val next = try {
                        probeCopyLimit(key, p.plugin, p.session, runtime.orderCapacity, previous, spec, trial, liveRefresh = true)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        record("${key.account} · 实盘余额变化，试算未确认，本次不增加仓位")
                        throw e
                    }
                    require(active() && p.current() && saved(key, trial.contract) == previous && p.endpoint(spec.symbol).spec == spec &&
                        p.session.state.value.copyBalance() == cash) { "实盘试算期间账户或合约已变化" }
                    cache(next, "实盘余额变化 · 重新试算 ${spec.symbol} · ${next.value.max} ${next.value.unit}")
                    require(next.value.valid) { "${key.account} 没有可用额度" }
                }
            }
        }
    }

    fun clearLimit(account: CopyAccount, contract: String) {
        if (!trialRequests.add(account)) return
        val before = state.value
        runAction {
            val p = editable(account)
            val setup = reviewedSetup(account, before, contract)
            val old = saved(account, contract)
            val spec = trialSpec(p, setup)
            require(old?.manualCeiling != null && saved(account, contract) == old &&
                state.value.capacities[account] == before.capacities[account]) { "额度已变化，请重新确认" }
            trial(p, setup, spec, clearManual = true)
        }.invokeOnCompletion { trialRequests.remove(account) }
    }

    fun recheck(account: CopyAccount, contract: String? = null) {
        if (!trialRequests.add(account)) return
        val before = state.value
        runAction {
            if (state.value.capacities[account] == before.capacities[account]) {
                val p = editable(account)
                val setup = reviewedSetup(account, before, contract)
                trial(p, setup, trialSpec(p, setup))
            }
        }.invokeOnCompletion { trialRequests.remove(account) }
    }

    // Consume only the already-pushed RMS book. A lower product or account
    // allowance can tighten the cached pool. Never auto-raise a manual cap.
    private suspend fun tightenRms(key: CopyAccount, force: Boolean = false) {
        val broker = plugin(key) as? RithmicBroker ?: return
        val selected = membership(key)?.let(::setup) ?: return
        val signal = broker to broker.openSession(key.account).state.value.orderCapacityRevision
        if (!force && rmsRevision[key] == signal) return
        rmsRevision[key] = signal
        for (trial in selected.trials()) {
            val previous = saved(key, trial.contract)?.takeIf { it.value.valid } ?: continue
            tightenTrialRms(key, broker, previous, trial)
        }
    }

    private suspend fun tightenTrialRms(key: CopyAccount, broker: RithmicBroker, previous: StoredCopyLimit, setup: CopyTrialSetup) {
        val next = try {
            val spec = broker.instruments.single { it.copyEligible() && copyDelivery(it.symbol) == setup.contract }
            broker.copyRms(key.account, spec, manual = !previous.value.source.startsWith("RMS"))
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { CopyCapacity(0, "RMS", System.currentTimeMillis(), false) }
        if (next == null && previous.brokerMax == null) return
        if (next == null || !next.valid || (previous.value.productMax != null && next.productMax == null)) {
            policy.manageOnly.add(key)
            cache(previous.copy(value = previous.value.copy(valid = false)), "RMS 额度待核对", required = false)
            return
        }
        val old = previous.value
        val tightened = old.tightenedBy(next, setup.symbol, setup.ratios.getValue(key))
        if (tightened != old || previous.brokerMax == null) {
            cache(previous.copy(value = tightened, brokerMax = next.max),
                "RMS 已收紧至 ${tightened.native(setup, key)} 张", required = false)
        }
    }

    private suspend fun initialize(g: CopyGroup, epoch: Long, setup: CopyTrialSetup): List<CopyEndpoint> {
        val endpoints = mutableListOf<CopyEndpoint>()
        for (key in g.members()) {
            for (item in setup.trials()) {
                require((pauses[g.id] ?: 0L) == epoch) { "已取消启动" }
                val current = saved(key, item.contract)?.takeIf { it.value.max in 0..COPY_QTY_CEILING }
                // A paused, offline member still constrains the group through its saved limits.
                if (current == null || plugin(key) != null) {
                    val p = Participant(key)
                    val spec = trialSpec(p, item)
                    endpoints += p.endpoint(spec.symbol)
                    if (current == null) trial(p, item, spec)
                }
            }
            tightenRms(key, force = true)
            for (item in setup.selections) require(saved(key, item.contract)?.value?.valid == true) {
                "${key.account} ${item.symbol} 额度待核对，请重新试算或确认"
            }
        }
        return endpoints
    }

    private fun checkOrders(snapshot: AccountSnapshot, setup: CopyTrialSetup) {
        val outside = snapshot.orders.firstOrNull { !it.reduceOnly && !it.isProtection && !setup.allows(it.request.symbol) }
        require(outside == null) { "主账户有范围外开仓挂单 ${outside?.request?.symbol}，请先处理" }
    }

    private fun checkBudget(g: CopyGroup, main: Participant) {
        val setup = requireNotNull(setup(g)) { "请先选择试算合约" }
        val snapshot = main.session.state.value
        checkOrders(snapshot, setup)
        val budgets = requireNotNull(g.quotas(capacities(), setup)) { "账户额度待核对" }.values
        if (policy.reservations.outstanding(g.master, snapshot) != 0L) {
            throw PendingLeader(PendingNotice(g.master, policy.reservations.uncertain(g.master, snapshot)))
        }
        require(setup.scope.any { symbol ->
            budgets.all { it.available(isCopyMicro(symbol), CopyLots()) > 0L }
        }) { "倍数过高，整组不足一张" }
        require(!budgets.exceeded(snapshot)) { "主账户开仓挂单超过整组上限" }
    }

    private data class ReadyRoute(val src: CopyEndpoint, val dst: CopyEndpoint)

    private suspend fun resolveRoutes(main: Participant, children: List<Participant>, setup: CopyTrialSetup): Map<CopyAccount, List<ReadyRoute>> {
        val sources = setup.scope.map { symbol ->
            val delivery = copyDelivery(symbol)
            fun find() = main.plugin.instruments.filter { it.copyEligible() && copyDelivery(it.symbol) == delivery }
            if (find().isEmpty()) {
                val query = symbol.trimEnd { it.isDigit() }
                check(withTimeoutOrNull(10000) { main.plugin.searchInstruments(query); true } == true) { "复制合约 $symbol 查询超时" }
            }
            val spec = requireNotNull(find().singleOrNull()) { "主账户缺少唯一的同月配对合约 $symbol" }
            main.endpoint(spec.symbol)
        }
        return children.associate { child ->
            child.key to sources.map { source ->
                val dest = child.match(source.spec, COPY_AUTO)
                require(setup.allows(dest.spec.symbol)) { "配对合约月份不符" }
                CopyPlan(source.spec, dest.spec, CopyFollower(child.key, symbol = dest.spec.symbol))
                ReadyRoute(source, dest)
            }
        }
    }

    /** Subscribe once per actual contract. A failed start releases its demand. */
    private suspend fun prepareRoutes(g: CopyGroup, main: Participant, children: List<Participant>, setup: CopyTrialSetup,
                                      epoch: Long, activate: suspend (Map<CopyAccount, List<ReadyRoute>>) -> Unit) {
        val old = quoteSets[g.id]
        check(warming.add(g.id)) { "正在准备复制" }
        var activated = false
        try {
            require(setup.bindingCurrent(main.plugin.instruments)) { COPY_BINDING_CHANGED }
            publish("${g.name} · 正在核对复制合约和行情")
            val pairs = resolveRoutes(main, children, setup)
            val endpoints = pairs.values.flatten().flatMap { listOf(it.src, it.dst) }.distinctBy { it.key to it.spec.symbol }
            val subscriptions = endpoints.groupBy { it.key }.mapValues { (_, ends) -> ends.map { it.spec.symbol }.toSet() }
            quoteSets[g.id] = old.orEmpty() + subscriptions
            updateQuotes()
            val feeds = endpoints.distinctBy { it.key.broker to it.spec.symbol }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (true) {
                require((pauses[g.id] ?: 0L) == epoch) { "已取消启动" }
                val missing = feeds.filterNot { it.plugin.copyHasQuote(it.spec.symbol) }
                if (missing.isEmpty()) break
                val note = missing.joinToString { "${it.key.account} ${it.spec.symbol}" }
                check(System.nanoTime() < deadline) { "未收到有效报价 · $note，未启动" }
                mutable.update { it.copy(message = "等待报价 · $note") }
                delay(120)
            }
            for (child in children) reconcile(child.key)
            require(endpoints.all { it.current() }) { "复制合约已变化" }
            activate(pairs)
            activated = true
        } finally {
            warming.remove(g.id)
            if (!activated) {
                if (old == null) quoteSets.remove(g.id) else quoteSets[g.id] = old
            }
            updateQuotes()
            publish(state.value.message)
        }
    }

    fun start(id: String, request: CopyTrialSetup) {
        val setup = request.copy(ratios = request.ratios.toMap(), additional = request.additional.toList())
        val epoch = pauses[id] ?: 0L
        reviewed(id) {
            val g = group(id)
            g.validate(disk.groups)
            check(id !in jobs) { "已在运行" }
            val enabled = g.followers.filterNot { it.paused }
            require(enabled.isNotEmpty()) { "全部跟随账户已暂停，请先恢复至少一个账户" }
            val main = prepareLeader(g)
            val children = enabled.map { it to prepareChild(main, it) }
            main.arm(leader = true)
            require(setup.ratios.keys == g.members().toSet() && setup.ratios.values.all { it in 1..100 }) {
                "请为每个账户填写 1 至 100 的 Mini / Micro 换算比例"
            }
            require(setup.bindingCurrent(main.plugin.instruments)) { COPY_BINDING_CHANGED }
            require(setup.selections.distinctBy { it.contract }.size == setup.selections.size) { "同一到期合约不能重复选择" }
            val selected = setup.selections.map { choice ->
                val spec = main.endpoint(choice.symbol).spec
                require(choice.contract == copyDelivery(spec.symbol) &&
                    CopyMatch(spec, COPY_AUTO).resolve(main.plugin.instruments) == spec) { "请重新选择到期合约" }
                spec
            }
            checkOrders(main.session.state.value, setup)
            val trial = SavedTrial(setup.symbol, setup.contract, setup.ratios.map { (k, v) -> SavedRatio(k, v) },
                setup.continuousSymbol, setup.additional)
            if (disk.trials[id] != trial) record("${g.name} · 试算合约 ${setup.displaySymbol}", required = true,
                trials = disk.trials + (id to trial))
            prepareRoutes(g, main, children.map { it.second }, setup, epoch) { pairs ->
                val endpoints = initialize(g, epoch, setup)
                // A cancellation may have settled while waiting for a capacity probe.
                reconcile(g.master)
                require(pairs.values.flatten().all { it.src.current() && it.dst.current() &&
                    it.src.plugin.copyHasQuote(it.src.spec.symbol) && it.dst.plugin.copyHasQuote(it.dst.spec.symbol) }) {
                    "试算期间行情或合约已变化，请重新启动"
                }
                // A dry run may take seconds. Revalidate every endpoint and the
                // complete leader book immediately before activating the entry gate.
                runtime.accountRisk.withCopyBinding {
                    require((pauses[id] ?: 0L) == epoch && group(id) == g) { "已取消启动" }
                    require(endpoints.all { it.current() } && selected.all { main.endpoint(it.symbol).spec == it }) { "试算合约已变化" }
                    require(setup.bindingCurrent(main.plugin.instruments)) { COPY_BINDING_CHANGED }
                    checkMembers(g, g)
                    children.forEach { it.second.arm(leader = false) }
                    main.arm(leader = true)
                    checkBudget(g, main)
                    val action = if (id in state.value.startedGroups) "已恢复" else "已启动"
                    val allowed = setup.scope.joinToString("、")
                    val stopRule = if (g.requireStop) "必须设置止损" else "允许无止损复制"
                    record("${g.name} · ${action}成交复制 · $allowed · $stopRule", required = true)
                    clearBindings(g)
                    policy.manageOnly.remove(g.master)
                    status(g.master, "$allowed · 等待主账户交易")
                    children.forEach { (rule, child) -> launchFollower(g, main, child, rule, pairs.getValue(child.key)) }
                    updateQuotes()
                    publish("${g.name} · $action")
                }
            }
        }
    }

    private fun launchFollower(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower,
                               pairs: List<ReadyRoute>) {
        val running = jobs.getOrPut(g.id) { mutableMapOf() }
        check(!rule.paused && child.key !in running)
        forgetHolding(child.key)
        val epoch = pauses[g.id] ?: 0L
        policy.stopped.remove(child.key)
        policy.manageOnly.remove(child.key)
        mutable.update { it.copy(disconnects = it.disconnects - child.key) }
        rememberConnected(main, main.session.state.value)
        rememberConnected(child, child.session.state.value)
        status(child.key, "等待主账户交易")
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val taskJob = currentCoroutineContext().job
            try {
                coroutineScope {
                    val worker = currentCoroutineContext().job
                    val monitors = listOf(main, child).map { account ->
                        launch {
                            account.plugin.market.first { !it.connected }
                            disconnected(g, child.key)
                            worker.cancel(CancellationException("连接中断"))
                        }
                    }
                    try {
                        discover(g, main, child, rule, pairs)
                    } finally { monitors.forEach { it.cancel() } }
                }
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                if (!main.plugin.market.value.connected || !child.plugin.market.value.connected) disconnected(g, child.key)
                failed(g, child.key, e)
            } finally {
                if (running[child.key] === taskJob) {
                    running.remove(child.key)
                    if (running.isEmpty()) {
                        jobs.remove(g.id)
                        status(g.master, "已停止")
                    }
                    updateQuotes()
                    publish(state.value.message)
                    watchReturn(g, main, child, pairs, epoch)
                }
            }
        }
        running[child.key] = task
        task.start()
    }

    private fun watchReturn(g: CopyGroup, main: Participant, child: Participant, pairs: List<ReadyRoute>, epoch: Long) {
        val key = child.key
        val proofs = pairs.mapNotNull { pair ->
            held.remove(CopyRouteKey(key, pair.dst.spec.symbol))?.let { pair to it }
        }
        val loss = state.value.disconnects[key] ?: return
        val trial = setup(g) ?: return
        if (proofs.isEmpty()) return
        // The broker may check this at its final send gate, outside the controller dispatcher.
        fun allowed(): Boolean {
            val view = state.value
            return scope.isActive && key !in policy.stopped && (pauses[g.id] ?: 0L) == epoch &&
                view.disconnects[key]?.time == loss.time && view.trialSetups[g.id] == trial &&
                view.groups.singleOrNull { it.id == g.id } == g && key !in view.runningFollowers[g.id].orEmpty() &&
                main.current() && child.current() && compatible(child)
        }
        recovering[key] = scope.launch {
            try {
                supervisorScope {
                    for ((pair, proof) in proofs) launch verify@{
                        val route = CopyRouteKey(key, pair.dst.spec.symbol)
                        val result = try {
                            if (recoverCopyExit(pair.src, pair.dst, proof, ::allowed) {
                                trace(g, route, it, "重连残仓平仓", false)
                            }) "重连核对 · 原复制残仓已平，未恢复复制"
                            else "重连核对未通过 · 请人工核对持仓，未恢复复制"
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { "重连核对 · ${e.message.orEmpty().take(100)}，未重试" }
                        if (!isActive || key in policy.stopped) return@verify
                        val text = "${g.name} · ${key.account} · ${route.symbol} · $result"
                        record(text, event = CopyEvent(System.currentTimeMillis(), text,
                            CopyEventKind.REVIEW, g.id, key, route.symbol))
                    }
                }
            } finally {
                recovering.remove(key, currentCoroutineContext().job)
            }
        }
    }

    /** Invalidate immediately, before an unrelated flatten or capacity probe
     * can monopolize the action queue. The queued transition persists the opt-out. */
    private fun interrupt(id: String, key: CopyAccount, reason: String) {
        if (!policy.stopped.add(key)) return
        scope.launch {
            val g = disk.groups.singleOrNull { it.id == id } ?: return@launch
            if (g.followers.none { it.account == key && !it.paused }) return@launch
            pauses.merge(id, 1L, Long::plus)
            if (channel == null) {
                try { takeLock() } catch (e: Exception) {
                    publish(e.message ?: "请核对其他窗口中的复制配置")
                    return@launch
                }
            }
            val running = jobs[id]
            forgetHolding(key)
            running?.remove(key)?.cancel()
            if (running?.isEmpty() == true) {
                jobs.remove(id)
                status(g.master, "已停止")
            }
            val changed = g.copy(followers = g.followers.map { if (it.account == key) it.copy(paused = true) else it })
            val groups = disk.groups.map { if (it.id == id) changed else it }
            val residual = book(key, setup(g)).details()
            status(key, "暂停 · $reason · $residual，请自行核对持仓及保护")
            updateQuotes()
            val text = "${g.name} · ${key.account} · 暂停 · $reason，未撤单或平仓 · $residual"
            record(text, groups, event = CopyEvent(System.currentTimeMillis(), text, CopyEventKind.REVIEW, g.id, key))
        }
    }

    fun setFollowerPaused(id: String, account: CopyAccount, paused: Boolean, shown: CopyView = state.value) {
        val now = state.value
        if (paused && now.disconnects[account]?.group == id) policy.stopped.add(account)
        if (paused && id !in now.active) pauses.merge(id, 1L, Long::plus)
        if (paused && account in now.runningFollowers[id].orEmpty() && now.groups.singleOrNull { it.id == id } == shown.groups.singleOrNull { it.id == id } &&
            (now.runningFollowers[id]?.singleOrNull() != account || shown.runningFollowers[id]?.singleOrNull() == account)) {
            policy.stopped.add(account)
        }
        val epoch = pauses[id] ?: 0L
        runAction {
            val g = group(id)
            val before = shown.groups.singleOrNull { it.id == id }
            val old = requireNotNull(g.followers.singleOrNull { it.account == account }) { "跟随账户已变更" }
            val reconnect = !paused && !old.paused && account in shown.disconnects
            if (old.paused == paused && !reconnect) return@runAction
            if (reconnect) {
                require(id in jobs && account !in jobs[id].orEmpty() &&
                    shown.disconnects[account] == state.value.disconnects[account] &&
                    shown.books[account] == book(account, setup(g)) &&
                    shown.books[g.master] == book(g.master, setup(g))) { "断线后仓位已变化，请重新核对" }
            }
            // A queued resume must never turn into a live start after a group change.
            require(if (paused) before?.master == g.master && old in before.followers
                else before == g && (id in shown.active) == (id in jobs)) { "复制组已变化，请重新确认" }
            val rule = old.copy(paused = paused)
            val next = g.copy(followers = g.followers.map { if (it.account == account) rule else it })
            next.validate(disk.groups)
            val groups = disk.groups.map { if (it.id == id) next else it }
            val label = "${g.name} · ${account.account}"
            if (paused) {
                // An ordinary click must not silently become a group pause while queued.
                val running = jobs[id]
                if (running?.keys?.singleOrNull() == account && shown.runningFollowers[id]?.singleOrNull() != account) {
                    policy.stopped.remove(account)
                    error("仅剩一个跟随账户运行，请重新点击并确认暂停整组")
                }
                // Invalidate queued broker writes before any file I/O. Keep matched symbols
                // available for explicit position review or a separately confirmed flatten.
                val task = running?.remove(account)
                if (running != null && running.isEmpty()) {
                    jobs.remove(id)
                    status(g.master, "已停止")
                }
                forgetHolding(account)
                policy.stopped.add(account)
                task?.cancel()
                status(account, "已暂停 · 请核对挂单和持仓")
                updateQuotes()
                // Even if the disk is full, keep this account disabled for the current session.
                record("$label · 已暂停复制，未撤单或平仓", groups)
            } else {
                if (id !in jobs) {
                    runtime.accountRisk.withCopyBinding {
                        require((pauses[id] ?: 0L) == epoch) { "已暂停，请重新确认" }
                        Participant(account).admit(leader = false)
                        record("$label · 已恢复，整组手动启动后生效", groups, required = true)
                        policy.stopped.remove(account)
                        status(account, "等待启动")
                    }
                } else {
                    val main = prepareLeader(next)
                    val child = prepareChild(main, rule)
                    main.arm(leader = true)
                    val trial = requireNotNull(setup(g))
                    prepareRoutes(g, main, listOf(child), trial, epoch) { pairs ->
                        tightenRms(account, force = true)
                        reconcile(g.master)
                        runtime.accountRisk.withCopyBinding {
                            require(group(id) == g && id in jobs && (pauses[id] ?: 0L) == epoch) { "运行状态已变化，请重新确认" }
                            if (reconnect) require(account !in jobs[id].orEmpty() &&
                                shown.disconnects[account] == state.value.disconnects[account] &&
                                shown.books[account] == book(account, trial) &&
                                shown.books[g.master] == book(g.master, trial)) { "仓位已变化，请重新核对" }
                            require(trial.bindingCurrent(main.plugin.instruments)) { COPY_BINDING_CHANGED }
                            main.arm(leader = true)
                            child.arm(leader = false)
                            checkBudget(next, main)
                            record("$label · 已恢复复制，仅跟随后续交易", groups, required = true)
                            mutable.update { it.copy(bound = it.bound - account) }
                            launchFollower(next, main, child, rule, pairs.getValue(account))
                            updateQuotes()
                            publish(state.value.message)
                        }
                    }
                }
            }
        }
    }

    private fun failed(g: CopyGroup, key: CopyAccount, e: Exception, symbol: String = ""): String {
        val note = "暂停 · ${e.message ?: "结果不明，请核对"}"
        status(key, note)
        val line = listOf(g.name, key.account, symbol, note).filter { it.isNotEmpty() }.joinToString(" · ")
        runCatching { record(line, event = CopyEvent(System.currentTimeMillis(), line,
            CopyEventKind.REVIEW, g.id, key, symbol)) }.onFailure { publish("$line · 日志写入失败") }
        return note
    }

    private fun routeState(key: CopyRouteKey, mode: CopyRouteMode, note: String = "") {
        mutable.update { it.copy(routes = it.routes + (key to CopyRouteState(mode, note))) }
    }

    /** User-confirmed recovery resets only one ledger. Never replay fills accumulated
     * during a protection stop, connection problem or a rejected entry. */
    fun resumeRoute(id: String, key: CopyRouteKey, shown: CopyView = state.value) {
        val epoch = pauses[id] ?: 0L
        reviewed(id) { recoverRoute(group(id), key, shown, epoch) }
    }

    /** Both review actions validate the exact route again after every suspendable check.
     * Returns true when an existing leader position must finish before copying new entries. */
    private suspend fun recoverRoute(g: CopyGroup, key: CopyRouteKey, shown: CopyView, epoch: Long): Boolean {
        val id = g.id
        val reviewedRoute = shown.routes[key]
        require(g in shown.groups && id in shown.active && reviewedRoute != null && reviewedRoute.mode != CopyRouteMode.READY &&
            g.followers.any { it.account == key.account && !it.paused }) { "合约状态已变化，请重新核对" }
        val owner = controls[key]
        require(owner != null && owner.group == id) { "该账户已停止，请重新启动" }
        reconcile(g.master)
        reconcile(key.account)
        tightenRms(g.master, true)
        tightenRms(key.account, true)
        require(owner.quoted()) { "请等待主从合约有效报价" }
        return runtime.accountRisk.withCopyBinding {
            require(epoch == (pauses[id] ?: 0L) && key.account in jobs[id].orEmpty() &&
                key.account !in policy.stopped && owner === controls[key] && state.value.routes[key] === reviewedRoute &&
                group(id) == g && state.value.trialSetups[id] == shown.trialSetups[id]) { "复制设置已变化，请重新核对" }
            require(g.master !in policy.manageOnly && key.account !in policy.manageOnly &&
                g.quotas(capacities(), requireNotNull(setup(g))) != null) { "账户额度待核对，请先暂停整组并确认额度" }
            require(requireNotNull(setup(g)).bindingCurrent(plugin(g.master)?.instruments.orEmpty(), key.symbol)) { COPY_BINDING_CHANGED }
            owner.resume()
        }
    }

    // Explicitly closing a stopped leg must not disable the other leg. A new
    // opening fill, including an immediate round trip, still counts as interference.
    private fun CopyFrame.hasNewExposure(snapshot: AccountSnapshot, symbol: String): Boolean {
        var remaining = net
        val known = fills.mapTo(hashSetOf()) { it.id }
        for (fill in snapshot.executions) {
            if (fill.symbol != symbol || fill.id in known) continue
            val delta = fill.lotsHundredths * fill.side.direction
            if (!fill.sideKnown || remaining == 0L || (remaining > 0) == (delta > 0) ||
                kotlin.math.abs(delta) > kotlin.math.abs(remaining)) return true
            remaining += delta
        }
        return false
    }

    private suspend fun discover(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower,
                                 pairs: List<ReadyRoute>) = coroutineScope {
        val setup = requireNotNull(setup(g))
        // Include fills received before the channel became ready or before a
        // contract lookup completed in the lag budget. Observe the account,
        // including products for which this group has never created a worker.
        launch {
            main.session.state.collect { snapshot ->
                rememberConnected(main, snapshot)
                main.observe(snapshot)
                tightenRms(main.key)
                val budgets = g.quotas(state.value.capacities, setup)
                if (budgets != null && snapshot.copyUsage() != null && budgets.values.exceeded(snapshot) &&
                    policy.manageOnly.add(main.key)) {
                    status(main.key, "仅管理持仓 · 超过整组上限，请核对")
                    record("${g.name} · 仅管理持仓 · 主账户超过整组上限")
                }
            }
        }
        val subscribed = pairs.mapTo(hashSetOf()) { it.dst.spec.symbol }
        // Outside deliveries have no CopyLink. The account was verified flat at
        // arm. Reconcile third-party positions using only its existing stream.
        launch {
            val owner = currentCoroutineContext().job
            val exits = CopyOutside(child.plugin, child.session,
                queues.getValue(child.key), child.key, exitBook,
                { code -> child.initial(code).fills },
                { code ->
                    owner.isActive && child.key !in policy.stopped && g.id in state.value.active &&
                        main.current() && child.current() && compatible(child) &&
                        main.session.state.value.holdingsComplete && main.plugin.copyReady(main.key.account) &&
                        !setup.allows(code) && !policy.reservations.hasUnsettled(child.key, child.session.state.value, code)
                },
                { code, id -> trace(g, CopyRouteKey(child.key, code), id, "范围外独立仓平仓", false) }
            ) { code, detail, review ->
                val text = "${g.name} · ${child.key.account} $code · $detail"
                record(text, event = CopyEvent(System.currentTimeMillis(), text,
                    if (review) CopyEventKind.REVIEW else CopyEventKind.INFO, g.id, child.key, code))
            }
            combine(child.session.state, main.session.state.map { it.holdingsComplete }.distinctUntilChanged(),
                child.plugin.market.map { market ->
                    (child.plugin as? CopyTradingAccess)?.copyReadiness ?: CopyReadiness(market.connected && market.tradingReady)
                }.distinctUntilChanged(),
                main.plugin.market.map { main.plugin.copyReady(main.key.account) }.distinctUntilChanged()) { snapshot, _, _, _ -> snapshot }
                .collect { snapshot ->
                    if (snapshot.holdingsComplete && snapshot.accountId == child.key.account)
                        exits.observe(snapshot, subscribed)
                }
        }
        // Once a route has stopped, its worker no longer inspects new trades.
        // Remember known exits and fills so an outside entry still pauses this follower.
        val stoppedBooks = mutableMapOf<String, CopyFrame>()
        launch {
            child.session.state.collect { snapshot ->
                rememberConnected(child, snapshot)
                tightenRms(child.key)
                val changed = stoppedBooks.any { (symbol, before) ->
                    snapshot.orders.any { order -> order.request.symbol == symbol && !order.isProtection &&
                        before.orders.none { it.id == order.id } } ||
                        before.hasNewExposure(snapshot, symbol)
                }
                if (changed)
                    interrupt(g.id, child.key, "检测到外部交易")
            }
        }
        val notes = mutableMapOf<String, String>()
        fun show(symbol: String, note: String) {
            notes[symbol] = note
            status(child.key, notes.entries.sortedByDescending { it.value.startsWith("暂停") }
                .joinToString(" / ") { (code, message) ->
                    if (message.startsWith("暂停 · ")) "暂停 · $code · ${message.removePrefix("暂停 · ")}"
                    else "$code · $message"
                })
        }
        val scopeJob = currentCoroutineContext().job
        val installed = mutableMapOf<CopyRouteKey, RouteControl>()
        val starters = mutableMapOf<String, () -> Unit>()
        for ((src, dst) in pairs) {
            val symbol = src.spec.symbol
            val key = CopyRouteKey(child.key, dst.spec.symbol)
            var worker: Job? = null
            fun startWorker(baseline: CopyFrame, initial: CopyFrame) {
                worker?.cancel()
                stoppedBooks.remove(key.symbol)
                worker = launch {
                    try {
                        follow(g, main, child, rule.copy(symbol = dst.spec.symbol), src, dst, baseline, initial, key,
                            { frame -> stoppedBooks[key.symbol] = frame }) {
                            show(symbol, it)
                        }
                    } catch (e: Exception) {
                        if (!isActive) throw e
                        if (main.current() && child.current()) held.remove(key)
                        runCatching { dst.frame() }.getOrNull()?.let { stoppedBooks[key.symbol] = it }
                        val note = failed(g, child.key, e, symbol)
                        routeState(key, CopyRouteMode.STOPPED, note)
                        show(symbol, note)
                    } finally {
                        if (worker === currentCoroutineContext().job) mutable.update {
                            it.copy(busyRoutes = it.busyRoutes - key, waitingRoutes = it.waitingRoutes - key)
                        }
                    }
                }
            }
            val control = RouteControl(g.id, {
                src.plugin.copyHasQuote(src.spec.symbol) && dst.plugin.copyHasQuote(dst.spec.symbol)
            }) {
                require(scopeJob.isActive && src.current() && dst.current() && compatible(child)) { "通道或交易风控已变化" }
                main.admit(true)
                child.admit(false)
                val baseline = src.frame()
                val initial = dst.frame()
                require(initial.clean()) { "跟随合约仍有持仓、挂单或保护单" }
                require(exitBook.reconcile(key, initial) &&
                    exitBook.reconcile(CopyRouteKey(main.key, src.spec.symbol), baseline)) {
                    "该合约上次平仓结果待核对，未恢复复制"
                }
                val waitForFlat = baseline.position != null
                require(if (waitForFlat) baseline.orders.none { it.role == OrderRole.UNRESOLVED }
                    else copyExposure(false, baseline.orders).leaderReady) { "主账户委托归属待核对" }
                // The binding uses the broker's exact symbol. A second spelling of the
                // same delivery must not turn a held/working contract into a false flat.
                for (side in listOf(src, dst)) {
                    val snapshot = side.session.state.value
                    fun alias(code: String) = code != side.spec.symbol && copyDelivery(code) == copyDelivery(side.spec.symbol)
                    require(snapshot.positions.none { alias(it.symbol) } && snapshot.orders.none { alias(it.request.symbol) }) {
                        "同月合约标识已变化，请重新核对"
                    }
                    require(!policy.reservations.hasUnsettled(side.key, side.session.state.value, side.spec.symbol)) {
                        "该合约仍有在途委托，请先核对"
                    }
                    require(side.plugin.market.value.quotes[side.spec.symbol] != null) { "请等待 ${side.spec.symbol} 报价" }
                }
                require(src.frame() == baseline && dst.frame() == initial) { "仓位或委托已变化，请重新核对" }
                val note = if (waitForFlat) "等待主账户平仓后新开仓" else "等待新成交"
                record("${g.name} · ${child.key.account} · ${key.symbol} 已单独恢复，$note", required = true)
                routeState(key, CopyRouteMode.READY)
                show(symbol, note)
                starters.remove(symbol)
                startWorker(baseline, initial)
                waitForFlat
            }
            controls[key] = control
            installed[key] = control
            routeState(key, CopyRouteMode.READY)
            starters[symbol] = { startWorker(main.initial(symbol), child.initial(dst.spec.symbol)) }
        }
        try {
            while (isActive) {
                if (child.key in policy.stopped) {
                    delay(50)
                    continue
                }
                check(main.current() && child.current()) { "账户离线或已更换" }
                check(compatible(child)) { "跟随账户金额保护发生变化" }
                val snapshot = main.session.state.value
                main.observe(snapshot)
                val follower = child.session.state.value
                if (snapshot.holdingsComplete && main.plugin.copyReady(main.key.account) && starters.isNotEmpty()) {
                    for ((src, dst) in pairs) {
                        val code = src.spec.symbol
                        if (code in starters && (main.newActivity(snapshot, code) ||
                                child.newActivity(follower, dst.spec.symbol))) starters.remove(code)?.invoke()
                    }
                }
                withTimeoutOrNull(250) {
                    combine(main.session.state, child.session.state) { m, f -> m !== snapshot || f !== follower }.first { it }
                }
            }
        } finally {
            for ((key, control) in installed) if (controls[key] === control) controls.remove(key)
        }
    }

    private suspend fun follow(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower,
                               src: CopyEndpoint, dst: CopyEndpoint, baseline: CopyFrame, initial: CopyFrame,
                               key: CopyRouteKey, stoppedSnapshot: (CopyFrame) -> Unit, report: (String) -> Unit) {
        val symbol = src.spec.symbol
        val route = "${g.name} · ${main.key.account} $symbol → ${child.key.account} ${dst.spec.symbol}"
        val routeJob = currentCoroutineContext().job
        routeJob.ensureActive()
        var beforeGrowth = 0L
        var beforeFills = emptyList<Execution>()
        var sample: CopyReceipt? = null
        fun channel(side: Participant) = when (side.plugin.descriptor.environment) {
            BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.LIVE -> "TDV"
            else -> "Rithmic"
        }
        val path = "${channel(main)} → ${channel(child)}"
        fun audit(detail: String, kind: CopyEventKind, master: String? = null, fill: CopyReceipt? = null,
                  action: CopyOperation? = fill?.action, sources: List<String> = fill?.sources.orEmpty(),
                  reason: CopySkip? = null) {
            val text = "$route · $detail"
            record(text, event = CopyEvent(System.currentTimeMillis(), text, kind, g.id, child.key,
                dst.spec.symbol, fill, master ?: fill?.masterFill, leader = main.key, channel = path,
                action = action, sources = sources, reason = reason))
        }
        val link = CopyLink(src, dst, CopyPlan(src.spec, dst.spec, rule), baseline, initial,
            {
                routeJob.isActive && g.id in state.value.active && child.key !in policy.stopped &&
                    compatible(child)
            }, { note ->
                report(if (child.key in policy.manageOnly) "仅管理持仓 · 请核对后重启复制组" else note)
            }, { note ->
                val fill = sample
                sample = null
                val kind = when {
                    fill != null -> CopyEventKind.FILL
                    "暂停" in note || "未确认" in note || "仅管理" in note || "核对中" in note -> CopyEventKind.REVIEW
                    else -> CopyEventKind.INFO
                }
                audit(note, kind, fill = fill)
            },
            maxDelayMs = g.maxDelayMs, maxDriftTicks = g.maxDriftTicks,
            onReceipt = { sample = it },
            onMiss = { sources, action, reason ->
                audit("未复制 · $reason", CopyEventKind.SKIP, sources.firstOrNull(), action = action,
                    sources = sources, reason = copySkip(reason))
            },
            onIntent = { request, action, growth ->
                held.remove(key)
                trace(g, key, request, action, growth)
            },
            busyChanged = { busy -> mutable.update {
                it.copy(busyRoutes = if (busy) it.busyRoutes + key else it.busyRoutes - key)
            } },
            guardGrowth = { order ->
                policy.refusal(g, rule, main.session.state.value, child.session.state.value, order)
            },
            submitted = { id, order -> policy.reservations.submitted(child.key, id, order, beforeGrowth, beforeFills) },
            rejected = { reason -> rejection(child.key, reason, dst.spec.symbol) },
            firstSeen = { id -> main.firstSeen[id] },
            settledOrder = { id -> policy.reservations.settled(child.key, id) },
            interference = { reason -> interrupt(g.id, child.key, reason) },
            protectedExit = { reason ->
                routeState(key, CopyRouteMode.STOPPED, reason)
                report("暂停 · $reason")
            },
            onlyManage = { reason -> routeState(key, CopyRouteMode.MANAGE, reason) },
            preflightGrowth = { if (dst.live) refreshBeforeEntry(g, child.key) },
            stillRestricted = { child.key in policy.manageOnly || main.key in policy.manageOnly },
            reconciledFlat = {
                if (child.key in policy.manageOnly) routeState(key, CopyRouteMode.MANAGE, "账户仍受限，请核对后重启复制组")
                else routeState(key, CopyRouteMode.READY)
            },
            stoppedSnapshot = stoppedSnapshot,
            requireStop = g.requireStop,
            skipOpenCycle = baseline.position != null,
            confirmedTerminal = { orderId, filled ->
                dst.plugin.copyTerminal(child.key, dst.spec.symbol, orderId) == filled
            })
        // initial is the reviewed empty baseline. An outside fill may itself be
        // the first activity that woke this route. Reconcile it against that baseline.
        bind(src, dst)
        if (main.key !in policy.manageOnly)
            status(main.key, "自动 · ${state.value.bound[main.key].orEmpty().joinToString()}")
        // A worker can start after the reviewed recovery action has published its result.
        // Matching is diagnostic and must not overwrite that confirmation.
        record("$route · 已匹配", notify = false)
        if (dst.plugin.market.value.quotes[dst.spec.symbol] == null &&
            dst.session.state.value.positions.none { it.symbol == dst.spec.symbol }) {
            report("等待 ${dst.spec.symbol} 报价")
            waitForCopy("跟随合约缺少报价") {
                dst.plugin.market.value.quotes[dst.spec.symbol] != null ||
                    dst.session.state.value.positions.any { it.symbol == dst.spec.symbol }
            }
        }
        while (currentCoroutineContext().isActive) {
            check(compatible(child)) { "账户保护设置已变更" }
            val leader = src.session.state.value
            val follower = dst.session.state.value
            main.observe(leader)
            beforeGrowth = follower.positions.singleOrNull { it.symbol == dst.spec.symbol }?.net ?: 0L
            beforeFills = follower.executions.filter { it.symbol == dst.spec.symbol }
            link.step()
            routeJob.ensureActive()
            val proof = link.holding(held[key])
            if (proof == null) held.remove(key) else held[key] = proof
            if (link.waitingForNextEntry != (key in state.value.waitingRoutes)) mutable.update {
                it.copy(waitingRoutes = if (link.waitingForNextEntry) it.waitingRoutes + key else it.waitingRoutes - key)
            }
            if (state.value.routes[key]?.mode == CopyRouteMode.STOPPED) return
            // Coalesce snapshots, never enqueue a stream of predicted orders. The
            // timer only drives local readiness/settlement timeouts.
            withTimeoutOrNull(120) {
                combine(src.session.state, dst.session.state) { m, f -> m !== leader || f !== follower }.first { it }
            }
        }
    }

    private suspend fun stop(g: CopyGroup) {
        g.followers.forEach { forgetHolding(it.account) }
        val running = jobs.remove(g.id) ?: return
        val tasks = running.values.toList()
        running.clear()
        tasks.forEach { it.cancel() }
        // All commands check job cancellation again at the broker send fence.
        status(g.master, "已停止")
        updateQuotes()
        g.followers.forEach { status(it.account, "已暂停 · 请核对挂单") }
        publish("${g.name} 已暂停，未撤销券商委托")
    }

    fun pause(id: String) {
        pauses.merge(id, 1L, Long::plus)
        state.value.runningFollowers[id]?.let { policy.stopped.addAll(it) }
        scope.launch {
            val g = disk.groups.singleOrNull { it.id == id } ?: return@launch
            if (id !in jobs) {
                g.followers.forEach { forgetHolding(it.account) }
                return@launch
            }
            stop(g)
            if (channel != null) record("${g.name} 已暂停，未撤销券商委托")
        }
    }

    private fun CopyGroup.members(includeMaster: Boolean, includePaused: Boolean = false) =
        followers.filter { includePaused || !it.paused }.map { it.account } + if (includeMaster) listOf(master) else emptyList()

    /** A click can re-arm only the affected contracts of running followers. A paused
     * account/group, a healthy sibling, and any new failure after the click are left alone. */
    fun checkGroup(id: String, shown: CopyView = state.value): Job {
        val epoch = pauses[id] ?: 0L
        return runAction(false) {
            val g = group(id)
            require(g in shown.groups) { "复制组已变化，请重新核对" }
            g.validate(disk.groups)
            val running = shown.runningFollowers[id].orEmpty()
            val results = mutableListOf<String>()
            for (member in g.members()) {
                reconcile(member)
                val current = localSnapshot(member) ?: continue
                for (pending in policy.reservations.uncertain(member, current))
                    results += "${member.account} $pending 在途未确认，保留额度，请核对券商终态，勿重复下单"
            }
            for (follower in g.followers) {
                val key = follower.account
                val snapshot = book(key, setup(g))
                val affected = shown.routes.filter { (route, state) ->
                    route.account == key && key in running && !follower.paused && state.mode != CopyRouteMode.READY
                }
                if (affected.isEmpty() || !snapshot.complete) {
                    val summary = if (id !in shown.active) snapshot.details() else snapshot.summary()
                    val paused = if (follower.paused || id !in shown.active) " · 保持暂停" else ""
                    results += "${key.account} $summary$paused"
                    continue
                }
                for (route in affected.keys) {
                    val delivery = copyDelivery(route.symbol)
                    val row = snapshot.rows.firstOrNull { it.symbol == route.symbol || delivery != null && copyDelivery(it.symbol) == delivery }
                    val result = if (row != null) {
                        when {
                            row.unresolved -> "委托或仓位未确认"
                            row.net != 0L -> "仍有持仓，未恢复"
                            else -> "空仓，仍有挂单或保护单，未恢复"
                        }
                    } else try {
                        val waiting = recoverRoute(g, route, shown, epoch)
                        if (waiting) "空仓已恢复，等待主账户下一轮开仓" else "空仓已恢复"
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { "未恢复 · ${e.message ?: "请重新核对"}" }
                    results += "${key.account} ${route.symbol} $result"
                }
            }
            publish(results.joinToString(" / "))
        }
    }

    fun flatten(id: String, includeMaster: Boolean, confirmed: Map<CopyAccount, Set<String>>? = null,
                approved: Map<CopyAccount, CopyBook>? = null, includePaused: Boolean = false) {
        val shown = state.value
        reviewed(id) {
            val g = group(id)
            require(g == shown.groups.singleOrNull { it.id == id }) { "复制组有变动，请重新确认" }
            g.validate(disk.groups)
            val setup = requireNotNull(setup(g)) { "没有已核对的复制合约，请到交易通道核对" }
            require(setup == shown.trialSetups[id]) { "复制范围已变化" }
            require(!includePaused || approved != null && confirmed != null) { "请先逐一核对已暂停账户" }
            val members = g.members(includeMaster, includePaused)
            val live = state.value.copy(books = books())
            require(approved == null || members.all { approved[it] == live.books[it] }) {
                "持仓或挂单已变化，请重新核对后确认"
            }
            val reviewed = members.associateWith { key -> live.reviewSymbols(key).filter(setup::allows).toSet() }
            require(confirmed == null || members.all { reviewed[it] == confirmed[it].orEmpty() }) {
                "持仓或挂单范围已变化，请重新核对后确认"
            }
            val targets = reviewed.flatMap { (key, symbols) -> symbols.map { key to it } }
            require(targets.isNotEmpty()) { "范围内无可处理合约，请核对持仓" }
            // Followers-only is an explicit exit from copying. For a group close,
            // leave discovery, subscriptions and ledgers attached to the leader.
            if (!includeMaster) stop(g)
            flattenReviewed(g, targets, members, setup, live.books)
        }
    }

    private suspend fun closeLeader(e: CopyEndpoint, row: CopyExposureRow?) {
        if (row == null || row.net == 0L) return // an entry order is not a position
        e.awaitReady(exit = true)
        val before = e.queue.withLock(CopyPriority.CLOSE) {
            withContext(CopyOrderOrigin) {
                val frame = e.frame()
                check(e.exitReady(frame)) { "交易连接已变化" }
                check(frame.orders.none { it.role == OrderRole.UNRESOLVED }) { "挂单归属不明" }
                val p = requireNotNull(frame.position) { "主账户持仓已变化" }
                check(frame.net == row.net && p.id == row.positionId && p.version == row.positionVersion &&
                    frame.orders.associate { it.id to it.version } == row.orderVersions) { "主账户持仓或挂单已变化，未追加操作" }
                val receipt = exitBook.close(e.key, e.session, requestId(), p)
                // An accepted close can carry an uncertain cleanup result when a
                // retained entry filled. Verify it below without issuing another command.
                if (!receipt.accepted || receipt.outcome != CommandOutcome.UNKNOWN || frame.entries.isEmpty())
                    receipt.requireCopyAccepted()
                frame
            }
        }
        // Release this account's writer while waiting. The feed may coalesce a close
        // and a subsequent fill of a retained entry into a single snapshot.
        val seen = before.fills.mapTo(hashSetOf()) { it.id }
        waitForCopy("主账户平仓") {
            val after = e.frame()
            e.exitReady(before) && exitBook.confirmLeaderExit(CopyRouteKey(e.key, e.spec.symbol), before, after)
        }
        val after = e.frame()
        check(before.entries.all { entry -> after.entries.any { it.id == entry.id } ||
            after.fills.any { it.orderId == entry.id && it.id !in seen } }) {
            "主账户入场挂单状态变化，请核对通道，未自动重挂"
        }
    }

    private suspend fun flattenReviewed(g: CopyGroup, targets: List<Pair<CopyAccount, String>>,
                                        members: List<CopyAccount>, setup: CopyTrialSetup,
                                        reviewedBooks: Map<CopyAccount, CopyBook>) {
        val active = jobs[g.id]?.keys?.toSet().orEmpty()
        // One writer per follower. A live CopyLink reconciles its own partial fills,
        // protection and exits. A second close could reverse the next trade.
        val managed = targets.filter { (key, symbol) ->
            key in active && state.value.routes[CopyRouteKey(key, symbol)]?.mode != CopyRouteMode.STOPPED
        }.toSet()
        val manual = targets.filter { it.first != g.master && it !in managed }
        val leader = targets.filter { it.first == g.master }
        suspend fun process(batch: List<Pair<CopyAccount, String>>, cancel: Boolean) = supervisorScope {
            batch.map { (key, symbol) ->
                async {
                    val outcome = try {
                        val e = endpoint(key, symbol)
                        val row = reviewedBooks[key]?.rows?.singleOrNull { it.symbol == symbol }
                        if (key == g.master) closeLeader(e, row)
                        else withContext(CopyOrderOrigin) {
                            e.awaitReady(exit = true)
                            val before = e.frame()
                            check(before.orders.none { it.role == OrderRole.UNRESOLVED }) { "挂单归属不明" }
                            if (cancel) for (entry in before.entries) {
                                check(row?.orderVersions?.get(entry.id) == entry.version) { "跟随挂单已变化" }
                                e.queue.withLock(CopyPriority.CANCEL) {
                                    check(e.ready) { "交易连接已变化" }
                                    val current = e.frame().entries.singleOrNull { it.id == entry.id } ?: return@withLock
                                    check(current == entry) { "跟随挂单已变化" }
                                    (e.session as GuardedAccountSession).cancelReviewedOrder(requestId(), entry).requireCopyAccepted()
                                }
                                waitForCopy("撤单") { e.frame().entries.none { it.id == entry.id } }
                            }
                            if (!cancel) {
                                e.queue.withLock(CopyPriority.CLOSE) {
                                    val current = e.frame()
                                    check(e.exitReady(current)) { "交易连接已变化" }
                                    check(current.entries.isEmpty() && current.orders.none { it.role == OrderRole.UNRESOLVED }) {
                                        "有新挂单，请核对"
                                    }
                                    current.position?.let {
                                        check(row != null && it.id == row.positionId && it.version == row.positionVersion &&
                                            it.net == row.net) { "跟随持仓已变化，请重新确认" }
                                        exitBook.close(e.key, e.session, requestId(), it).requireCopyAccepted()
                                    }
                                }
                                waitForCopy("平仓或保护单撤销") {
                                    val after = e.frame()
                                    after.clean() && e.exitReady(before) && exitBook.reconcile(CopyRouteKey(key, symbol), after)
                                }
                            } else check(e.frame().entries.isEmpty()) { "有新挂单，请核对" }
                        }
                        if (cancel) "已核对入场挂单" else "已核对空仓"
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        "未确认 · ${e.message}"
                    }
                    Triple(key, symbol, outcome)
                }
            }.awaitAll()
        }
        val results = supervisorScope {
            val main = async { process(leader, cancel = false) }
            val failedCancels = process(manual, cancel = true).filter { it.third.startsWith("未确认") }
            val skip = failedCancels.map { it.first to it.second }.toSet()
            val closed = process(manual.filterNot { it in skip }, cancel = false)
            val leaderResults = main.await()
            if (managed.isNotEmpty()) {
                // Do not hold a login queue while waiting for the linked workers.
                // This is an observation only. A subsequent leader fill belongs to
                // a new cycle, so never use this timeout as permission to retry.
                withTimeoutOrNull(10000) {
                    while (managed.any { (key, symbol) ->
                        val source = book(g.master, setup).rows.firstOrNull { copyDelivery(it.symbol) == copyDelivery(symbol) }
                        key in jobs[g.id].orEmpty() && (source?.net ?: 0L) == 0L &&
                            book(key, setup).rows.any { it.symbol == symbol }
                    }) delay(50)
                }
            }
            leaderResults + failedCancels + closed
        }
        // A late fill or an order on the other expiry leg can arrive during cancellation.
        // Review every selected account again, including those without a discovered worker.
        val summary = members.map { key ->
            reconcile(key)
            val latest = book(key, setup)
            val failed = results.filter { it.first == key && it.third.startsWith("未确认") }
            val snapshot = runCatching { plugin(key)?.openSession(key.account)?.state?.value }.getOrNull()
            val pending = snapshot != null && policy.reservations.outstanding(key, snapshot) > 0L
            // Working leader entries and their dormant brackets are intentional.
            val remaining = if (key == g.master && snapshot != null) {
                val scoped = snapshot.orders.filter { setup.allows(it.request.symbol) }
                latest.rows.any { it.inScope && it.net != 0L } ||
                    scoped.any { it.role == OrderRole.UNRESOLVED || it.isProtection &&
                        scoped.none { entry -> entry.role == OrderRole.ENTRY && entry.request.symbol == it.request.symbol &&
                            it.positionId == null && it.id in listOf(entry.stopLossOrderId, entry.takeProfitOrderId) } }
            } else latest.rows.any { it.inScope }
            val unresolved = !latest.complete || failed.isNotEmpty() || pending || remaining
            val parts = buildList {
                add(if (unresolved) "未确认，请人工核对" else "已确认复制范围内的持仓为零")
                addAll(failed.map { "${it.second} · ${it.third}" })
                if (pending) add("仍有在途委托")
                if (!latest.complete || latest.rows.isNotEmpty()) add(latest.details())
            }
            val message = parts.joinToString(" / ")
            // A successful check is a point-in-time result, not a permanent
            // account status. Keep route alerts visible during subsequent fills.
            if (unresolved || g.id !in jobs) status(key, message)
            "${key.account} $message"
        }
        val mode = if (g.id in jobs) "继续复制" else "复制未运行"
        record("${g.name} · 整组核对 · $mode · ${summary.joinToString(" / ")}")
    }

    // Cancel exactly once. Join producers and the periodic writer before the last
    // flush, then release the file lock. Repeated disposal shares the same job.
    private val shutdown: Job by lazy {
        scope.cancel()
        if (runtime.accountRisk.copyPolicy.compareAndSet(policy, null)) runtime.accountRisk.copyBindingChanged()
        CoroutineScope(Dispatchers.IO).launch {
            scope.coroutineContext.job.join()
            val owner = channel ?: return@launch
            try {
                journal.sync(true, disk.logs, disk.preferences.eventLimit)
            } catch (_: Exception) {
                // Retry the same dirty pages once, including a transient file replacement failure.
                try { journal.sync(true, disk.logs, disk.preferences.eventLimit) }
                catch (_: Exception) { mutable.update { it.copy(archiveError = true) } }
            } finally {
                runCatching { owner.close() }
            }
        }
    }

    fun closeAsync(): Job = shutdown

    /** Non-UI owners can safely reopen the same store as soon as close returns. */
    override fun close() {
        val done = closeAsync()
        if (!done.isCompleted) runBlocking { done.join() }
    }
}
