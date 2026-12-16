package com.unitrading.app

import com.unitrading.broker.createBrokerHttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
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

/** Only explicit temporary rejections and failures before submission are safe to retry. */
internal class RetryAlert(val afterMillis: Long = 0) : Exception()
internal class AlertUnconfirmed : Exception()
internal expect fun Throwable.failedBeforeAlertPost(): Boolean
internal data class AlertDeliveryFailure(val id: String, val symbol: String, val channel: AlertChannel, val reason: String)

internal fun acceptAlertResponse(status: Int, retryAfter: String?): Boolean {
    if (status in 200..299) return true
    if (status !in listOf(408, 429, 503)) return false
    // A date (or a delay beyond the delivery window) must never turn into an immediate retry.
    val seconds = if (retryAfter == null) 0L else retryAfter.trim().toLongOrNull() ?: return false
    if (seconds !in 0L..60L) return false
    throw RetryAlert(seconds * 1000L)
}

/** One HTTP attempt. Do not follow redirects carrying secrets or replay a POST with a lost reply. */
internal class AlertHttp : AlertPost {
    private val client = createBrokerHttpClient {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 12_000; connectTimeoutMillis = 6_000; socketTimeoutMillis = 8_000 }
    }
    override suspend fun post(url: String, token: String, body: String, json: Boolean): Boolean = try {
        val payload = body.encodeToByteArray()
        client.preparePost(url) {
            if (token.isNotBlank()) bearerAuth(token)
            // A channel body is one-shot on OkHttp. Only the alert worker may schedule another POST.
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentType = if (json) ContentType.Application.Json else
                    ContentType.Text.Plain.withParameter("charset", "UTF-8")
                override val contentLength = payload.size.toLong()
                override fun readFrom() = ByteReadChannel(payload)
            })
        }.execute { acceptAlertResponse(it.status.value, it.headers[HttpHeaders.RetryAfter]) }
    } catch (_: ConnectTimeoutException) {
        throw RetryAlert()
    } catch (_: HttpRequestTimeoutException) {
        throw AlertUnconfirmed()
    } catch (_: SocketTimeoutException) {
        throw AlertUnconfirmed()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        if (error.failedBeforeAlertPost()) throw RetryAlert()
        throw error
    }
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
            try { sendMail(socket, addresses, event) } finally { runCatching { socket.disconnectMail() } }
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
    var submitted = false
    fun lostConnection(): Nothing = if (submitted) throw AlertUnconfirmed() else throw RetryAlert()
    fun reply(vararg accepted: Int): String {
        val response = mutableListOf<String>()
        repeat(64) {
            val line = socket.responseLine() ?: lostConnection()
            val code = line.take(3).toIntOrNull()
            if (code != null && code in 400..499) throw RetryAlert()
            check(line.length in 3..2048 && code != null && code in accepted)
            response += line
            if (line.getOrNull(3) != '-') return response.joinToString("\n").uppercase()
        }
        error("Invalid reply")
    }
    fun command(value: String, vararg accepted: Int): String {
        if (!socket.sendData(value + "\r\n")) lostConnection()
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
    submitted = true
    command(data, 250)
    runCatching { socket.sendData("QUIT\r\n") }
    return true
}
