package com.unitrading.rithmic

import com.unitrading.broker.HistoryReplayScheduler
import com.unitrading.broker.HistoryRequestContext
import com.unitrading.broker.diagnostics.ApiRequestLog
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One WebSocket connection to a Rithmic plant (ticker, order, history or PnL infrastructure).
 * Requests are correlated through `user_msg`; a reply may arrive in several parts and ends with
 * the part that carries `rp_code`. Everything without a matching request id is an update.
 */
internal class RithmicPlant(
    val name: String,
    private val wire: RithmicWireSocket,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val onEvent: suspend (ProtoMessage) -> Unit,
    private val onClosed: (String) -> Unit,
    private val historyScheduler: HistoryReplayScheduler? = null,
    private val api: RithmicApiMeter? = null,
) {
    private val channel = apiPlant(name)

    private suspend fun begin(template: Int, payload: ByteArray): ((Int, String) -> Unit)? {
        if (template == Rt.REQUEST_HEARTBEAT) return null
        api?.tick(sent = true)
        return ApiRequestLog.journal?.rithmicStart(api?.group, channel, template, payload, currentCoroutineContext()[RithmicRead])
    }

    private class Pending(val id: String, val key: String?, val leases: List<HistoryReplayScheduler.Lease>) {
        val parts = mutableListOf<ProtoMessage>()
        val waiter = CompletableDeferred<List<ProtoMessage>>()
        var tick: TickRequest? = null
    }

    /** Template 206 also carries Range bars and bounded chart prefixes. Only the full tape may resume. */
    private class TickRequest(val query: ProtoMessage) {
        val tape = !query.has(Rf.USER_MAX_COUNT) && query.int(Rf.BAR_TYPE) == 1 &&
            query.str(RangeBarFields.SPECIFIER) == "1" &&
            query.int(RangeBarFields.SUBTYPE) == RangeBarFields.REGULAR
        var rows = 0
        var lastResume = -1
        var resumes = 0
        val acknowledgements = mutableSetOf<String>()

        fun matches(reply: ProtoMessage): Boolean =
            (!reply.has(Rf.SYMBOL) || reply.str(Rf.SYMBOL)?.trim() == query.str(Rf.SYMBOL)) &&
            (!reply.has(Rf.EXCHANGE) || reply.str(Rf.EXCHANGE)?.trim() == query.str(Rf.EXCHANGE)) &&
            (!reply.has(Rf.BAR_TYPE) || reply.int(Rf.BAR_TYPE) == 1) &&
            (!reply.has(RangeBarFields.SUBTYPE) || reply.int(RangeBarFields.SUBTYPE) == RangeBarFields.REGULAR) &&
            (!reply.has(RangeBarFields.SPECIFIER) || reply.str(RangeBarFields.SPECIFIER)?.trim() == "1")
    }
    private val pending = mutableMapOf<String, Pending>()
    private val replayByKey = mutableMapOf<String, Pending>()
    private val lock = Mutex()
    private val sendLock = Mutex()
    private var sequence = 0L
    private var reader: Job? = null
    private var heartbeat: Job? = null
    private var intentionallyClosed = false
    private var lastInbound = now()
    /** A cache reset must not attach new readers to a replay started before the reset. */
    suspend fun forgetReplayKeys() = lock.withLock { replayByKey.clear() }
    var heartbeatIntervalMs = 30_000L
        private set
    val connected: Boolean get() = reader?.isActive == true

    fun start() {
        reader = scope.launch {
            var reason = "Rithmic $name 连接已断开"
            try {
                while (true) {
                    val frame = wire.receive() ?: break
                    require(frame.size <= 16_000_000)
                    lastInbound = now()
                    for (message in unframeMessages(frame)) {
                        if (dispatch(message)) { reason = "Rithmic 服务器已强制登出（可能超过了该登录允许的并发会话数）"; return@launch }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Never expose raw frames or credentials. */ }
            finally {
                withContext(NonCancellable) {
                    val error = RithmicRemoteException("closed", reason)
                    val abandoned = lock.withLock { pending.values.toList().also { pending.clear(); replayByKey.clear() } }
                    abandoned.forEach { it.waiter.completeExceptionally(error); it.leases.forEach { lease -> lease.release() } }
                    heartbeat?.cancel()
                    if (!intentionallyClosed) onClosed(reason)
                }
            }
        }
    }

    private suspend fun remove(entry: Pending) = lock.withLock {
        if (pending[entry.id] === entry) pending.remove(entry.id)
        entry.key?.let { if (replayByKey[it] === entry) replayByKey.remove(it) }
    }

    private suspend fun fail(entry: Pending, code: String, reason: String) {
        remove(entry)
        entry.waiter.completeExceptionally(RithmicRemoteException(code, reason))
        entry.leases.forEach { it.release() }
    }

    /** A 207 with only a request key pauses the original replay. Keep its scheduler lease.
     * Do not wait for 211 on the socket reader: the following 207s retain the original ID. */
    private suspend fun resumeTape(entry: Pending, tick: TickRequest, key: String) {
        if (tick.rows == tick.lastResume || key.isBlank() || key.length > 512 || tick.resumes >= 512) {
            fail(entry, "continuation", "Rithmic 逐笔历史续传未前进或续传标识无效")
            return
        }
        tick.lastResume = tick.rows
        tick.resumes++
        val id = lock.withLock {
            if (pending[entry.id] !== entry) return
            "ut${++sequence}"
        }
        tick.acknowledgements.add(id)
        send(REQUEST_RESUME) { string(Rf.USER_MSG, id); string(Rf.REQUEST_KEY, key) }
    }

    /** Returns true when the server forced a logout and the reader must stop. */
    private suspend fun dispatch(message: ProtoMessage): Boolean {
        when (message.templateId) {
            Rt.RESPONSE_HEARTBEAT, Rt.REQUEST_HEARTBEAT -> return false
            Rt.FORCED_LOGOUT -> { onEvent(message); return true }
        }
        val id = message.userMsg()?.takeIf { it.isNotBlank() }
        // Keep unsolicited quotes, account events and order updates off the request lock.
        if (id == null && message.templateId != Rt.RESPONSE_TICK_BAR_REPLAY &&
            message.templateId != RESPONSE_RESUME) {
            onEvent(message)
            return false
        }
        val waiting = lock.withLock {
            when (message.templateId) {
                Rt.RESPONSE_TICK_BAR_REPLAY -> if (id != null) pending[id]?.takeIf { it.tick != null }
                else {
                    // Some gateways omit user_msg on the data, key, or terminal packet.
                    // Never guess between two 206 requests or route a range bar into the tape.
                    pending.values.singleOrNull { it.tick != null }?.takeIf {
                        val tick = it.tick
                        tick != null && tick.tape && tick.matches(message)
                    }
                }
                RESPONSE_RESUME -> pending.values.singleOrNull { request ->
                    val ids = request.tick?.acknowledgements
                    ids != null && if (id == null) ids.size == 1 else id in ids
                }
                Rt.REJECT -> id?.let { pending[it] ?: pending.values.firstOrNull { p ->
                    p.tick?.acknowledgements?.contains(it) == true
                } }
                else -> id?.let { pending[it] }
            }
        }
        if (waiting == null) { onEvent(message); return false }
        if (message.templateId == Rt.REJECT) {
            fail(waiting, message.rpCode().firstOrNull() ?: "reject", "Rithmic 拒绝了请求：${message.failureMessage()}")
            return false
        }
        val tick = waiting.tick
        if (message.templateId == RESPONSE_RESUME && tick != null) {
            val code = message.rpCode().firstOrNull()
            if (code != null && code != "0") fail(waiting, code, "Rithmic 拒绝了逐笔历史续传")
            else if (code == "0") tick.acknowledgements.remove(id ?: tick.acknowledgements.single())
            return false
        }
        if (message.templateId == Rt.RESPONSE_TICK_BAR_REPLAY && tick?.tape == true) {
            val data = message.has(RangeBarFields.BAR_SECONDS) || message.has(Rf.CLOSE_PRICE) ||
                message.has(RangeBarFields.VOLUME)
            if (data) tick.rows++
            else if (!message.isTerminal() && message.has(Rf.REQUEST_KEY)) {
                val code = message.strings(Rf.RQ_HANDLER_RP_CODE).firstOrNull()
                if (!tick.matches(message) || code != null && code != "0") {
                    fail(waiting, code ?: "continuation", "Rithmic 逐笔历史续传响应异常")
                } else resumeTape(waiting, tick, message.str(Rf.REQUEST_KEY).orEmpty())
                return false
            }
        }
        waiting.parts.add(message)
        if (message.isTerminal()) {
            remove(waiting)
            if (message.succeeded()) waiting.waiter.complete(waiting.parts.toList())
            else waiting.waiter.completeExceptionally(RithmicRemoteException(message.rpCode().first(), message.failureMessage()))
            waiting.leases.forEach { it.release() }
        }
        return false
    }

    /** Sends one request and returns every reply part, the terminal part included; "no data" replies are empty. */
    suspend fun request(templateId: Int, timeoutMs: Long = 15_000, build: ProtoWriter.() -> Unit): List<ProtoMessage> =
        checkedRequest(templateId, timeoutMs, null, build)

    suspend fun checkedRequest(templateId: Int, timeoutMs: Long, beforeSend: (suspend () -> Boolean)?,
        build: ProtoWriter.() -> Unit): List<ProtoMessage> {
        val scheduler = historyScheduler?.takeIf { templateId == Rt.REQUEST_TIME_BAR_REPLAY || templateId == Rt.REQUEST_TICK_BAR_REPLAY }
        val key = if (scheduler == null) null else ProtoWriter().int32(Rf.TEMPLATE_ID, templateId).apply(build).toByteArray()
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        suspend fun await(entry: Pending): List<ProtoMessage> = try { withTimeout(timeoutMs) { entry.waiter.await() } }
            catch (_: TimeoutCancellationException) { throw RithmicRemoteException("timeout", "Rithmic $name 请求超时，结果未知") }
        if (key != null) lock.withLock { replayByKey[key] }?.let { return await(it).filter { part -> part.templateId != Rt.REJECT } }
        val priority = currentCoroutineContext()[HistoryRequestContext]?.priority ?: { 1 }
        val lease = scheduler?.acquire(range = templateId == Rt.REQUEST_TICK_BAR_REPLAY, priority = priority)
        val leases = listOfNotNull(lease)
        val (id, entry, duplicate) = try { lock.withLock {
            val same = key?.let { replayByKey[it] }
            if (same != null) Triple("", same, true)
            else {
                val id = "ut${++sequence}"
                val next = Pending(id, key, leases)
                pending[id] = next
                if (key != null) replayByKey[key] = next
                Triple(id, next, false)
            }
        } } catch (error: Throwable) { leases.forEach { it.release() }; throw error }
        if (duplicate) { leases.forEach { it.release() }; return await(entry).filter { it.templateId != Rt.REJECT } }
        var submitted = false
        var finish: ((Int, String) -> Unit)? = null
        try {
            val payload = ProtoWriter().int32(Rf.TEMPLATE_ID, templateId).string(Rf.USER_MSG, id).apply(build).toByteArray()
            sendLock.withLock {
                if (beforeSend != null && !beforeSend()) throw RithmicRemoteException("stale","保护单或仓位已变化，未发送")
                if (templateId == Rt.REQUEST_TICK_BAR_REPLAY) {
                    val tick = TickRequest(decodeProto(payload))
                    lock.withLock { entry.tick = tick }
                }
                // Only the physical sender reaches this point, after admission and the stale-order guard.
                finish = begin(templateId, payload)
                submitted = true
                wire.send(frameMessage(payload))
            }
            val parts = await(entry)
            finish?.reply(templateId, parts)
            return parts.filter { it.templateId != Rt.REJECT }
        } catch (error: Exception) {
            finish?.failed(error)
            if (error is CancellationException) throw error
            if (submitted && error !is RithmicRemoteException) runCatching { withContext(NonCancellable) { wire.close() } }
            throw error
        } finally {
            withContext(NonCancellable) {
                val finished = lock.withLock {
                    if (!submitted || leases.isEmpty()) {
                        if (pending[id] === entry) pending.remove(id)
                        key?.let { if (replayByKey[it] === entry) replayByKey.remove(it) }
                        true
                    } else pending[id] !== entry
                }
                if (finished) leases.forEach { it.release() }
                else scope.launch {
                    // Local cancellation does not cancel a replay at the server. Keep its slot
                    // until a terminal response; a silent socket is eventually reconnected.
                    delay(timeoutMs)
                    if (lock.withLock { pending[id] === entry } && connected) runCatching { wire.close() }
                }
            }
        }
    }

    /** Fire-and-forget frame; heartbeats and logouts expect no correlated reply. */
    suspend fun send(templateId: Int, build: ProtoWriter.() -> Unit = {}) {
        val payload = ProtoWriter().int32(Rf.TEMPLATE_ID, templateId).apply(build).toByteArray()
        sendLock.withLock {
            val finish = begin(templateId, payload)
            try {
                wire.send(frameMessage(payload))
                finish?.invoke(-1, "SENT")
            } catch (error: Exception) {
                finish?.failed(error)
                throw error
            }
        }
    }

    suspend fun login(credentials: RithmicCredentials, infraType: Int, aggregatedQuotes: Boolean? = null): ProtoMessage {
        val reply = try { request(Rt.REQUEST_LOGIN, 20_000) {
            string(Rf.TEMPLATE_VERSION, TEMPLATE_VERSION)
            string(Rf.USER, credentials.user.trim())
            string(Rf.PASSWORD, credentials.password)
            string(Rf.APP_NAME, credentials.appName)
            string(Rf.APP_VERSION, credentials.appVersion)
            string(Rf.SYSTEM_NAME, credentials.systemName.trim())
            int32(Rf.INFRA_TYPE, infraType)
            aggregatedQuotes?.let { bool(Rf.AGGREGATED_QUOTES, it) }
        } } catch (error: RithmicRemoteException) {
            throw RithmicRemoteException(error.code, redactSecret(error.message ?: "", credentials.password))
        }
        val last = reply.lastOrNull() ?: throw RithmicRemoteException("login", "Rithmic 登录没有返回结果")
        // "7" means "no data" on list replies but is a refusal on a login.
        if (last.rpCode().firstOrNull() != "0") throw RithmicRemoteException(last.rpCode().firstOrNull() ?: "login", "Rithmic 登录被拒绝：${redactSecret(last.failureMessage(), credentials.password)}")
        val interval = last.double(Rf.HEARTBEAT_INTERVAL)?.takeIf { it.isFinite() && it >= 1.0 } ?: 30.0
        heartbeatIntervalMs = (interval * 1_000).toLong()
        startHeartbeat()
        return last
    }

    private fun startHeartbeat() {
        heartbeat?.cancel()
        val period = (heartbeatIntervalMs / 2).coerceIn(2_000, 30_000)
        heartbeat = scope.launch {
            while (isActive) {
                delay(period)
                if (now() - lastInbound > heartbeatIntervalMs * 2 + 10_000) {
                    intentionallyClosed = false
                    runCatching { wire.close() }
                    return@launch
                }
                try {
                    val seconds = now() / 1_000
                    send(Rt.REQUEST_HEARTBEAT) { int32(Rf.SSBOE, seconds.toInt()); int32(Rf.USECS, ((now() - seconds * 1_000) * 1_000).toInt()) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    // A failed send can leave receive() hanging. Close the socket so the reader
                    // reports the lost connection and chart history is recovered on reconnect.
                    runCatching { wire.close() }
                    return@launch
                }
            }
        }
    }

    suspend fun close(logout: Boolean) {
        intentionallyClosed = true
        heartbeat?.cancel()
        if (logout) runCatching { withTimeoutOrNull(2_000) { send(Rt.REQUEST_LOGOUT) } }
        runCatching { wire.close() }
        reader?.cancel()
    }

    companion object {
        private const val REQUEST_RESUME = 210
        private const val RESPONSE_RESUME = 211
        /** Template version used by the R | Protocol API dev kit 0.90.0.0 samples (August 2026). */
        const val TEMPLATE_VERSION = "5.55"
    }
}
