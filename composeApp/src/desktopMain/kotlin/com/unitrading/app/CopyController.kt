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
    private val actions = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val mutable = MutableStateFlow(CopyView())
    val state = mutable.asStateFlow()
    private var disk = CopyFile()
    private var loaded = false
    private var channel: FileChannel? = null
    private val storageKey = "desktop-copy-v1"
    private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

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
                    broker.accounts.filterNot { it.readOnly }.map { a ->
                        CopyChoice(CopyAccount(broker.descriptor.id, a.id),
                            "${broker.descriptor.name} · ${a.name} (${a.id})", broker.descriptor.environment.live,
                            broker.market.value.let { it.connected && it.tradingReady }, symbols)
                    }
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
                    block()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { publish(e.message ?: "操作失败，请核对账户") }
            }
        }
    }

    private fun group(id: String) = requireNotNull(disk.groups.singleOrNull { it.id == id }) { "请选择已保存的跟单组" }

    private fun endpoint(key: CopyAccount, symbol: String): CopyEndpoint {
        val plugin = runtime.registry.plugins.singleOrNull { it.descriptor.id == key.broker && it.supported() }
            ?: error("请先登录 ${key.account} 所属通道")
        val account = requireNotNull(plugin.accounts.singleOrNull { it.id == key.account && !it.readOnly }) { "账户不存在或只读" }
        val spec = plugin.instruments.singleOrNull { it.symbol == symbol && it.copyEligible() }
            ?: error("请在对应通道加载到期合约 $symbol 并加入自选")
        val raw = plugin.openSession(key.account)
        require(raw.account == account && account.currency == "USD") { "账户不匹配或不支持该币种" }
        return CopyEndpoint(plugin, runtime.accountRisk.guard(plugin, raw), spec, queues.getOrPut(key.broker) { Mutex() }) {
            runtime.registry.plugins.any { it === plugin } && plugin.accounts.contains(account) &&
                plugin.instruments.any { it.symbol == symbol && it == spec }
        }
    }

    fun save(group: CopyGroup) = runAction {
        check(group.id !in jobs) { "请先暂停跟单" }
        group.validate(disk.groups)
        val old = disk.groups.indexOfFirst { it.id == group.id }
        val groups = disk.groups.toMutableList().apply { if (old >= 0) set(old, group) else add(group) }
        record("已保存 · ${group.name}", groups)
    }

    fun remove(id: String) = reviewed(id) {
        check(id !in jobs) { "请先暂停跟单" }
        record("已移除 · ${group(id).name}，券商委托保持不变", disk.groups.filterNot { it.id == id })
    }

    private fun updateQuotes() {
        val demand = disk.groups.filter { it.id in jobs }.flatMap { it.members(true) }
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

    fun start(id: String) = reviewed(id) {
        val g = group(id)
        g.validate(disk.groups)
        check(id !in jobs) { "已在运行" }
        // Two logins can expose the same underlying account. Account IDs are scoped by venue/environment.
        val bindings = disk.groups.filter { it.id in jobs || it.id == id }.flatMap { it.members(true) }
        val identities = bindings.map { (key, _) ->
            runtime.registry.get(key.broker).descriptor.environment to key.account
        }
        require(identities.distinct().size == identities.size) { "不同登录重复绑定了同一交易账户" }
        val main = endpoint(g.master, g.symbol)
        val baseline = main.frame()
        require(main.ready && baseline.clean()) { "请确认主账户已就绪、所选合约空仓且无挂单" }
        val links = g.followers.map { rule ->
            val child = endpoint(rule.account, rule.symbol)
            val plan = CopyPlan(main.spec, child.spec, rule)
            require(child.ready) {
                "${rule.account.account} 未就绪，请在对应通道把 ${rule.symbol} 加入自选"
            }
            require(!runtime.accountRisk.rule(child.plugin, child.key.account).brackets.enabled) {
                "跟随账户 ${child.key.account} 的金额保护或风险手数与跟单保护冲突"
            }
            val link = CopyLink(main, child, plan, g.mode, baseline, child.frame(),
                { id in state.value.active && !runtime.accountRisk.rule(child.plugin, child.key.account).brackets.enabled },
                { status(child.key, it) }, { record("${g.name} · ${child.key.account} · $it") })
            child to link
        }
        record("${g.name} · 已开启本机跟单，退出后停止")
        status(g.master, "主账户 · ${g.symbol}")
        links.forEach { (child, _) -> status(child.key, "等待合约报价") }
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                supervisorScope {
                    links.map { (child, link) ->
                        launch {
                            try {
                                val worker = currentCoroutineContext().job
                                val monitors = listOf(main.plugin, child.plugin).distinct().map { plugin ->
                                    launch {
                                        plugin.market.first { !it.connected }
                                        worker.cancel(CancellationException("连接中断"))
                                    }
                                }
                                try {
                                    if (child.plugin.market.value.quotes[child.spec.symbol] == null) {
                                        waitForCopy("跟随合约缺少报价") {
                                            child.plugin.market.value.quotes[child.spec.symbol] != null
                                        }
                                        check(main.frame() == baseline && child.frame().clean()) { "等待报价期间仓位或委托已变化，请重新启动" }
                                    }
                                    while (isActive) {
                                        check(!runtime.accountRisk.rule(child.plugin, child.key.account).brackets.enabled) {
                                            "账户保护设置已变更"
                                        }
                                        link.step()
                                        delay(80)
                                    }
                                } finally { monitors.forEach { it.cancel() } }
                            } catch (e: Exception) {
                                if (e is CancellationException && !currentCoroutineContext().isActive &&
                                    e.message != "连接中断") throw e
                                val note = "暂停 · ${e.message ?: "结果不明，请核对"}"
                                status(child.key, note)
                                val line = "${g.name} · ${child.key.account} · $note"
                                runCatching { record(line) }.onFailure { publish("$line · 日志写入失败") }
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
        publish("${g.name} · 启动中")
        task.start()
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
        val rows = g.members(true).map { (key, symbol) ->
            val line = runCatching {
                val s = endpoint(key, symbol).frame()
                "$symbol 净仓 ${s.net / 100} 张 · 挂单 ${s.entries.size} · 保护 ${s.orders.count { it.isProtection }}"
            }.getOrElse { it.message ?: "无法核对" }
            if (id !in jobs) status(key, line)
            "${key.account} $line"
        }
        publish(rows.joinToString(" / "))
    }

    fun flatten(id: String, includeMaster: Boolean) = reviewed(id) {
        val g = group(id)
        stop(g)
        val results = supervisorScope {
            g.members(includeMaster).map { (key, symbol) ->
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
                    status(key, outcome)
                    "${key.account} $symbol $outcome"
                }
            }.awaitAll()
        }
        record("${g.name} · ${results.joinToString(" / ")}")
    }

    fun close() { scope.cancel() }
}
