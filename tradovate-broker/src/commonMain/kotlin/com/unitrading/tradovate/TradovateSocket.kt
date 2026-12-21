package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal fun decodeFrames(text: String): List<JsonObject> = when {
    text.startsWith("a") -> Json.parseToJsonElement(text.drop(1)).jsonArray.mapNotNull { it as? JsonObject }
    text.startsWith("[") -> Json.parseToJsonElement(text).jsonArray.mapNotNull { it as? JsonObject }
    text.startsWith("{") -> listOf(Json.parseToJsonElement(text).jsonObject)
    else -> emptyList()
}

internal class TradovateSocket(
    private val wire: TradovateWireSocket,
    private val scope: CoroutineScope,
    private val onEvent: suspend (JsonObject) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    internal var budget: ApiBudget? = null
    internal var standardHost = true
    internal var budgetStore: ApiBudgetStore? = null
    private data class Sent(val route: String, val number: Long)
    private val sent = mutableMapOf<Int, Sent>()
    // Remember only a bounded set of abandoned IDs for late penalty frames.
    private val abandoned = linkedMapOf<Int, Sent>()
    private val identity = Any()
    private val observations = mutableMapOf<Int, MutableStateFlow<Attempt?>>()
    private val opened = CompletableDeferred<Unit>()
    private val pending = mutableMapOf<Int, CompletableDeferred<JsonObject>>()
    private val lock = Mutex()
    private val sendLock = Mutex()
    private var sequence = 0
    private var reader: Job? = null
    private var heartbeat: Job? = null
    private var intentionallyClosed = false

    suspend fun authorize(token: String) {
        reader = scope.launch {
            try {
                while (true) {
                    val text = wire.receive() ?: break
                    require(text.length <= 8_000_000)
                    if (text == "o") opened.complete(Unit)
                    else if (text.startsWith("c")) break
                    else for (frame in decodeFrames(text)) {
                        val id = frame.long("i")?.toInt()
                        val status = frame.long("s")?.takeIf { it in 100L..599L }?.toInt() ?: 0
                        val body = frame["d"] as? JsonObject
                        if (status == 429 || body?.hasTicket() == true || frame.hasTicket()) {
                            val ref = id?.let { lock.withLock { sent[it] ?: abandoned.remove(it) } }
                            val detail = penaltyFields(frame, body)
                            budget?.observe(ref?.number, ref?.route, status, detail, standardHost, webSocket = true)
                            if (budgetStore != null) scope.launch { budget?.save(budgetStore, force = true, protectionOnly = true) }
                        }
                        if (frame.str("e") != null) {
                            if (ApiDiagnostics.enabled && frame.str("e") == "chart") {
                                val charts = (frame["d"] as? JsonObject)?.get("charts") as? JsonArray
                                charts?.forEach { item ->
                                    val chart = item as? JsonObject
                                    if (chart?.bool("eoh") == true) chartSubscriptionKey(chart["id"])?.let {
                                        ApiDiagnostics.meter?.endHistory(identity, it.hashCode().toLong())
                                    }
                                }
                            }
                            onEvent(frame)
                        } else if (id != null) {
                            var attempt: Attempt? = null
                            val waiter = lock.withLock {
                                sent.remove(id)
                                attempt = observations.remove(id)?.value
                                pending.remove(id)
                            }
                            attempt?.response(frame.long("s")?.toInt() ?: 0,
                                frame["d"] as? JsonObject, identity, (frame["d"] as? JsonPrimitive)?.contentOrNull, frame)
                            waiter?.complete(frame)
                        }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Never expose raw socket frames or credentials. */ }
            finally {
                ApiDiagnostics.meter?.disconnect(identity)
                val error = TradovateRemoteException(0, "Tradovate 连接已断开")
                opened.completeExceptionally(error)
                lock.withLock { pending.values.forEach { it.completeExceptionally(error) }; pending.clear(); observations.clear(); sent.clear(); abandoned.clear() }
                heartbeat?.cancel()
                if (!intentionallyClosed) onClosed("Tradovate 连接已断开，正在等待重新同步")
            }
        }
        withTimeout(15_000) { opened.await() }
        rawRequest("authorize", token)
        heartbeat = scope.launch { while (isActive) { delay(2_500); sendLock.withLock { wire.send("[]") } } }
    }
    suspend fun request(route: String, body: JsonObject, tag: Tag? = null,
        work: BudgetWork = BudgetWork.REQUIRED, owner: Job? = null): JsonObject =
        rawRequest(route, body.toString(), params = body, tag = tag, work = work, owner = owner)
    private suspend fun rawRequest(route: String, body: String, params: JsonObject? = null, tag: Tag? = null,
        work: BudgetWork = BudgetWork.REQUIRED, owner: Job? = null): JsonObject {
        val meter = ApiDiagnostics.meter
        val label = if (meter != null || ApiRequestLog.enabled) tag ?: apiTag(true, route, chart = params) else null
        // getChart is counted before the scheduler. Explicit cleanup tags are ordinary logical calls.
        if (label != null && (tag == null || route != "md/getChart" && !label.retry)) meter?.start(label, true)
        val observation = label?.let { MutableStateFlow<Attempt?>(null) }
        val waiter = CompletableDeferred<JsonObject>()
        val id = try {
            lock.withLock {
                ++sequence
                pending[sequence] = waiter
                if (observation != null) observations[sequence] = observation
                sequence
            }
        } catch (cancel: CancellationException) {
            if (label != null) meter?.queued(label)
            throw cancel
        }
        return try {
            val manager = budget
            val name = safeRoute(route)
            val epoch = manager?.checkRoute(name)
            sendLock.withLock {
                if (manager != null) lock.withLock {
                    if (owner?.isActive == false) throw TradovateRemoteException(NOT_SENT, "图表请求已取消")
                    val number = manager.admit(true, name, work, queuedEpoch = epoch)
                    if (number == null) {
                        throw TradovateRemoteException(NOT_SENT, "后台预加载已暂停")
                    }
                    sent[id] = Sent(name, number)
                }
                if (observation != null) observation.value = Attempt(meter, label, identity, route, params, manager)
                currentCoroutineContext()[HistoryTrace]?.sent(route)
                wire.send("$route\n$id\n\n$body")
            }
            val frame = withTimeout(15_000) { waiter.await() }
            val status = frame.long("s")?.toInt() ?: 0
            val data = frame["d"] as? JsonObject ?: buildJsonObject {}
            if (status == 429) throw TradovateRemoteException(429, BROKER_LIMIT_MESSAGE).also {
                if (!restriction429(standardHost, null, penaltyFields(frame, data).penaltyMs(), true).login)
                    it.limitedRoute = name
            }
            if (status in 200..299 && (data.hasTicket() || frame.hasTicket())) {
                val detail = penaltyFields(frame, data)
                if (route == "md/getChart" && detail.ticket() != null) return detail
                throw TradovateRemoteException(PENALTY_STATUS, "券商对该接口施加了时间惩罚").also { it.limitedRoute = name }
            }
            if (status !in 200..299 || data.str("errorCode") != null || data.str("errorText") != null) {
                if (route.startsWith("md/") && (status == 403 || data.str("errorCode") in setOf("AccessDenied", "Unauthorized", "PermissionDenied")))
                    throw TradovateRemoteException(403, "行情权限不足")
                throw TradovateRemoteException(status, "Tradovate $route 被拒绝：${safeMessage(data.str("errorText") ?: data.str("errorCode") ?: status.toString())}").also {
                    if (status != 401 && status != 403 && (data.hasTicket() || frame.hasTicket())) it.limitedRoute = name
                }
            }
            data
        } catch (error: Throwable) {
            if (label != null && observation?.value == null && error is CancellationException) meter?.queued(label)
            observation?.value?.failure(error)
            throw error
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    pending.remove(id)
                    observations.remove(id)
                    sent.remove(id)?.let {
                        if (abandoned.size >= 128) abandoned.remove(abandoned.keys.first())
                        abandoned[id] = it
                    }
                }
            }
        }
    }
    suspend fun close() {
        intentionallyClosed = true
        ApiDiagnostics.meter?.disconnect(identity)
        heartbeat?.cancel()
        wire.close()
        reader?.cancel()
    }
}

// Combine only penalty fields. Empty placeholders in one layer cannot erase a
// real hold in the other, and a shorter nested delay cannot release it early.
private fun penaltyFields(frame: JsonObject, body: JsonObject?): JsonObject {
    if (!frame.hasTicket()) return body ?: JsonObject(emptyMap())
    if (body?.hasTicket() != true) return frame
    val strict = if (frame.penaltyMs()!! >= body.penaltyMs()!!) frame else body
    return buildJsonObject {
        (frame.ticket() ?: body.ticket())?.let { put("p-ticket", it) }
        strict.waitSeconds()?.let { put("p-time", it) }
        if (frame.bool("p-captcha") == true || body.bool("p-captcha") == true) put("p-captcha", true)
    }
}
