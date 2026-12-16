package com.unitrading.app

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.*

class AlertDeliveryTest {
    private val event = AlertEnvelope("id-1", "测试警报", "消息\n\"价格\" 100", "TEST", 321, "100.00", "UP", 300)
    private val settings = AlertDestinations("smtp.example.org", "465", false, "me@example.org", "", "fixture-only",
        "me@example.org", "123:fakeToken", "-1234", "https://push.example.org/topic", "push-key",
        "https://alerts.example.org/hook", "hook-key")

    @Test fun providerPayloadsUseSeparateCredentialsAndDoNotExposeAccountInformation() = runTest {
        val calls = mutableListOf<List<String>>()
        val target = AlertPost { url, secret, body, json ->
            calls += listOf(url, secret, body, json.toString())
            true
        }
        listOf(AlertChannel.TELEGRAM, AlertChannel.NTFY, AlertChannel.WEBHOOK).forEach {
            assertTrue(deliverAlert(it, settings, event, null) { target })
        }
        assertEquals("https://api.telegram.org/bot123:fakeToken/sendMessage", calls[0][0])
        assertEquals("", calls[0][1])
        assertEquals("-1234", Json.parseToJsonElement(calls[0][2]).jsonObject["chat_id"]?.jsonPrimitive?.content)
        assertEquals(listOf(settings.ntfy, "push-key", "测试警报\n消息\n\"价格\" 100", "false"), calls[1])
        assertEquals(settings.webhook, calls[2][0])
        assertEquals("hook-key", calls[2][1])
        val webhook = Json.parseToJsonElement(calls[2][2]).jsonObject
        assertEquals("false", webhook["test"]?.jsonPrimitive?.content)
        assertEquals("id-1", webhook["id"]?.jsonPrimitive?.content)
        assertEquals("100.00", webhook["price"]?.jsonPrimitive?.content)
        assertEquals(event.body, webhook["message"]?.jsonPrimitive?.content)
        assertFalse(calls.any { "fixture-only" in it[2] || "hook-key" in it[2] || "push-key" in it[2] })
    }
    @Test fun unsafeOrIncompleteConfigurationsAreRejected() {
        listOf("http://example.org/hook", "https://name:secret@example.org", "https://example.org\nHeader: X", "file:///tmp/x").forEach {
            assertFalse(AlertDestinations(webhook = it).valid(AlertChannel.WEBHOOK, true))
        }
        assertFalse(AlertDestinations(ntfy = "https://example.org").valid(AlertChannel.NTFY, true))
        assertFalse(AlertDestinations(bot = "123:bad/../", chat = "1").valid(AlertChannel.TELEGRAM, true))
        assertFalse(AlertDestinations(smtpHost = "mail", sender = "a@b", recipient = "x@y\r\nBcc: y@z", password = "a").valid(AlertChannel.EMAIL, true))
    }
    private class FakeMail(vararg lines: String) : NativeMailSocket {
        val input = lines.iterator()
        val sent = mutableListOf<String>()
        var upgraded = false
        override fun responseLine() = if (input.hasNext()) input.next() else null
        override fun sendData(data: String): Boolean { sent += data; return true }
        override fun negotiateTls(): Boolean { upgraded = true; return true }
        override fun disconnectMail() {}
    }
    @Test fun mailIsUtf8AndAcceptsMultilineSmtp() {
        val socket = FakeMail("220 example", "250-test", "250 AUTH LOGIN PLAIN", "334 name", "334 password",
            "235 ok", "250 sender", "251 forward", "354 continue", "250 accepted")
        assertTrue(sendMail(socket, settings, event))
        assertEquals("AUTH LOGIN\r\n", socket.sent[1])
        assertTrue(socket.sent.any { "Subject: =?UTF-8?B?" in it && Base64.encode(event.body.encodeToByteArray()) in it && it.endsWith("\r\n.\r\n") })
    }
    @Test fun smtpRetriesTemporaryRejectionsButNeverReplaysALostFinalReply() {
        val replies = arrayOf("220 ready", "250 AUTH PLAIN", "235 ok", "250 ok", "250 ok", "354 proceed")
        assertFailsWith<RetryAlert> { sendMail(FakeMail("421 busy"), settings, event) }
        assertFailsWith<RetryAlert> { sendMail(FakeMail("220 ready"), settings, event) }
        assertFailsWith<RetryAlert> { sendMail(FakeMail(*replies, "451 try later"), settings, event) }
        assertFailsWith<AlertUnconfirmed> { sendMail(FakeMail(*replies), settings, event) }
        assertFailsWith<IllegalStateException> {
            sendMail(FakeMail("220 ready", "250 AUTH PLAIN", "535 invalid credentials"), settings, event)
        }
    }
    @Test fun httpRetriesAreLimitedToTemporaryRejectionsAndRespectTheServerDelay() {
        assertTrue(acceptAlertResponse(202, null))
        for (status in listOf(301, 400, 401, 403, 404, 500, 504)) assertFalse(acceptAlertResponse(status, null))
        for (status in listOf(408, 429, 503)) assertFailsWith<RetryAlert> { acceptAlertResponse(status, null) }
        assertEquals(7_000L, assertFailsWith<RetryAlert> { acceptAlertResponse(429, "7") }.afterMillis)
        for (delay in listOf("99999999999999999999", "invalid", "-1", "120"))
            assertFalse(acceptAlertResponse(503, delay))
    }
    @Test fun upgradeBeforeCredentialsAndNoPlaintextFallback() {
        val config = AlertDestinations("smtp.example.org", "587", true, "a@example.org", "", "not-a-real-password", "b@example.org")
        assertFalse(config.valid(AlertChannel.EMAIL, false))
        val unsupported = FakeMail("220 example", "250 AUTH LOGIN")
        assertFails { sendMail(unsupported, config, event) }
        assertTrue(unsupported.sent.single().startsWith("EHLO"))
        val socket = FakeMail("220 example", "250 STARTTLS", "220 go", "250 AUTH PLAIN", "235 ok", "250 ok",
            "250 ok", "354 ok", "250 ok")
        assertTrue(sendMail(socket, config, event))
        assertTrue(socket.upgraded)
        assertEquals("STARTTLS\r\n", socket.sent[1])
        assertTrue(socket.sent[2].startsWith("EHLO"))
        assertTrue(socket.sent[3].startsWith("AUTH PLAIN"))
    }
}
