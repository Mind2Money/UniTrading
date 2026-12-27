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
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Serializable
private data class SavedRatio(val key: CopyAccount, val ratio: Int)

@Serializable
private data class SavedTrial(val symbol: String, val contract: String, val ratios: List<SavedRatio>) {
    fun setup(g: CopyGroup) = CopyTrialSetup(symbol, ratios.filter { it.key in g.members() }.associate { it.key to it.ratio }, contract)
}

@Serializable
private data class CopyFile(
    val groups: List<CopyGroup> = emptyList(),
    val logs: List<String> = emptyList(),
    val limits: List<StoredCopyLimit> = emptyList(),
    val trials: Map<String, SavedTrial> = emptyMap(),
)

/** Owns all groups in the primary desktop window. No subscriptions or active orders are restored. */
internal class CopyController(
    private val runtime: TradingRuntime,
    private val store: SnapshotStore,
    private val lockPath: Path = Path.of(System.getProperty("user.home"), ".unitrading-local-copy.lock")
) {
    // Accessed only on the controller dispatcher. Each follower owns its own discovery,
    // connection monitors and all contract workers, so siblings never need to restart.
    private val jobs = mutableMapOf<String, MutableMap<CopyAccount, Job>>()
    private val queues = mutableMapOf<String, Mutex>()
    private val searches = mutableMapOf<String, Mutex>()
    private val actions = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val mutable = MutableStateFlow(CopyView())
    val state = mutable.asStateFlow()
    private var disk = CopyFile()
    private var loaded = false
    private var channel: FileChannel? = null
    private val storageKey = "desktop-copy-v1"
    private val clock = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")

    private val policy = DesktopCopyPolicy(runtime.registry, state, ::interrupt, ::rejection)
    private val trialRequests = ConcurrentHashMap.newKeySet<CopyAccount>()
    private val pauses = ConcurrentHashMap<String, Long>()
    private val rmsRevision = mutableMapOf<CopyAccount, Pair<BrokerPlugin, String?>>()
    private val capacityDenial = Regex("Max(OrderQty|TotalPos|Pos)Limit|NotEnoughLiquidity|LiquidationOnly|limit|capacity|margin|额度|上限|保证金|购买力|最大持仓", RegexOption.IGNORE_CASE)

    init {
        // Restore bindings before another desktop window can submit its first command.
        try {
            disk = store.read(storageKey)?.let { Json.decodeFromString(CopyFile.serializer(), it) } ?: CopyFile()
            require(disk.groups.distinctBy { it.id }.size == disk.groups.size)
            disk.groups.forEach { it.validateStored(disk.groups) }
            require(disk.limits.distinctBy { Triple(it.key, it.environment, it.contract) }.size == disk.limits.size)
            loaded = true
            publish(if (disk.groups.isEmpty()) "" else "启动后默认暂停。请先核对券商挂单和仓位。")
        } catch (_: Exception) {
            loaded = false
            disk = CopyFile()
            publish("本机跟单配置读取失败，已禁止启动和覆盖")
        }
        runtime.accountRisk.copyPolicy.value = policy
        runtime.accountRisk.copyBindingChanged()
        scope.coroutineContext.job.invokeOnCompletion { channel?.close() }
        scope.launch {
            while (isActive) {
                val choices = runtime.registry.plugins.filter { it.supported() }.flatMap { broker ->
                    broker.accounts.filterNot { it.readOnly }.map { choice(broker, it) }
                }
                val cached = capacities()
                val refreshed = summaries(cached)
                val before = state.value.limits
                mutable.update { it.copy(accounts = choices, capacities = cached, limits = refreshed, trialContracts = contracts()) }
                if (before != refreshed) runtime.accountRisk.copyBindingChanged()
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
            error("本机另一个窗口已占用跟单，请关闭该窗口后重试")
        }
        // A different process may have saved while this window was idle.
        val latest = try {
            val file = store.read(storageKey)?.let { Json.decodeFromString(CopyFile.serializer(), it) } ?: CopyFile()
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

    private fun contracts() = disk.groups.map { it.master.broker }.distinct().associateWith { id ->
        runtime.registry.plugins.singleOrNull { it.descriptor.id == id && it.supported() }
            ?.instruments.orEmpty().filter { it.copyEligible() }
    }

    private fun setup(g: CopyGroup) = disk.trials[g.id]?.setup(g)
    private fun membership(key: CopyAccount) = disk.groups.singleOrNull { key in it.members() }
    private fun capacities() = disk.groups.flatMap { it.members() }.mapNotNull { key ->
        saved(key)?.value?.takeIf { it.max in 0..COPY_QTY_CEILING }?.let { key to it }
    }.toMap()

    private fun summaries(cache: Map<CopyAccount, CopyCapacity>) = disk.groups.mapNotNull { g ->
        val setup = setup(g) ?: return@mapNotNull null
        val snapshot = runCatching { plugin(g.master)?.openSession(g.master.account)?.state?.value }.getOrNull()
        val limit = g.limit(cache, setup, snapshot, policy.reservations) ?: return@mapNotNull null
        g.id to if (g.master in policy.manageOnly) limit.copy(
            remaining = 0, miniRemaining = 0, microRemaining = 0) else limit
    }.toMap()

    private fun publish(message: String) {
        val cached = capacities()
        val refreshed = summaries(cached)
        val before = state.value
        mutable.update {
            it.copy(groups = disk.groups, logs = disk.logs, message = message, active = jobs.keys.toSet(),
                capacities = cached, limits = refreshed, runningFollowers = jobs.mapValues { (_, running) -> running.keys.toSet() },
                trialContracts = contracts(), trialSetups = disk.groups.mapNotNull { g -> setup(g)?.let { g.id to it } }.toMap(),
                startedGroups = it.startedGroups + jobs.keys)
        }
        if (before.limits != refreshed || before.active != state.value.active) runtime.accountRisk.copyBindingChanged()
    }

    private fun record(text: String, groups: List<CopyGroup> = disk.groups, limits: List<StoredCopyLimit> = disk.limits,
                       required: Boolean = false, trials: Map<String, SavedTrial> = disk.trials) {
        val next = CopyFile(groups, (listOf("${LocalDateTime.now().format(clock)}  $text") + disk.logs).take(250), limits,
            trials.filterKeys { id -> groups.any { it.id == id } })
        try {
            store.write(storageKey, Json.encodeToString(CopyFile.serializer(), next))
        } catch (_: Exception) {
            // Never let a diagnostic write failure interrupt a verified reduction or stop edit.
            if (required) error("跟单配置保存失败，请检查本地存储")
            disk = next
            publish("$text · 跟单记录写入失败，请核对")
            return
        }
        disk = next
        publish(text)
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
                        if (lock) record("操作未完成 · ${e.message ?: "请核对账户"}")
                        else throw e
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { publish(e.message ?: "操作失败，请核对账户") }
            }
        }

    private fun group(id: String) = requireNotNull(disk.groups.singleOrNull { it.id == id }) { "请选择已保存的跟单组" }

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
            rule.brackets.enabled -> "金额保护与跟单冲突"
            else -> session?.let { risk.restriction(broker, it) } ?: buildList {
                rule.orderLimits.maxLots?.let { add("上限 ${it / 100.0} 张") }
                if (rule.orderLimits.blockedSymbols.isNotEmpty()) add("品种限制")
                if (rule.limits != null) add("日盈亏")
                rule.cooldown?.let { add("冷静 ${it.minutes} 分钟") }
            }.joinToString(" · ").ifBlank { "未开启" }
        }
        return CopyChoice(CopyAccount(id, a.id), "$login · $alias (${a.id})", broker.descriptor.environment.live,
            market.tradingReady && snapshot != null && snapshot.holdingsComplete && a.currency == "USD",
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
            require(current() && plugin.market.value.tradingReady && session.state.value.holdingsComplete) {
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

        fun foreign(snapshot: AccountSnapshot, bound: Set<String>): Boolean =
            snapshot.positions.any { it.symbol !in bound } ||
                snapshot.orders.any { it.request.symbol !in bound } ||
                snapshot.executions.any { it.id !in history && it.symbol !in bound }

        fun arm(leader: Boolean) {
            admit(leader)
            // Re-read the broker flow at confirmation. The panel can be one refresh behind.
            val now = session.state.value
            require(current() && now.accountId == key.account && plugin.market.value.tradingReady && now.holdingsComplete) {
                "${key.account} 交易或持仓数据未就绪"
            }
            val exposure = copyExposure(now.positions.isNotEmpty(), now.orders)
            if (leader) {
                require(exposure != CopyExposure.POSITION) { "主账户 ${key.account} 仍有持仓，请在全部合约空仓后重试" }
                require(exposure.leaderReady) { "主账户 ${key.account} 存在待核对的委托，请先核对券商回报" }
            } else require(exposure == CopyExposure.FLAT) { "跟随账户 ${key.account} 须全部合约空仓且无挂单" }
            baseline = now
            history = now.executions.mapTo(hashSetOf()) { it.id }
        }

        fun endpoint(symbol: String): CopyEndpoint {
            val spec = plugin.instruments.singleOrNull { it.symbol == symbol && it.copyEligible() }
                ?: error("通道缺少可交易到期合约 $symbol")
            return CopyEndpoint(plugin, session, spec, queues.getOrPut(key.broker) { Mutex() }) {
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

    private fun clearBindings(g: CopyGroup) {
        val keys = g.members(true).toSet()
        mutable.update { it.copy(bound = it.bound - keys, status = it.status - keys, startedGroups = it.startedGroups - g.id) }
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
            check(group.id !in jobs) { "请先暂停跟单" }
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
        check(id !in jobs) { "请先暂停跟单" }
        val previous = group(id)
        runtime.accountRisk.withCopyBinding {
            record("已移除 · ${previous.name}，券商委托保持不变", disk.groups.filterNot { it.id == id }, required = true)
        }
        clearBindings(previous)
    }

    private fun CopyGroup.targets(includeMaster: Boolean, view: CopyView = state.value): List<Pair<CopyAccount, String>> =
        members(includeMaster).flatMap { key -> view.bound[key].orEmpty().map { key to it } }

    private fun updateQuotes() {
        val demand = disk.groups.flatMap { g ->
            val running = jobs[g.id] ?: return@flatMap emptyList()
            g.targets(true).filter { (key, _) -> key == g.master || key in running }
        }.groupBy({ it.first.broker }, { it.second }).mapValues { it.value.toSet() }
        runtime.alerts.setCopyDemand(demand)
    }

    private fun reviewed(id: String, block: suspend () -> Unit) {
        val shown = state.value.groups.singleOrNull { it.id == id }
        runAction {
            require(shown != null && group(id) == shown) { "跟单组已变化，请重新确认" }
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

    private fun prepareChild(main: Participant, rule: CopyFollower): Participant {
        val child = Participant(rule.account)
        child.arm(leader = false)
        require(main.plugin.descriptor.environment.live || !child.plugin.descriptor.environment.live) { "模拟账户不能带实盘" }
        require(compatible(child)) { "${rule.account.account} 的交易风控与跟单冲突" }
        return child
    }

    private fun saved(key: CopyAccount): StoredCopyLimit? {
        val trial = membership(key)?.let { disk.trials[it.id] } ?: return null
        if (trial.contract.isEmpty() || trial.contract != copyDelivery(trial.symbol)) return null
        val current = plugin(key)
        return disk.limits.singleOrNull { it.key == key && it.contract == trial.contract &&
            (current == null || current.descriptor.environment == it.environment) && it.value.checkedAt > 0 }
    }

    private fun cache(limit: StoredCopyLimit, message: String, required: Boolean = true) {
        val remaining = disk.limits.filterNot {
            it.key == limit.key && it.environment == limit.environment && it.contract == limit.contract
        }
        record("${limit.key.account} · $message", limits = remaining + limit, required = required)
    }

    private fun rejection(key: CopyAccount, reason: String) {
        val invalid = capacityDenial.containsMatchIn(reason)
        if (invalid || "不明" in reason || "未返回" in reason) policy.manageOnly.add(key)
        scope.launch {
            val old = saved(key)
            if (key in policy.manageOnly) status(key, "仅管理持仓 · ${reason.take(100)}")
            if (invalid && old != null) cache(old.copy(value = old.value.copy(valid = false)),
                "额度待核对 · ${reason.take(100)}", required = false)
            else record("${key.account} · 指令未通过 · ${reason.take(100)}")
        }
    }

    private fun editable(key: CopyAccount): Participant {
        val group = requireNotNull(disk.groups.singleOrNull { key in it.members() }) { "账户已移除" }
        require(group.id !in jobs) { "请先暂停跟单组" }
        return Participant(key).also { it.admit(group.master == key) }
    }

    private fun reviewedSetup(key: CopyAccount, view: CopyView): CopyTrialSetup {
        val group = requireNotNull(membership(key)) { "账户已移除" }
        val setup = requireNotNull(setup(group)) { "请先在启动时选择试算合约" }
        require(view.groups.singleOrNull { it.id == group.id } == group && view.trialSetups[group.id] == setup &&
            setup.contract == copyDelivery(setup.symbol) && setup.ratios[key] in 1..100) { "请重新核对跟单组及试算合约" }
        return setup
    }

    private suspend fun trialSpec(p: Participant, setup: CopyTrialSetup): Instrument {
        val g = requireNotNull(membership(p.key))
        val source = Participant(g.master).endpoint(setup.symbol).spec
        val dest = if (p.key == g.master) source else p.match(source, COPY_AUTO).spec
        require(copyDelivery(dest.symbol) == setup.contract) { "试算合约月份不符" }
        CopyPlan(source, dest, CopyFollower(p.key, symbol = dest.symbol))
        return dest
    }

    private fun CopyCapacity.native(setup: CopyTrialSetup, key: CopyAccount): Int {
        val quota = quota(setup.symbol, setup.ratios.getValue(key)) ?: return 0
        return (quota.remaining(setup.symbol, 0) / 100).toInt()
    }

    fun confirmLimit(account: CopyAccount, max: Int) {
        val view = state.value
        runAction {
            require(max in 1..COPY_QTY_CEILING) { "请输入 1 至 $COPY_QTY_CEILING 张" }
            val participant = editable(account)
            val setup = reviewedSetup(account, view)
            val plugin = participant.plugin
            val spec = trialSpec(participant, setup)
            val ceiling = if (plugin is RithmicBroker) plugin.copyRms(account.account, spec, manual = true)?.native(setup, account)
                else saved(account)?.brokerMax
            require(ceiling == null || max <= ceiling) { "不能超过已知额度 $ceiling 张，请先重新试算" }
            cache(StoredCopyLimit(account, plugin.descriptor.environment, CopyCapacity(max, "自定义 · ${spec.symbol}",
                System.currentTimeMillis(), unit = if (isCopyMicro(spec.symbol)) "Micro" else "Mini"),
                ceiling, setup.contract), "已确认 ${spec.symbol} 本地上限 $max 张")
        }
    }

    private suspend fun trial(p: Participant, setup: CopyTrialSetup, spec: Instrument) {
        val key = p.key
        val old = saved(key)
        publish("${key.account} · 正在试算 ${spec.symbol} 账户额度")
        val result = try {
            probeCopyLimit(key, p.plugin, p.session, runtime.orderCapacity, old, spec, setup)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (old != null) cache(old.copy(value = old.value.copy(valid = false)), "额度待核对", required = false)
            error("${key.account} · ${e.message ?: "无法取得额度"}")
        }
        require(p.current() && p.endpoint(spec.symbol).spec == spec) { "账户或合约已变化，请重新核对" }
        cache(result, "${result.value.source} · 试算上限 ${result.value.max} ${result.value.unit}")
        require(result.value.valid) { "${key.account} 没有可用额度" }
    }

    fun recheck(account: CopyAccount) {
        if (!trialRequests.add(account)) return
        val before = state.value
        runAction {
            if (state.value.capacities[account] == before.capacities[account]) {
                val p = editable(account)
                val setup = reviewedSetup(account, before)
                trial(p, setup, trialSpec(p, setup))
            }
        }.invokeOnCompletion { trialRequests.remove(account) }
    }

    // Consume only the already-pushed RMS book. A lower product or account
    // allowance can tighten the cached pool. Never auto-raise a manual cap.
    private suspend fun tightenRms(key: CopyAccount, force: Boolean = false) {
        val broker = plugin(key) as? RithmicBroker ?: return
        val previous = saved(key)?.takeIf { it.value.valid } ?: return
        val setup = membership(key)?.let(::setup) ?: return
        val signal = broker to broker.openSession(key.account).state.value.orderCapacityRevision
        if (!force && rmsRevision[key] == signal) return
        rmsRevision[key] = signal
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
        val tightened = if (old.source.startsWith("RMS")) old.copy(max = minOf(old.max, next.max),
            productMax = listOfNotNull(old.productMax, next.productMax).minOrNull())
        else old.copy(max = minOf(old.max, next.native(setup, key)))
        if (tightened != old || previous.brokerMax == null) {
            cache(previous.copy(value = tightened, brokerMax = next.max),
                "RMS 已收紧至 ${tightened.native(setup, key)} 张", required = false)
        }
    }

    private suspend fun initialize(g: CopyGroup, epoch: Long, setup: CopyTrialSetup): List<CopyEndpoint> {
        val endpoints = mutableListOf<CopyEndpoint>()
        for (key in g.members()) {
            require((pauses[g.id] ?: 0L) == epoch) { "已取消启动" }
            val current = saved(key)?.takeIf { it.value.max in 0..COPY_QTY_CEILING }
            // A paused, offline member still constrains the group through its saved limit.
            if (current == null || plugin(key) != null) {
                val p = Participant(key)
                val spec = trialSpec(p, setup)
                endpoints += p.endpoint(spec.symbol)
                if (current == null) trial(p, setup, spec)
                else tightenRms(key, force = true)
            }
            require(saved(key)?.value?.valid == true) { "${key.account} 额度待核对，请重新试算或确认" }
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
        val smallest = copyTrialPeer(setup.symbol)?.takeIf(::isCopyMicro) ?: setup.symbol
        require(budgets.all { it.remaining(smallest, 0) > 0L }) { "倍数过高，整组不足一张" }
        require(!budgets.exceeded(snapshot)) { "主账户开仓挂单超过整组上限" }
    }

    fun start(id: String, request: CopyTrialSetup) {
        val setup = request.copy(ratios = request.ratios.toMap())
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
            val selected = main.endpoint(setup.symbol).spec
            require(setup.contract == copyDelivery(selected.symbol) &&
                CopyMatch(selected, COPY_AUTO).resolve(main.plugin.instruments) == selected) { "请重新选择到期合约" }
            checkOrders(main.session.state.value, setup)
            val trial = SavedTrial(setup.symbol, setup.contract, setup.ratios.map { (k, v) -> SavedRatio(k, v) })
            if (disk.trials[id] != trial) record("${g.name} · 试算合约 ${setup.symbol}", required = true,
                trials = disk.trials + (id to trial))
            val endpoints = initialize(g, epoch, setup)
            // A dry run may take seconds. Revalidate every endpoint and the
            // complete leader book immediately before activating the entry gate.
            runtime.accountRisk.withCopyBinding {
                require((pauses[id] ?: 0L) == epoch && group(id) == g) { "已取消启动" }
                require(endpoints.all { it.current() } && main.endpoint(setup.symbol).spec == selected) { "试算合约已变化" }
                checkMembers(g, g)
                children.forEach { it.second.arm(leader = false) }
                main.arm(leader = true)
                checkBudget(g, main)
                val action = if (id in state.value.startedGroups) "已恢复" else "已启动"
                val allowed = listOfNotNull(setup.symbol, copyTrialPeer(setup.symbol)).joinToString("、")
                record("${g.name} · ${action}成交跟单 · $allowed", required = true)
                clearBindings(g)
                policy.manageOnly.remove(g.master)
                policy.reservations.clear(g.master)
                status(g.master, "$allowed · 等待主账户交易")
                children.forEach { (rule, child) -> launchFollower(g, main, child, rule) }
                updateQuotes()
                publish("${g.name} · $action")
            }
        }
    }

    private fun launchFollower(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower) {
        val running = jobs.getOrPut(g.id) { mutableMapOf() }
        check(!rule.paused && child.key !in running)
        policy.stopped.remove(child.key)
        policy.manageOnly.remove(child.key)
        policy.reservations.clear(child.key)
        status(child.key, "等待主账户交易")
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val taskJob = currentCoroutineContext().job
            try {
                coroutineScope {
                    val worker = currentCoroutineContext().job
                    val monitors = listOf(main, child).map { account ->
                        launch {
                            account.plugin.market.first { !it.connected }
                            worker.cancel(CancellationException("连接中断"))
                        }
                    }
                    try {
                        discover(g, main, child, rule)
                    } finally { monitors.forEach { it.cancel() } }
                }
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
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
                }
            }
        }
        running[child.key] = task
        task.start()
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
                    publish(e.message ?: "请核对其他窗口中的跟单配置")
                    return@launch
                }
            }
            val running = jobs[id]
            running?.remove(key)?.cancel()
            if (running?.isEmpty() == true) {
                jobs.remove(id)
                status(g.master, "已停止")
            }
            val changed = g.copy(followers = g.followers.map { if (it.account == key) it.copy(paused = true) else it })
            val groups = disk.groups.map { if (it.id == id) changed else it }
            status(key, "暂停 · $reason，请自行核对持仓及保护")
            updateQuotes()
            record("${g.name} · ${key.account} · 暂停 · $reason，未撤单或平仓", groups)
        }
    }

    fun setFollowerPaused(id: String, account: CopyAccount, paused: Boolean, shown: CopyView = state.value) {
        val now = state.value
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
            if (old.paused == paused) return@runAction
            // A queued resume must never turn into a live start after a group change.
            require(if (paused) before?.master == g.master && old in before.followers
                else before == g && (id in shown.active) == (id in jobs)) { "跟单组已变化，请重新确认" }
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
                policy.stopped.add(account)
                task?.cancel()
                status(account, "已暂停 · 请核对挂单和持仓")
                updateQuotes()
                // Even if the disk is full, keep this account disabled for the current session.
                disk = disk.copy(groups = groups)
                record("$label · 已暂停跟单，未撤单或平仓", groups)
            } else {
                runtime.accountRisk.withCopyBinding {
                    require((pauses[id] ?: 0L) == epoch) { "已暂停，请重新确认" }
                    Participant(account).admit(leader = false)
                    if (id !in jobs) {
                        record("$label · 已恢复，整组手动启动后生效", groups, required = true)
                        policy.stopped.remove(account)
                        status(account, "等待启动")
                    } else {
                        val main = prepareLeader(next)
                        val child = prepareChild(main, rule)
                        main.arm(leader = true)
                        checkBudget(next, main)
                        record("$label · 已恢复跟单，仅跟随后续交易", groups, required = true)
                        mutable.update { it.copy(bound = it.bound - account) }
                        launchFollower(next, main, child, rule)
                        updateQuotes()
                        publish(state.value.message)
                    }
                }
            }
        }
    }

    private fun failed(g: CopyGroup, key: CopyAccount, e: Exception, symbol: String = ""): String {
        val note = "暂停 · ${e.message ?: "结果不明，请核对"}"
        status(key, note)
        val line = listOf(g.name, key.account, symbol, note).filter { it.isNotEmpty() }.joinToString(" · ")
        runCatching { record(line) }.onFailure { publish("$line · 日志写入失败") }
        return note
    }

    /** Arm once per dated contract, using the pre-trade execution history even after a slow lookup.
     * A rejected route stays suspended until manual review. Other contracts keep their own ledgers. */
    private suspend fun discover(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower) = coroutineScope {
        val setup = requireNotNull(setup(g))
        val discovered = mutableSetOf<String>()
        // Include fills received before the channel became ready or before a
        // contract lookup completed in the lag budget. Observe the account,
        // including products for which this group has never created a worker.
        launch {
            main.session.state.collect { snapshot ->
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
        launch {
            child.session.state.collect { snapshot ->
                tightenRms(child.key)
                if (child.foreign(snapshot, state.value.bound[child.key].orEmpty()))
                    interrupt(g.id, child.key, "检测到其他合约的外部交易")
            }
        }
        val reserved = mutableSetOf<String>()
        val notes = mutableMapOf<String, String>()
        fun show(symbol: String, note: String) {
            notes[symbol] = note
            status(child.key, notes.entries.sortedByDescending { it.value.startsWith("暂停") }
                .joinToString(" / ") { (code, message) ->
                    if (message.startsWith("暂停 · ")) "暂停 · $code · ${message.removePrefix("暂停 · ")}"
                    else "$code · $message"
                })
        }
        while (isActive) {
            if (child.key in policy.stopped) {
                delay(50)
                continue
            }
            check(main.current() && child.current()) { "账户离线或已更换" }
            check(compatible(child)) { "跟随账户金额保护发生变化" }
            val snapshot = main.session.state.value
            main.observe(snapshot)
            if (snapshot.holdingsComplete && main.plugin.market.value.tradingReady) {
                // Working entries never create a route. CopyLink also requires matching fills.
                for (position in snapshot.positions) {
                    val symbol = position.symbol
                    if (!setup.allows(symbol) || !discovered.add(symbol)) continue
                    launch {
                        try {
                            show(symbol, "匹配合约")
                            val src = main.endpoint(symbol)
                            val dst = child.match(src.spec, rule.symbol)
                            check(reserved.add(dst.spec.symbol)) { "多份主合约指向 ${dst.spec.symbol}，禁止合并净仓" }
                            follow(g, main, child, rule.copy(symbol = dst.spec.symbol), src, dst) {
                                show(symbol, it)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException && !isActive) throw e
                            show(symbol, failed(g, child.key, e, symbol))
                        }
                    }
                }
            }
            withTimeoutOrNull(250) { main.session.state.first { it !== snapshot } }
        }
    }

    private suspend fun follow(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower,
                               src: CopyEndpoint, dst: CopyEndpoint, report: (String) -> Unit) {
        val symbol = src.spec.symbol
        val route = "${g.name} · ${main.key.account} $symbol → ${child.key.account} ${dst.spec.symbol}"
        val baseline = main.initial(symbol)
        val initial = child.initial(dst.spec.symbol)
        val routeJob = currentCoroutineContext().job
        routeJob.ensureActive()
        var beforeGrowth = 0L
        val link = CopyLink(src, dst, CopyPlan(src.spec, dst.spec, rule), baseline, initial,
            {
                routeJob.isActive && g.id in state.value.active && child.key !in policy.stopped &&
                    !child.foreign(child.session.state.value, state.value.bound[child.key].orEmpty()) && compatible(child)
            }, report, { record("$route · $it") },
            guardGrowth = { order ->
                policy.refusal(g, rule, main.session.state.value, child.session.state.value, order)
            },
            submitted = { id, order -> policy.reservations.submitted(child.key, id, order, beforeGrowth) },
            rejected = { reason -> rejection(child.key, reason) },
            firstSeen = { id -> main.firstSeen[id] },
            settledOrder = { id -> policy.reservations.settled(child.key, id) },
            interference = { reason -> interrupt(g.id, child.key, reason) })
        val before = dst.frame()
        check(before.clean() && initial.fills.toHashSet().containsAll(before.fills)) { "跟随合约已出现其他交易" }
        bind(src, dst)
        if (main.key !in policy.manageOnly)
            status(main.key, "自动 · ${state.value.bound[main.key].orEmpty().joinToString()}")
        record("$route · 已匹配")
        if (dst.plugin.market.value.quotes[dst.spec.symbol] == null) {
            report("等待 ${dst.spec.symbol} 报价")
            waitForCopy("跟随合约缺少报价") { dst.plugin.market.value.quotes[dst.spec.symbol] != null }
        }
        while (currentCoroutineContext().isActive) {
            check(compatible(child)) { "账户保护设置已变更" }
            val leader = src.session.state.value
            val follower = dst.session.state.value
            main.observe(leader)
            beforeGrowth = follower.positions.singleOrNull { it.symbol == dst.spec.symbol }?.net ?: 0L
            link.step()
            // Coalesce snapshots, never enqueue a stream of predicted orders. The
            // timer only drives local readiness/settlement timeouts.
            withTimeoutOrNull(120) {
                combine(src.session.state, dst.session.state) { m, f -> m !== leader || f !== follower }.first { it }
            }
        }
    }

    private suspend fun stop(g: CopyGroup) {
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
            if (id !in jobs) return@launch
            val g = group(id)
            stop(g)
            if (channel != null) record("${g.name} 已暂停，未撤销券商委托")
        }
    }

    private fun CopyGroup.members(includeMaster: Boolean) =
        followers.map { it.account } + if (includeMaster) listOf(master) else emptyList()

    fun checkGroup(id: String) = runAction(false) {
        val g = group(id)
        g.validate(disk.groups)
        val targets = g.targets(true)
        if (targets.isEmpty()) {
            publish("尚未匹配合约，自动跟单只处理启动后的新交易")
            return@runAction
        }
        val rows = targets.map { (key, symbol) ->
            val line = runCatching {
                val s = endpoint(key, symbol).frame()
                "$symbol 净仓 ${s.net / 100} 张 · 挂单 ${s.entries.size} · 保护 ${s.orders.count { it.isProtection }}"
            }.getOrElse { it.message ?: "无法核对" }
            key to line
        }
        if (id !in jobs) rows.groupBy({ it.first }, { it.second }).forEach { (key, lines) ->
            status(key, lines.joinToString(" / "))
        }
        publish(rows.joinToString(" / ") { (key, line) -> "${key.account} $line" })
    }

    fun flatten(id: String, includeMaster: Boolean) {
        val shown = state.value
        reviewed(id) {
            val g = group(id)
            require(g == shown.groups.singleOrNull { it.id == id }) { "跟单组有变动，请重新确认" }
            g.validate(disk.groups)
            val targets = g.targets(includeMaster, shown)
            require(targets.isNotEmpty()) { "没有已匹配的跟单合约" }
            stop(g)
            require(targets == g.targets(includeMaster)) { "跟单合约有变动，已暂停，请重新确认" }
            flattenReviewed(g, targets)
        }
    }

    private suspend fun flattenReviewed(g: CopyGroup, targets: List<Pair<CopyAccount, String>>) {
        val results = supervisorScope {
            targets.map { (key, symbol) ->
                async {
                    val outcome = try {
                        val e = endpoint(key, symbol)
                        e.queue.withLock {
                            withContext(CopyOrderOrigin) {
                                e.awaitReady()
                                val before = e.frame()
                                check(before.orders.none { it.role == OrderRole.UNRESOLVED }) { "挂单归属不明" }
                                for (entry in before.entries) {
                                    e.awaitReady()
                                    if (e.frame().entries.none { it.id == entry.id }) continue
                                    (e.session as GuardedAccountSession).cancelReviewedOrder(requestId(), entry).requireCopyAccepted()
                                    waitForCopy("撤单") { e.frame().entries.none { it.id == entry.id } }
                                }
                                e.awaitReady()
                                check(e.frame().entries.isEmpty()) { "有新挂单，请核对" }
                                e.frame().position?.let { (e.session as GuardedAccountSession).closeReviewedPosition(requestId(), it).requireCopyAccepted() }
                                waitForCopy("平仓或保护单撤销") { e.frame().clean() && e.ready }
                            }
                        }
                        "已核对空仓"
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        "未确认 · ${e.message}"
                    }
                    Triple(key, symbol, outcome)
                }
            }.awaitAll()
        }
        val summary = results.groupBy { it.first }.map { (key, outcomes) ->
            // A second contract reporting flat must never mask a failed close on the same account.
            val message = outcomes.sortedByDescending { it.third.startsWith("未确认") }
                .joinToString(" / ") { (_, symbol, outcome) -> "$outcome · $symbol" }
            status(key, message)
            "${key.account} $message"
        }
        record("${g.name} · ${summary.joinToString(" / ")}")
    }

    fun close() {
        scope.cancel()
        runtime.accountRisk.copyPolicy.compareAndSet(policy, null)
        runtime.accountRisk.copyBindingChanged()
    }
}
