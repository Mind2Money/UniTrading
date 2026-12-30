package com.unitrading.rithmic

import com.unitrading.broker.HistoryReplayScheduler
import com.unitrading.broker.HistoryRequestContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlin.test.*

/** A raw socket whose replies the test scripts by hand. */
private class ScriptedSocket : RithmicWireSocket {
    val inbound = Channel<ByteArray>(Channel.UNLIMITED)
    val sent = mutableListOf<ProtoMessage>()
    var closed = false
    override suspend fun send(bytes: ByteArray) { sent += unframeMessages(bytes) }
    override suspend fun receive(): ByteArray? = inbound.receiveCatching().getOrNull()
    override suspend fun close() { closed = true; inbound.close() }
    fun push(build: ProtoWriter.() -> Unit) { inbound.trySend(frameMessage(ProtoWriter().apply(build).toByteArray())) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicPlantTest {
    private suspend fun RithmicPlant.singlePrints() = checkedRequest(Rt.REQUEST_TICK_BAR_REPLAY, 45_000, { true }) {
        string(Rf.SYMBOL, "NQH7"); string(Rf.EXCHANGE, "CME")
        int32(Rf.BAR_TYPE, 1); int32(RangeBarFields.SUBTYPE, RangeBarFields.REGULAR)
        string(RangeBarFields.SPECIFIER, "1")
    }

    private fun ScriptedSocket.page(id: String? = null, fields: ProtoWriter.() -> Unit) = push {
        int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
        if (id != null) string(Rf.USER_MSG, id)
        fields()
    }

    @Test fun resumesKeyOnlyPacketsWithoutCompletingTheOriginalReplayOrConsumingAnotherSlot() = runTest {
        val socket = ScriptedSocket()
        val plant = RithmicPlant("history", socket, backgroundScope, { FAKE_TIME }, {}, {},
            HistoryReplayScheduler()).also { it.start() }
        val reply = async { plant.singlePrints() }
        runCurrent()
        val original = socket.sent.single().userMsg()!!
        socket.page(original) { int32(RangeBarFields.VOLUME, 6); string(Rf.REQUEST_KEY, "on-data") }
        socket.page(original) { string(Rf.REQUEST_KEY, "0") }
        runCurrent()
        val first = socket.sent.last()
        assertEquals(210, first.templateId)
        assertEquals("0", first.str(Rf.REQUEST_KEY))
        assertNotEquals(original, first.userMsg())
        socket.push { int32(Rf.TEMPLATE_ID, 211); string(Rf.USER_MSG, first.userMsg()!!); string(Rf.RP_CODE, "0") }
        socket.page { string(Rf.SYMBOL, "NQH7"); int32(RangeBarFields.VOLUME, 7) }
        socket.page { string(Rf.REQUEST_KEY, "0") }
        runCurrent()
        val second = socket.sent.last()
        assertNotEquals(first.userMsg(), second.userMsg())
        socket.push { int32(Rf.TEMPLATE_ID, 211); string(Rf.RP_CODE, "0") }
        runCurrent()
        assertFalse(reply.isCompleted)
        socket.page(original) { int32(RangeBarFields.VOLUME, 8) }
        socket.page { string(Rf.REQUEST_KEY, "terminal"); string(Rf.RP_CODE, "0") }
        assertEquals(listOf(6, 7, 8, null), reply.await().map { it.int(RangeBarFields.VOLUME) })
        assertEquals(listOf(206, 210, 210), socket.sent.map { it.templateId })
    }

    @Test fun failedOrStalledContinuationsReleaseTheRequestForRetry() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val plant = RithmicPlant("history", socket, backgroundScope, { FAKE_TIME }, {}, {},
            HistoryReplayScheduler()).also { it.start() }
        for (failure in listOf(211, Rt.REJECT, 207)) {
            val reply = async { plant.singlePrints() }
            runCurrent()
            val original = socket.sent.last().userMsg()!!
            socket.page(original) { string(Rf.REQUEST_KEY, "a") }
            runCurrent()
            val resume = socket.sent.last()
            assertEquals(210, resume.templateId)
            if (failure == 207) socket.page(original) { string(Rf.REQUEST_KEY, "b") }
            else socket.push {
                int32(Rf.TEMPLATE_ID, failure); string(Rf.USER_MSG, resume.userMsg()!!); string(Rf.RP_CODE, "7")
            }
            val error = assertFailsWith<RithmicRemoteException> { reply.await() }
            assertEquals(if (failure == 207) "continuation" else "7", error.code)
        }
        val retry = async { plant.singlePrints() }
        runCurrent()
        socket.page { string(Rf.RP_CODE, "0") }
        assertEquals(1, retry.await().size)
        assertEquals(listOf(206, 210, 206, 210, 206, 210, 206), socket.sent.map { it.templateId })
        assertTrue(plant.connected)
    } }

    @Test fun untaggedReplayNeverGuessesBetweenRangeAndTapeOrConsumesAnOrderReply() = runTest {
        val socket = ScriptedSocket()
        val events = mutableListOf<ProtoMessage>()
        val plant = plant(socket, events)
        val tape = async { plant.singlePrints() }
        val range = async { plant.request(Rt.REQUEST_TICK_BAR_REPLAY) {
            rangeBarIdentity("NQH7", "CME", "1")
        } }
        val orders = async { plant.request(Rt.REQUEST_SHOW_ORDERS) {} }
        runCurrent()
        val ids = socket.sent.map { it.userMsg()!! }
        socket.page { string(Rf.REQUEST_KEY, "ambiguous") }
        socket.page(ids[1]) { string(Rf.REQUEST_KEY, "range") }
        socket.page(ids[1]) { string(Rf.RP_CODE, "0") }
        assertEquals(2, range.await().size)
        socket.page(ids[2]) { string(Rf.RP_CODE, "0") }
        socket.page("stale") { string(Rf.REQUEST_KEY, "foreign") }
        socket.page { string(Rf.SYMBOL, "ESH7"); int32(RangeBarFields.VOLUME, 100) }
        socket.page { int32(Rf.BAR_TYPE, RangeBarFields.RANGE); int32(RangeBarFields.VOLUME, 200) }
        socket.page { int32(Rf.BAR_TYPE, 1); int32(RangeBarFields.VOLUME, 8) }
        socket.page { string(Rf.RP_CODE, "0") }
        assertEquals(listOf(8, null), tape.await().map { it.int(RangeBarFields.VOLUME) })
        assertFalse(orders.isCompleted)
        socket.push {
            int32(Rf.TEMPLATE_ID, Rt.RESPONSE_SHOW_ORDERS); string(Rf.USER_MSG, ids[2]); string(Rf.RP_CODE, "0")
        }
        assertEquals(1, orders.await().size)
        assertEquals(5, events.size)
        assertEquals(3, socket.sent.size)
    }

    @Test fun onlyTheFullTapeContinuesWhenTheChartPrefixReturnsAKeyForTheSameSymbol() = runTest {
        val socket = ScriptedSocket()
        val plant = plant(socket, mutableListOf())
        val spec = RithmicSpec(com.unitrading.broker.Instrument("NQH7", "NQ", "CME", 2, 25, 1_250_000),
            "CME", PriceScale(2), "NQ", null)
        val tape = async { plant.singlePrints() }
        val prefix = async { plant.request(Rt.REQUEST_TICK_BAR_REPLAY) {
            tickPrefix(spec, FAKE_TIME - 3_000, FAKE_TIME, FAKE_TIME)
        } }
        runCurrent()
        val tapeId = socket.sent.single { !it.has(Rf.USER_MAX_COUNT) }.userMsg()!!
        val prefixId = socket.sent.single { it.has(Rf.USER_MAX_COUNT) }.userMsg()!!
        socket.page(prefixId) { string(Rf.REQUEST_KEY, "truncated") }
        socket.page(tapeId) { int32(RangeBarFields.VOLUME, 7) }
        socket.page(tapeId) { string(Rf.REQUEST_KEY, "full-day") }
        socket.page(prefixId) { string(Rf.RP_CODE, "0") }
        val rows = prefix.await()
        assertEquals("truncated", rows.first().str(Rf.REQUEST_KEY))
        assertNull(tickSeconds(rows, spec, FAKE_TIME - 3_000, FAKE_TIME, emptyList()))
        assertEquals(listOf("full-day"), socket.sent.filter { it.templateId == 210 }.map { it.str(Rf.REQUEST_KEY) })
        assertFalse(tape.isCompleted)
        socket.push { int32(Rf.TEMPLATE_ID, 211); string(Rf.USER_MSG, socket.sent.last().userMsg()!!); string(Rf.RP_CODE, "0") }
        socket.page(tapeId) { int32(RangeBarFields.VOLUME, 8) }
        socket.page(tapeId) { string(Rf.RP_CODE, "0") }
        assertEquals(listOf(7, 8, null), tape.await().map { it.int(RangeBarFields.VOLUME) })
    }

    @Test fun canceledReplayRetainsItsSlotUntilTheServerFinishes() = runTest {
        val socket = ScriptedSocket()
        val scheduler = HistoryReplayScheduler()
        val plant = RithmicPlant("history", socket, backgroundScope, { FAKE_TIME }, {}, {}, scheduler).also { it.start() }
        fun replay(period: Int) = async(HistoryRequestContext { 0 }) {
            plant.request(Rt.REQUEST_TIME_BAR_REPLAY) { int32(Rf.BAR_PERIOD, period) }
        }
        val a = replay(1); val b = replay(5); val c = replay(15)
        runCurrent()
        assertEquals(2, socket.sent.size)
        val firstId = socket.sent.first().userMsg()!!
        a.cancelAndJoin(); runCurrent()
        assertEquals(2, socket.sent.size, "a local cancellation does not cancel the server replay")
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TIME_BAR_REPLAY); string(Rf.USER_MSG, firstId); string(Rf.RP_CODE, "0") }
        runCurrent()
        assertEquals(3, socket.sent.size)
        b.cancel(); c.cancel(); plant.close(logout = false)
    }
    private fun TestScope.plant(socket: ScriptedSocket, events: MutableList<ProtoMessage> = mutableListOf(), closed: MutableList<String> = mutableListOf()) =
        RithmicPlant("test", socket, backgroundScope, { FAKE_TIME }, { events += it }, { closed += it }).also { it.start() }

    @Test fun repliesAreCollectedByRequestIdUntilTheTerminalPart() = runTest {
        val socket = ScriptedSocket()
        val plant = plant(socket)
        val reply = async { plant.request(Rt.REQUEST_ACCOUNT_LIST) { string(Rf.FCM_ID, "F") } }
        runCurrent()
        val id = socket.sent.single().userMsg()!!
        assertEquals(Rt.REQUEST_ACCOUNT_LIST, socket.sent.single().templateId)
        assertEquals("F", socket.sent.single().str(Rf.FCM_ID))
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_ACCOUNT_LIST); string(Rf.USER_MSG, "other"); string(Rf.RP_CODE, "0"); string(Rf.ACCOUNT_ID, "X") }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_ACCOUNT_LIST); string(Rf.USER_MSG, id); string(Rf.RQ_HANDLER_RP_CODE, "0"); string(Rf.ACCOUNT_ID, "A") }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_ACCOUNT_LIST); string(Rf.USER_MSG, id); string(Rf.RQ_HANDLER_RP_CODE, "0"); string(Rf.ACCOUNT_ID, "B") }
        runCurrent()
        assertFalse(reply.isCompleted)
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_ACCOUNT_LIST); string(Rf.USER_MSG, id); string(Rf.RP_CODE, "0") }
        runCurrent()
        assertEquals(listOf("A", "B", null), reply.await().map { it.str(Rf.ACCOUNT_ID) })
    }

    @Test fun errorCodesRejectsAndNoDataAreDistinguished() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val plant = plant(socket)
        val failing = async { plant.request(Rt.REQUEST_NEW_ORDER) {} }
        val rejected = async { plant.request(Rt.REQUEST_SHOW_ORDERS) {} }
        val empty = async { plant.request(Rt.REQUEST_REFERENCE_DATA) {} }
        runCurrent()
        val ids = socket.sent.map { it.userMsg()!! }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_NEW_ORDER); string(Rf.USER_MSG, ids[0]); strings(Rf.RP_CODE, listOf("9", "RMS limit")) }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.REJECT); string(Rf.USER_MSG, ids[1]); strings(Rf.RP_CODE, listOf("5", "not logged in")) }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_REFERENCE_DATA); string(Rf.USER_MSG, ids[2]); strings(Rf.RP_CODE, listOf("7", "no data")) }
        runCurrent()
        val failure = assertFailsWith<RithmicRemoteException> { failing.await() }
        assertEquals("9", failure.code); assertEquals("RMS limit", failure.message)
        val reject = assertFailsWith<RithmicRemoteException> { rejected.await() }
        assertEquals("5", reject.code); assertTrue(reject.message!!.contains("not logged in"))
        assertEquals(1, empty.await().size)
    } }

    @Test fun aSilentServerTurnsTheTimeoutIntoAnUnknownResult() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val plant = plant(socket)
        val pending = async { plant.request(Rt.REQUEST_NEW_ORDER, 5_000) {} }
        advanceTimeBy(5_001); runCurrent()
        val error = assertFailsWith<RithmicRemoteException> { pending.await() }
        assertEquals("timeout", error.code)
        assertTrue(plant.connected)
    } }

    @Test fun aRefusedLoginIsAnErrorEvenWithTheNoDataCode() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val plant = plant(socket)
        val login = async { plant.login(RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY, "Rithmic Test", "u", "hunter2-secret"), RithmicEnums.INFRA_ORDER) }
        runCurrent()
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_LOGIN); string(Rf.USER_MSG, socket.sent.single().userMsg()!!); strings(Rf.RP_CODE, listOf("7", "bad password hunter2-secret for user u")) }
        runCurrent()
        val error = assertFailsWith<RithmicRemoteException> { login.await() }
        assertEquals("7", error.code)
        assertTrue(error.message!!.contains("bad password"), error.message)
        assertFalse(error.message!!.contains("hunter2"), error.message)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, socket.sent.count { it.templateId == Rt.REQUEST_HEARTBEAT })
    } }

    @Test fun loginStartsHeartbeatsAtHalfTheServerIntervalAndLogoutStopsThem() = runTest {
        val socket = ScriptedSocket()
        val plant = plant(socket)
        val login = async { plant.login(RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY, "Rithmic Test", "u", "p"), RithmicEnums.INFRA_TICKER, aggregatedQuotes = false) }
        runCurrent()
        val request = socket.sent.single()
        assertEquals(Rt.REQUEST_LOGIN, request.templateId)
        assertEquals(RithmicEnums.INFRA_TICKER, request.int(Rf.INFRA_TYPE))
        assertEquals(false, request.bool(Rf.AGGREGATED_QUOTES))
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_LOGIN); string(Rf.USER_MSG, request.userMsg()!!); string(Rf.RP_CODE, "0"); double(Rf.HEARTBEAT_INTERVAL, 20.0) }
        runCurrent()
        login.await()
        assertEquals(20_000, plant.heartbeatIntervalMs)
        advanceTimeBy(10_001); runCurrent()
        assertEquals(1, socket.sent.count { it.templateId == Rt.REQUEST_HEARTBEAT })
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, socket.sent.count { it.templateId == Rt.REQUEST_HEARTBEAT })
        plant.close(logout = true)
        assertEquals(Rt.REQUEST_LOGOUT, socket.sent.last().templateId)
        assertTrue(socket.closed)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, socket.sent.count { it.templateId == Rt.REQUEST_HEARTBEAT })
    }

    @Test fun unsolicitedFramesAreEventsAndForcedLogoutEndsTheConnection() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val events = mutableListOf<ProtoMessage>()
        val closed = mutableListOf<String>()
        val plant = plant(socket, events, closed)
        val pending = async { plant.request(Rt.REQUEST_SHOW_ORDERS) {} }
        runCurrent()
        socket.push { int32(Rf.TEMPLATE_ID, Rt.BEST_BID_OFFER); string(Rf.SYMBOL, "ESZ6") }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_HEARTBEAT) }
        socket.push { int32(Rf.TEMPLATE_ID, Rt.FORCED_LOGOUT) }
        runCurrent()
        assertEquals(listOf(Rt.BEST_BID_OFFER, Rt.FORCED_LOGOUT), events.map { it.templateId })
        assertFalse(plant.connected)
        assertTrue(closed.single().contains("强制登出"))
        val error = assertFailsWith<RithmicRemoteException> { pending.await() }
        assertEquals("closed", error.code)
    } }

    @Test fun aDroppedConnectionFailsPendingRequestsAndReportsOnce() = runTest { supervisorScope {
        val socket = ScriptedSocket()
        val closed = mutableListOf<String>()
        val plant = plant(socket, closed = closed)
        val pending = async { plant.request(Rt.REQUEST_SHOW_ORDERS) {} }
        runCurrent()
        socket.inbound.close()
        runCurrent()
        assertFailsWith<RithmicRemoteException> { pending.await() }
        assertEquals(1, closed.size)
        plant.close(logout = false)
        assertEquals(1, closed.size)
    } }
}
