package com.unitrading.app

import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.BrokerRegistry
import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.HistoryReplayScheduler
import com.unitrading.rithmic.RithmicBroker
import com.unitrading.rithmic.RithmicCredentials
import com.unitrading.rithmic.RithmicPfStore
import com.unitrading.rithmic.RithmicRemoteException
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/** Implementations encrypt the entire payload with the platform's credential protection. */
interface CredentialStore {
    suspend fun read(): String?
    suspend fun write(value: String)
    suspend fun clear()
}

internal const val BROWSER_CLEAR_FAILED = "未能清除 Tradovate 网页登录记录。请关闭登录窗口后重试。应用中的登录仍保留。"

/** Optional capability of the broker login store. Null selects both browser profiles. */
internal interface TradovateBrowserData {
    suspend fun clearProfiles(environment: TradovateEnvironment?)
}

@Serializable
private data class SavedConnections(
    val version: Int = 1,
    val sessions: List<TradovateSession> = emptyList(),
    val brokerId: String? = null,
    val accounts: Map<String, String> = emptyMap(),
    /** Rithmic logins the user asked to remember; the password is part of the encrypted payload. */
    val rithmic: List<RithmicCredentials> = emptyList(),
    /** Stored only inside the platform-encrypted credential payload. */
    val hyperpropKey: String? = null,
)

internal val TradovateSession.brokerId get() = "tradovate-${environment.wire}-$userId"

// Only a domain-separated digest enters the snapshot key. Never store session details.
private class LocalBudgetStore(private val store: SnapshotStore, session: TradovateSession) : ApiBudgetStore {
    private val key = "tdv-budget-v1-" + Sha256.digest(
        "tdv-budget/v1/${session.environment.wire}/${session.userId}".encodeToByteArray()
    ).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    override suspend fun read() = store.read(key)
    override suspend fun write(value: String) = store.write(key, value)
}

/** Scope the broker's subaccount keys to this login. Keep identifiers out of file names. */
internal class LocalFundedNextStore(private val store: SnapshotStore, session: TradovateSession) : FundedNextStore {
    private val namespace = "tdv-fundednext/v1/${session.environment.wire}/${session.userId}/"
    private fun file(key: String) = "tdv-fundednext-v1-" + Sha256.digest((namespace + key).encodeToByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    override suspend fun read(key: String) = withContext(Dispatchers.Default) { store.read(file(key)) }
    override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) { store.write(file(key), value) }
}

/** The broker's key includes the exact system, user, FCM, IB and subaccount. Only the digest reaches disk. */
internal class LocalRithmicPfStore(private val store: SnapshotStore) : RithmicPfStore {
    private fun file(key: String) = "rithmic-pf-v1-" + Sha256.digest("rithmic-pf/v1/$key".encodeToByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    override suspend fun read(key: String) = withContext(Dispatchers.Default) { store.read(file(key)) }
    override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) { store.write(file(key), value) }
}

/** Keep file names short and distinct even when two login names have the same display slug. */
internal fun rithmicChartIdentity(credentials: RithmicCredentials): String {
    val system = credentials.systemName.trim()
    val key = "chart/v1/${credentials.environment.wire}/${system.length}:$system/${credentials.user.trim()}"
    return Sha256.digest(key.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

/** Saved remote logins (Tradovate sessions and remembered Rithmic credentials) and their restoration. */
class SavedTradovateAccounts(
    private val registry: BrokerRegistry,
    private val store: CredentialStore?,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    candleCacheStore: CandleCacheStore? = null,
    chartCacheBars: Int = 2_500,
    cacheSize: () -> Int = { chartCacheBars },
    rithmicCacheSize: () -> Int = { chartCacheBars },
    automaticHistoryLimit: Int = Int.MAX_VALUE,
    rithmicHistoryScheduler: HistoryReplayScheduler = HistoryReplayScheduler(),
    tradovateHistoryScheduler: HistoryReplayScheduler = HistoryReplayScheduler(),
    verifiedFillFeeItemsHost: String? = null,
    budgetSnapshots: SnapshotStore? = null,
    copyExecutionReports: () -> Boolean = { false },
    private val connectRithmic: suspend (RithmicCredentials, (String) -> Unit) -> BrokerPlugin = { credentials, progress ->
        val broker = RithmicBroker(credentials, chartCacheBars = chartCacheBars,
            candleCacheStore = candleCacheStore?.newSession(), chartCacheCapacity = rithmicCacheSize(),
            cacheIdentity = rithmicChartIdentity(credentials), onDemandHistory = true,
            automaticHistoryLimit = automaticHistoryLimit, sharedHistoryScheduler = rithmicHistoryScheduler,
            ratioStore = budgetSnapshots?.let(::LocalRithmicRatios),
            pfStore = budgetSnapshots?.let(::LocalRithmicPfStore))
        try { broker.connect(progress); broker }
        catch (error: Exception) { broker.disconnect(); throw error }
    },
    private val connect: suspend (TradovateSession, suspend (TradovateSession) -> Unit, (String) -> Unit) -> BrokerPlugin = { session, renewed, progress ->
        val shared = candleCacheStore?.newSession()?.let { CrossAccountCandleCacheStore(it, "${session.environment.wire}-${session.userId}", "${session.environment.wire}-shared") }
        val broker = TradovateBroker(session, onSessionRenewed = renewed, candleCacheStore = shared, chartCacheBars = chartCacheBars, chartCacheCapacity = cacheSize(),
            automaticHistoryLimit = automaticHistoryLimit, sharedHistoryScheduler = tradovateHistoryScheduler,
            verifiedFillFeeItemsHost = verifiedFillFeeItemsHost,
            budgetStore = budgetSnapshots?.let { LocalBudgetStore(it, session) },
            fundedNextStore = budgetSnapshots?.let { LocalFundedNextStore(it, session) },
            copyExecutionReports = copyExecutionReports())
        broker.preferLocalIntradayPreload()
        try { broker.connect(progress); broker }
        catch (error: Exception) { broker.disconnect(); throw error }
    },
) {
    val available get() = store != null
    val message = MutableStateFlow<String?>(null)
    val restoring = MutableStateFlow(false)
    val restoredBrokerId = MutableStateFlow<String?>(null)
    val savedCount = MutableStateFlow(0)
    private val operations = Mutex()
    private val storage = Mutex()
    private var loaded = false
    private var initialized = false
    private var unreadable = false
    private var saveFailed = false
    private var state = SavedConnections()
    // Prevent callbacks from a replaced/disconnected connection from restoring old credentials.
    private val generations = mutableMapOf<String, Any>()

    /** A cache reset must see a stable set of logins, including connections being established. */
    internal suspend fun <T> withStableConnections(action: suspend () -> T): T = operations.withLock { action() }

    fun selectedAccount(brokerId: String): String? = state.accounts[brokerId]

    /**
     * Whether [brokerId] is a login kept in the credential store, which the next start restores (an expired Tradovate
     * session asks for a new login under the same id). A Rithmic login made without "remember" is not, and neither is any
     * login while there is no credential store.
     */
    fun saved(brokerId: String): Boolean =
        store != null && (state.sessions.any { it.brokerId == brokerId } || state.rithmic.any { it.brokerId == brokerId })

    private suspend fun persist(): Boolean {
        savedCount.value = state.sessions.size + state.rithmic.size + if (state.hyperpropKey != null) 1 else 0
        try {
            store?.write(Json.encodeToString(state))
            if (saveFailed) message.value = null
            saveFailed = false
            return true
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { saveFailed = true; message.value = "登录状态保存失败，当前连接仍可使用。请检查设备存储后重试。"; return false }
    }

    private class RestoreTask(val brokerId: String, val label: String, val expiredMessage: String?, val establish: suspend ((String) -> Unit) -> BrokerPlugin)

    suspend fun restore() = operations.withLock {
        if (loaded || store == null) return@withLock
        restoring.value = true
        try {
            if (!initialized) {
                val data = try { store.read() } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { message.value = "无法读取保存的登录信息，请重新登录或清除已保存登录。"; unreadable = true; loaded = true; return@withLock }
                try {
                    state = data?.let { Json.decodeFromString<SavedConnections>(it) } ?: SavedConnections()
                    check(state.version == 1 && (state.sessions.map { it.brokerId } + state.rithmic.map { it.brokerId }).let { it.distinct().size == it.size })
                    unreadable = false
                    initialized = true
                } catch (_: Exception) {
                    state = SavedConnections()
                    message.value = "保存的登录信息已损坏，原文件未覆盖。请重新登录或清除已保存登录。"
                    loaded = true
                    unreadable = true
                    return@withLock
                }
            }
            storage.withLock { if (saveFailed) persist() }
            savedCount.value = state.sessions.size + state.rithmic.size + if (state.hyperpropKey != null) 1 else 0
            val (tasks, preferredBrokerId) = storage.withLock {
                val tradovate = state.sessions.map { session ->
                    RestoreTask(session.brokerId, "Tradovate ${session.environment.wire}",
                        if (session.expiresAtMs?.let { it > now() } != true) "登录已过期，请重新登录" else null) { progress -> establish(session, progress) }
                }
                val rithmic = state.rithmic.map { credentials ->
                    RestoreTask(credentials.brokerId, "Rithmic ${credentials.systemName}", null) { progress -> establishRithmic(credentials, progress) }
                }
                (tradovate + rithmic) to state.brokerId
            }
            val slots = Semaphore(3)
            val registration = Mutex()
            val failures = coroutineScope { tasks.sortedBy { it.brokerId != preferredBrokerId }.map { task -> async { slots.withPermit {
                val label = task.label
                task.expiredMessage?.let { return@withPermit "$label $it" }
                if (registry.plugins.any { it.descriptor.id == task.brokerId && it.market.value.connected }) return@withPermit null
                if (!saveFailed) message.value = "正在恢复 $label 已保存登录…"
                var candidate: BrokerPlugin? = null
                var registered = false
                try {
                    val broker = task.establish { if (!saveFailed) message.value = it }
                    candidate = broker
                    registration.withLock {
                        registry.register(broker)
                        registered = true
                        if (task.brokerId == preferredBrokerId) restoredBrokerId.value = preferredBrokerId
                    }
                    null
                } catch (_: TimeoutCancellationException) {
                    "$label 连接超时，已保留登录，可重试恢复"
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    if (error is TradovateRemoteException && error.status in listOf(401, 403)) "$label 授权已失效，请重新登录"
                    else if (error is TradovateRemoteException && error.status in 300..399) "$label 服务器地址已变更，请重新登录"
                    else if (error is RithmicRemoteException && error.code != "closed") "$label 登录被拒绝：${error.message}"
                    else "$label 暂时无法连接，已保留登录，可重试恢复"
                } finally { if (!registered) candidate?.disconnect() }
            } } }.awaitAll().filterNotNull() }
            restoredBrokerId.value = state.brokerId?.takeIf { id -> registry.plugins.any { it.descriptor.id == id } }
            if (!saveFailed) message.value = failures.takeIf { it.isNotEmpty() }?.joinToString("；")
            loaded = true
        } finally { restoring.value = false }
    }

    private suspend fun establish(session: TradovateSession, progress: (String) -> Unit): BrokerPlugin {
        val generation = Any()
        storage.withLock { generations[session.brokerId] = generation }
        var candidate: BrokerPlugin? = null
        try { return withTimeout(90_000) {
            connect(session, { renewed ->
                storage.withLock {
                    if (generations[session.brokerId] === generation && state.sessions.any { it.brokerId == renewed.brokerId }) {
                        state = state.copy(sessions = state.sessions.filterNot { it.brokerId == renewed.brokerId } + renewed)
                        persist()
                    }
                }
            }, progress).also { candidate = it }
        } } catch (error: Exception) {
            candidate?.disconnect()
            withContext(NonCancellable) { storage.withLock {
                if (generations[session.brokerId] === generation) generations.remove(session.brokerId)
            } }
            throw error
        }
    }

    private suspend fun establishRithmic(credentials: RithmicCredentials, progress: (String) -> Unit): BrokerPlugin {
        var candidate: BrokerPlugin? = null
        try { return withTimeout(120_000) { connectRithmic(credentials, progress).also { candidate = it } } }
        catch (error: Exception) { candidate?.disconnect(); throw error }
    }

    suspend fun signIn(session: TradovateSession, progress: (String) -> Unit): String = operations.withLock {
        // Preserve a successful browser login even when account discovery is temporarily offline.
        storage.withLock {
            generations.remove(session.brokerId)
            state = state.copy(sessions = state.sessions.filterNot { it.brokerId == session.brokerId } + session, brokerId = session.brokerId)
            message.value = null
            unreadable = false
            initialized = true
            persist()
        }
        val broker = establish(session, progress)
        registry.register(broker)
        broker.descriptor.id
    }

    /** Connects first; credentials are written to the encrypted store only after the login worked and only when [remember] is set. */
    suspend fun signInRithmic(credentials: RithmicCredentials, remember: Boolean, progress: (String) -> Unit): String = operations.withLock {
        val broker = establishRithmic(credentials, progress)
        registry.register(broker)
        storage.withLock {
            val kept = state.rithmic.filterNot { it.brokerId == credentials.brokerId }
            state = state.copy(brokerId = credentials.brokerId, rithmic = if (remember) kept + credentials else kept)
            message.value = null
            if (remember || !unreadable) { unreadable = false; initialized = true; persist() }
        }
        broker.descriptor.id
    }

    suspend fun select(brokerId: String, accountId: String? = null) = operations.withLock { storage.withLock {
        state = state.copy(brokerId = brokerId,
            accounts = if (accountId == null) state.accounts else state.accounts + (brokerId to accountId))
        if (!unreadable && (loaded || state.sessions.isNotEmpty() || state.rithmic.isNotEmpty())) persist()
    } }

    suspend fun retry() { operations.withLock { loaded = false }; restore() }

    /** The key never goes into UI state or an unencrypted settings file. */
    internal suspend fun hyperpropKey(): String? {
        restore()
        return storage.withLock { if (unreadable) null else state.hyperpropKey }
    }

    /** Persist only a successfully verified key, preserving every existing saved login. */
    internal suspend fun saveHyperpropKey(key: String?): Boolean {
        restore()
        return operations.withLock { storage.withLock {
            if (store == null || unreadable) return@withLock false
            val previous = state
            state = state.copy(hyperpropKey = key)
            if (persist()) true else {
                state = previous
                savedCount.value = state.sessions.size + state.rithmic.size + if (state.hyperpropKey != null) 1 else 0
                false
            }
        } }
    }

    internal val hasBrowserDataControl get() = store is TradovateBrowserData

    private suspend fun clearProfiles(environment: TradovateEnvironment?): Boolean {
        val browser = store as? TradovateBrowserData ?: return false
        return try {
            browser.clearProfiles(environment)
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { false }
    }

    internal suspend fun clearLoginPage(environment: TradovateEnvironment): Boolean =
        operations.withLock { clearProfiles(environment) }

    suspend fun forgetAll(): Boolean = operations.withLock {
        // Run even when savedCount == 0. A failed login can leave browser data behind.
        if (hasBrowserDataControl && !clearProfiles(null)) {
            message.value = BROWSER_CLEAR_FAILED
            return@withLock false
        }
        storage.withLock clear@{
            try { store?.clear() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message.value = "清除已保存登录失败，请重试。"; return@clear false }
            generations.clear()
            state.sessions.forEach { session -> registry.unregister(session.brokerId) }
            state.rithmic.forEach { credentials -> registry.unregister(credentials.brokerId) }
            if (state.hyperpropKey != null) registry.unregister(HYPERPROP_BROKER_ID)
            state = SavedConnections()
            savedCount.value = 0
            restoredBrokerId.value = null
            message.value = null
            loaded = true
            initialized = true
            unreadable = false
            saveFailed = false
            true
        }
    }
}
