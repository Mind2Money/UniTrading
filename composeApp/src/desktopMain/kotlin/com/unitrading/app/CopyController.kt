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
    private val jobs = mutableMapOf<String, Job>()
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
                disk.groups.forEach { it.validate(disk.groups) }
                loaded = true
                publish(if (disk.groups.isEmpty()) "" else "启动后默认暂停。请先核对券商挂单和仓位。")
            } catch (_: Exception) {
                publish("本机跟单配置读取失败，已禁止启动和覆盖")
            }
            while (isActive) {
                val choices = runtime.registry.plugins.filter { it.supported() }.flatMap { broker ->
                    val symbols = broker.instruments.filter { it.copyEligible() }.map { it.symbol }.distinct().sorted()
                    broker.accounts.filterNot { it.readOnly }.map { choice(broker, it, symbols) }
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
            latest.groups.forEach { it.validate(latest.groups) }
            disk = latest
            error("配置已在另一窗口更新，请重新核对")
        }
    }

    private fun publish(message: String) = mutable.update {
        it.copy(groups = disk.groups, logs = disk.logs, message = message, active = jobs.keys.toSet())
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
    private fun choice(broker: BrokerPlugin, a: AccountInfo, symbols: List<String>): CopyChoice {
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
            market.tradingReady && snapshot != null && snapshot.holdingsComplete && a.currency == "USD", symbols,
            alias, snapshot?.takeIf { a.currency == "USD" && it.balanceKnown && it.balanceConfirmed }?.balanceMicros,
            summary, rule.brackets.enabled || risk.storageUnreadable.value, login)
    }

    private inner class Participant(val key: CopyAccount) {
        val plugin = runtime.registry.plugins.singleOrNull { it.descriptor.id == key.broker && it.supported() }
            ?: error("请先登录 ${key.account} 所属通道")
        val account = requireNotNull(plugin.accounts.singleOrNull { it.id == key.account && !it.readOnly }) { "账户不存在或只读" }
        val session = runtime.accountRisk.guard(plugin, plugin.openSession(key.account))
        val baseline = session.state.value

        init {
            require(session.account == account && account.currency == "USD" && baseline.accountId == key.account) {
                "账户不匹配或不支持该币种"
            }
        }

        fun current() = runtime.registry.plugins.any { it === plugin } && plugin.accounts.contains(account) &&
            plugin.market.value.connected && session.state.value.accountId == key.account

        fun arm(automatic: Boolean) {
            require(current() && plugin.market.value.tradingReady && baseline.holdingsComplete) { "${key.account} 交易或持仓数据未就绪" }
            require(!automatic || baseline.positions.isEmpty() && baseline.orders.isEmpty()) {
                "自动模式要求 ${key.account} 全部合约空仓且无挂单"
            }
        }

        fun endpoint(symbol: String): CopyEndpoint {
            val spec = plugin.instruments.singleOrNull { it.symbol == symbol && it.copyEligible() }
                ?: error("通道缺少可交易到期合约 $symbol")
            return CopyEndpoint(plugin, session, spec, queues.getOrPut(key.broker) { Mutex() }) {
                current() && plugin.instruments.any { it == spec }
            }
        }

        fun initial(symbol: String): CopyFrame {
            require(baseline.positions.none { it.symbol == symbol } && baseline.orders.none { it.request.symbol == symbol }) {
                "启动前 $symbol 须空仓且无挂单"
            }
            return CopyFrame(null, emptyList(), baseline.executions.filter { it.symbol == symbol })
        }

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
        val keys = g.members(true).map { it.first }.toSet()
        mutable.update { it.copy(bound = it.bound - keys, status = it.status - keys) }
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
        if (symbol != COPY_AUTO) members(includeMaster)
        else members(includeMaster).flatMap { (key, _) -> view.bound[key].orEmpty().map { key to it } }

    private fun updateQuotes() {
        val demand = disk.groups.filter { it.id in jobs }.flatMap { it.targets(true) }
            .groupBy({ it.first.broker }, { it.second }).mapValues { it.value.toSet() }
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

    fun start(id: String) = reviewed(id) {
        val g = group(id)
        g.validate(disk.groups)
        check(id !in jobs) { "已在运行" }
        val bindings = disk.groups.filter { it.id in jobs || it.id == id }.flatMap { it.members(true) }
        val identities = bindings.map { (key, _) ->
            runtime.registry.get(key.broker).descriptor.environment to key.account
        }
        require(identities.distinct().size == identities.size) { "不同登录重复绑定了同一交易账户" }
        val automatic = g.symbol == COPY_AUTO
        val main = Participant(g.master)
        main.arm(automatic)
        require(!runtime.accountRisk.storageUnreadable.value) { "无法读取风控记录，暂停跟单" }
        val fixed = if (automatic) null else main.endpoint(g.symbol).also {
            require(it.frame().clean()) { "主账户所选合约须空仓且无挂单" }
        }
        val children = g.followers.map { rule ->
            val child = Participant(rule.account)
            child.arm(automatic)
            require(main.plugin.descriptor.environment.live || !child.plugin.descriptor.environment.live) { "模拟账户不能带实盘" }
            require(compatible(child)) { "${rule.account.account} 的金额保护或风险手数与跟单保护冲突" }
            val dest = fixed?.let { child.endpoint(rule.symbol) }
            if (fixed != null && dest != null) {
                CopyPlan(fixed.spec, dest.spec, rule)
                require(dest.frame().clean()) { "${rule.account.account} 所选合约须空仓且无挂单" }
            }
            Triple(rule, child, dest)
        }
        record("${g.name} · 已开启本机跟单 · ${if (automatic) "自动匹配合约" else g.symbol}")
        clearBindings(g)
        status(g.master, if (automatic) "自动 · 等待主账户交易" else "主账户 · ${g.symbol}")
        children.forEach { (_, child, _) -> status(child.key, if (automatic) "等待主账户交易" else "等待合约报价") }
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                supervisorScope {
                    children.map { (rule, child, dest) ->
                        launch {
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
                                        if (fixed != null && dest != null) {
                                            follow(g, main, child, rule, fixed, dest, { status(child.key, it) })
                                        } else discover(g, main, child, rule)
                                    } finally { monitors.forEach { it.cancel() } }
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException && !isActive) throw e
                                failed(g, child.key, e)
                            }
                        }
                    }.joinAll()
                }
            } finally {
                jobs.remove(id)
                updateQuotes()
                status(g.master, "已停止")
                publish(state.value.message)
            }
        }
        jobs[id] = task
        updateQuotes()
        publish("${g.name} · 已启动")
        task.start()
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
                val symbols = snapshot.positions.map { it.symbol } + if (g.mode == CopyMode.ORDER)
                    snapshot.orders.filter { it.role == OrderRole.ENTRY && it.request.kind != OrderKind.MARKET }
                        .map { it.request.symbol } else emptyList()
                for (symbol in symbols) {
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
        val link = CopyLink(src, dst, CopyPlan(src.spec, dst.spec, rule), g.mode, baseline, initial,
            { g.id in state.value.active && compatible(child) }, report, { record("$route · $it") })
        val before = dst.frame()
        check(before.clean() && initial.fills.toHashSet().containsAll(before.fills)) { "跟随合约已出现其他交易" }
        if (g.symbol == COPY_AUTO) {
            bind(src, dst)
            status(main.key, "自动 · ${state.value.bound[main.key].orEmpty().joinToString()}")
            record("$route · 已匹配")
        }
        if (dst.plugin.market.value.quotes[dst.spec.symbol] == null) {
            report("等待 ${dst.spec.symbol} 报价")
            waitForCopy("跟随合约缺少报价") { dst.plugin.market.value.quotes[dst.spec.symbol] != null }
            if (g.symbol != COPY_AUTO) check(src.frame() == baseline && dst.frame().clean()) {
                "等待报价期间仓位或委托已变化，请重新启动"
            }
        }
        while (currentCoroutineContext().isActive) {
            check(compatible(child)) { "账户保护设置已变更" }
            link.step()
            delay(80)
        }
    }

    private suspend fun stop(g: CopyGroup) {
        val job = jobs[g.id] ?: return
        job.cancelAndJoin()
        jobs.remove(g.id)
        updateQuotes()
        g.followers.forEach { status(it.account, "已暂停 · 请核对挂单") }
        publish("${g.name} 已暂停，未撤销券商委托")
    }

    fun pause(id: String) = runAction(false) {
        val g = group(id)
        stop(g)
        if (channel != null) record("${g.name} 已暂停，未撤销券商委托")
    }

    private fun CopyGroup.members(includeMaster: Boolean) =
        followers.map { it.account to it.symbol } + if (includeMaster) listOf(master to symbol) else emptyList()

    fun checkGroup(id: String) = runAction(false) {
        val g = group(id)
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
