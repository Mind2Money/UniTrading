package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Serializable
private data class CopyFile(val groups: List<CopyGroup> = emptyList(), val logs: List<String> = emptyList())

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

    init {
        scope.coroutineContext.job.invokeOnCompletion { channel?.close() }
        scope.launch {
            try {
                disk = store.read(storageKey)?.let { Json.decodeFromString(CopyFile.serializer(), it) } ?: CopyFile()
                require(disk.groups.distinctBy { it.id }.size == disk.groups.size)
                disk.groups.forEach { it.validateStored(disk.groups) }
                loaded = true
                publish(if (disk.groups.isEmpty()) "" else "启动后默认暂停。请先核对券商挂单和仓位。")
            } catch (_: Exception) {
                publish("本机跟单配置读取失败，已禁止启动和覆盖")
            }
            while (isActive) {
                val choices = runtime.registry.plugins.filter { it.supported() }.flatMap { broker ->
                    broker.accounts.filterNot { it.readOnly }.map { choice(broker, it) }
                }
                mutable.update { it.copy(accounts = choices) }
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
        channel = candidate
        // A different process may have saved while this window was idle.
        val latest = store.read(storageKey)?.let { Json.decodeFromString(CopyFile.serializer(), it) } ?: CopyFile()
        if (disk != latest) {
            latest.groups.forEach { it.validateStored(latest.groups) }
            disk = latest
            error("配置已在另一窗口更新，请重新核对")
        }
    }

    private fun publish(message: String) = mutable.update {
        it.copy(groups = disk.groups, logs = disk.logs, message = message, active = jobs.keys.toSet(),
            runningFollowers = jobs.mapValues { (_, running) -> running.keys.toSet() },
            startedGroups = it.startedGroups + jobs.keys)
    }

    private fun record(text: String, groups: List<CopyGroup> = disk.groups) {
        val next = CopyFile(groups, (listOf("${LocalDateTime.now().format(clock)}  $text") + disk.logs).take(250))
        try {
            store.write(storageKey, Json.encodeToString(CopyFile.serializer(), next))
        } catch (_: Exception) {
            error("跟单记录写入失败，请检查磁盘并核对在途委托")
        }
        disk = next
        publish(text)
    }

    private fun status(key: CopyAccount, message: String) {
        mutable.update { it.copy(status = it.status + (key to message)) }
    }

    private fun runAction(lock: Boolean = true, block: suspend () -> Unit) {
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
            summary, rule.brackets.enabled || risk.storageUnreadable.value, login,
            snapshot?.let { copyExposure(it.positions.isNotEmpty(), it.orders) } ?: CopyExposure.REVIEW)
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

        fun arm(leader: Boolean) {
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

    fun save(group: CopyGroup) = runAction {
        check(group.id !in jobs) { "请先暂停跟单" }
        group.validate(disk.groups)
        val old = disk.groups.indexOfFirst { it.id == group.id }
        val groups = disk.groups.toMutableList().apply { if (old >= 0) set(old, group) else add(group) }
        val previous = disk.groups.getOrNull(old)
        record("已保存 · ${group.name}", groups)
        previous?.let(::clearBindings)
    }

    fun remove(id: String) = reviewed(id) {
        check(id !in jobs) { "请先暂停跟单" }
        val previous = group(id)
        record("已移除 · ${previous.name}，券商委托保持不变", disk.groups.filterNot { it.id == id })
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

    private fun compatible(child: Participant) =
        !runtime.accountRisk.rule(child.plugin, child.key.account).brackets.enabled

    private fun prepareLeader(g: CopyGroup): Participant {
        val bindings = disk.groups.filter { it.id in jobs && it.id != g.id } + g
        val identities = bindings.flatMap { group ->
            listOf(group.master) + group.followers.filterNot { it.paused }.map { it.account }
        }.map { key -> runtime.registry.get(key.broker).descriptor.environment to key.account }
        require(identities.distinct().size == identities.size) { "不同登录重复绑定了同一交易账户" }
        require(!runtime.accountRisk.storageUnreadable.value) { "无法读取风控记录，暂停跟单" }
        return Participant(g.master)
    }

    private fun prepareChild(main: Participant, rule: CopyFollower): Participant {
        val child = Participant(rule.account)
        child.arm(leader = false)
        require(main.plugin.descriptor.environment.live || !child.plugin.descriptor.environment.live) { "模拟账户不能带实盘" }
        require(compatible(child)) { "${rule.account.account} 的金额保护或风险手数与跟单保护冲突" }
        return child
    }

    fun start(id: String) = reviewed(id) {
        val g = group(id)
        g.validate(disk.groups)
        check(id !in jobs) { "已在运行" }
        val enabled = g.followers.filterNot { it.paused }
        require(enabled.isNotEmpty()) { "全部跟随账户已暂停，请先恢复至少一个账户" }
        val main = prepareLeader(g)
        val children = enabled.map { it to prepareChild(main, it) }
        main.arm(leader = true)
        val action = if (id in state.value.startedGroups) "已恢复" else "已启动"
        record("${g.name} · ${action}成交跟单 · 同品种同月")
        clearBindings(g)
        status(g.master, "自动 · 等待主账户交易")
        children.forEach { (rule, child) -> launchFollower(g, main, child, rule) }
        updateQuotes()
        publish("${g.name} · $action")
    }

    private fun launchFollower(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower) {
        val running = jobs.getOrPut(g.id) { mutableMapOf() }
        check(!rule.paused && child.key !in running)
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

    fun setFollowerPaused(id: String, account: CopyAccount, paused: Boolean, shown: CopyView = state.value) {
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
                require(running?.keys?.singleOrNull() != account || shown.runningFollowers[id]?.singleOrNull() == account) {
                    "仅剩一个跟随账户运行，请重新点击并确认暂停整组"
                }
                // Invalidate queued broker writes before any file I/O. Keep matched symbols
                // available for explicit position review or a separately confirmed flatten.
                val task = running?.remove(account)
                if (running != null && running.isEmpty()) {
                    jobs.remove(id)
                    status(g.master, "已停止")
                }
                task?.cancelAndJoin()
                status(account, "已暂停 · 请核对挂单和持仓")
                updateQuotes()
                // Even if the disk is full, keep this account disabled for the current session.
                disk = disk.copy(groups = groups)
                record("$label · 已暂停跟单，未撤单或平仓", groups)
            } else if (id !in jobs) {
                record("$label · 已恢复，整组手动启动后生效", groups)
                status(account, "等待启动")
            } else {
                // Take fresh, flat baselines only for this pair. Never replay the pause interval.
                val main = prepareLeader(next)
                val child = prepareChild(main, rule)
                main.arm(leader = true)
                record("$label · 已恢复跟单，仅跟随后续交易", groups)
                mutable.update { it.copy(bound = it.bound - account) }
                launchFollower(next, main, child, rule)
                updateQuotes()
                publish(state.value.message)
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
    private suspend fun discover(g: CopyGroup, main: Participant, child: Participant, rule: CopyFollower) = supervisorScope {
        val discovered = mutableSetOf<String>()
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
            check(main.current() && child.current()) { "账户离线或已更换" }
            check(compatible(child)) { "跟随账户金额保护发生变化" }
            val snapshot = main.session.state.value
            if (snapshot.holdingsComplete && main.plugin.market.value.tradingReady) {
                // Working entries never create a route. CopyLink also requires matching fills.
                for (position in snapshot.positions) {
                    val symbol = position.symbol
                    if (!discovered.add(symbol)) continue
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
            delay(80)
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
        val link = CopyLink(src, dst, CopyPlan(src.spec, dst.spec, rule), baseline, initial,
            { routeJob.isActive && g.id in state.value.active && compatible(child) }, report, { record("$route · $it") })
        val before = dst.frame()
        check(before.clean() && initial.fills.toHashSet().containsAll(before.fills)) { "跟随合约已出现其他交易" }
        bind(src, dst)
        status(main.key, "自动 · ${state.value.bound[main.key].orEmpty().joinToString()}")
        record("$route · 已匹配")
        if (dst.plugin.market.value.quotes[dst.spec.symbol] == null) {
            report("等待 ${dst.spec.symbol} 报价")
            waitForCopy("跟随合约缺少报价") { dst.plugin.market.value.quotes[dst.spec.symbol] != null }
        }
        while (currentCoroutineContext().isActive) {
            check(compatible(child)) { "账户保护设置已变更" }
            link.step()
            delay(80)
        }
    }

    private suspend fun stop(g: CopyGroup) {
        val running = jobs.remove(g.id) ?: return
        val tasks = running.values.toList()
        running.clear()
        tasks.forEach { it.cancel() }
        tasks.joinAll()
        status(g.master, "已停止")
        updateQuotes()
        g.followers.forEach { status(it.account, "已暂停 · 请核对挂单") }
        publish("${g.name} 已暂停，未撤销券商委托")
    }

    fun pause(id: String) = runAction(false) {
        if (id !in jobs) return@runAction
        val g = group(id)
        stop(g)
        if (channel != null) record("${g.name} 已暂停，未撤销券商委托")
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

    fun close() { scope.cancel() }
}
