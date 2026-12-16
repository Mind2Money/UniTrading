package com.unitrading.app

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

/** Only the platform credential store sees this payload. Never include it, URLs or delivery exceptions in the journal. */
@Serializable
internal class AlertDestinations(
    val smtpHost: String = "", val smtpPort: String = "465", val startTls: Boolean = false,
    val sender: String = "", val username: String = "", val password: String = "", val recipient: String = "",
    val bot: String = "", val chat: String = "", val ntfy: String = "", val ntfyToken: String = "",
    val webhook: String = "", val webhookToken: String = "",
) {
    fun valid(channel: AlertChannel, supportsUpgrade: Boolean): Boolean = when (channel) {
        AlertChannel.EMAIL -> smtpHost.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) &&
            (smtpPort.toIntOrNull() ?: 0) in 1..65535 && (!startTls || supportsUpgrade) &&
            listOf(sender, recipient).all { it.matches(Regex("[A-Za-z0-9._%+~-]+@[A-Za-z0-9.-]+")) && it.length <= 254 } &&
            password.isNotBlank() && !username.contains('\u0000') && !password.contains('\u0000')
        AlertChannel.TELEGRAM -> bot.matches(Regex("[0-9]+:[A-Za-z0-9_-]+")) && chat.matches(Regex("-?[0-9]+|@[A-Za-z0-9_]+"))
        AlertChannel.NTFY -> secureAddress(ntfy) && ntfy.substringAfter("://").substringAfter('/', "").isNotBlank() && validToken(ntfyToken)
        AlertChannel.WEBHOOK -> secureAddress(webhook) && validToken(webhookToken)
        else -> true
    }
    private fun validToken(token: String) = token.all { it.code in 33..126 }
    private fun secureAddress(value: String): Boolean = runCatching {
        value.startsWith("https://") && value.none { it.isWhitespace() || it < ' ' || it == '\\' || it == '#' } &&
            Url(value).let { it.protocol == URLProtocol.HTTPS && it.host.isNotBlank() && it.user == null && it.password == null }
    }.getOrDefault(false)
}

interface NativeMailSocket {
    fun responseLine(): String?
    fun sendData(data: String): Boolean
    fun negotiateTls(): Boolean
    fun disconnectMail()
}

class AlertPlatform(
    internal val vault: CredentialStore?,
    internal val mail: (String, Int, Boolean) -> NativeMailSocket?,
    internal val startTls: Boolean,
    internal val notify: suspend (String, String) -> Boolean,
)

internal data class AlertEnvelope(
    val id: String, val title: String, val body: String, val symbol: String, val time: Long, val price: String,
    val condition: String, val frameSeconds: Int, val test: Boolean = false,
)

internal fun interface AlertPost {
    suspend fun post(url: String, token: String, body: String, json: Boolean): Boolean
}

/** One attempt per destination. Don't follow a redirect carrying a webhook secret or resend an ambiguous POST. */
internal class AlertHttp : AlertPost {
    private val client = HttpClient {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 12_000; connectTimeoutMillis = 6_000; socketTimeoutMillis = 8_000 }
    }
    override suspend fun post(url: String, token: String, body: String, json: Boolean): Boolean =
        client.preparePost(url) {
            contentType(if (json) ContentType.Application.Json else ContentType.Text.Plain.withParameter("charset", "UTF-8"))
            if (token.isNotBlank()) bearerAuth(token)
            setBody(body)
        }.execute { it.status.isSuccess() }
    fun close() = client.close()
}

internal suspend fun deliverAlert(channel: AlertChannel, addresses: AlertDestinations, event: AlertEnvelope,
    platform: AlertPlatform?, http: () -> AlertPost): Boolean {
    if (!addresses.valid(channel, platform?.startTls == true)) return false
    val text = "${event.title}\n${event.body}"
    return when (channel) {
        AlertChannel.SYSTEM -> platform?.notify?.invoke(event.title, event.body) == true
        AlertChannel.EMAIL -> withContext(Dispatchers.IO) {
            val socket = platform?.mail?.invoke(addresses.smtpHost, addresses.smtpPort.toInt(), addresses.startTls)
                ?: return@withContext false
            try { sendMail(socket, addresses, event) } finally { socket.disconnectMail() }
        }
        AlertChannel.TELEGRAM -> http().post("https://api.telegram.org/bot${addresses.bot}/sendMessage", "",
            buildJsonObject { put("chat_id", addresses.chat); put("text", text) }.toString(), true)
        AlertChannel.NTFY -> http().post(addresses.ntfy, addresses.ntfyToken, text, false)
        AlertChannel.WEBHOOK -> http().post(addresses.webhook, addresses.webhookToken, buildJsonObject {
            put("id", event.id); put("test", event.test); put("symbol", event.symbol); put("interval_seconds", event.frameSeconds)
            put("time_ms", event.time); put("price", event.price); put("condition", event.condition)
            put("title", event.title); put("message", event.body)
        }.toString(), true)
        else -> error("Local channel")
    }
}

/** AUTH is sent only inside verified TLS. Replies may be multiline, and no server-supplied text reaches the UI. */
internal fun sendMail(socket: NativeMailSocket, config: AlertDestinations, event: AlertEnvelope): Boolean {
    require(config.valid(AlertChannel.EMAIL, true))
    fun encode(s: String) = Base64.encode(s.encodeToByteArray())
    fun reply(vararg accepted: Int): String {
        val response = mutableListOf<String>()
        repeat(64) {
            val line = checkNotNull(socket.responseLine())
            check(line.length in 3..2048 && (line.take(3).toIntOrNull() ?: -1) in accepted)
            response += line
            if (line.getOrNull(3) != '-') return response.joinToString("\n").uppercase()
        }
        error("Invalid reply")
    }
    fun command(value: String, vararg accepted: Int): String {
        check(socket.sendData(value + "\r\n"))
        return reply(*accepted)
    }
    reply(220)
    var capabilities = command("EHLO [127.0.0.1]", 250)
    if (config.startTls) {
        check("STARTTLS" in capabilities)
        command("STARTTLS", 220)
        check(socket.negotiateTls())
        capabilities = command("EHLO [127.0.0.1]", 250)
    }
    val auth = capabilities.lines().firstOrNull { it.drop(4).startsWith("AUTH ") }.orEmpty().split(' ')
    val user = config.username.ifBlank { config.sender }
    when {
        "LOGIN" in auth -> {
            command("AUTH LOGIN", 334)
            command(encode(user), 334)
            command(encode(config.password), 235)
        }
        "PLAIN" in auth -> command("AUTH PLAIN " + encode("\u0000$user\u0000${config.password}"), 235)
        else -> error("Unsupported authentication")
    }
    command("MAIL FROM:<${config.sender}>", 250)
    command("RCPT TO:<${config.recipient}>", 250, 251)
    command("DATA", 354)
    // Fold only at a code point boundary, keeping each MIME encoded-word under 75 characters.
    val words = mutableListOf<String>()
    var part = ""
    for (char in event.title) {
        if (part.length >= 14 && !char.isLowSurrogate()) { words += part; part = "" }
        part += char
    }
    words += part
    val subject = words.joinToString("\r\n ") { "=?UTF-8?B?${encode(it)}?=" }
    val data = listOf("From: <${config.sender}>", "To: <${config.recipient}>", "Subject: $subject",
        "MIME-Version: 1.0", "Content-Type: text/plain; charset=utf-8", "Content-Transfer-Encoding: base64", "",
        encode(event.body).chunked(76).joinToString("\r\n"), ".").joinToString("\r\n")
    command(data, 250)
    runCatching { socket.sendData("QUIT\r\n") }
    return true
}
