package com.unitrading.app

import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.UnknownHostException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory

internal actual fun Throwable.failedBeforeAlertPost() =
    this is UnknownHostException || this is ConnectException || this is NoRouteToHostException

/** Port 465 uses TLS from the first byte. A STARTTLS connection cannot send credentials until the upgrade succeeds. */
class AlertMail(private val host: String, private val port: Int, startTls: Boolean) : NativeMailSocket {
    private var socket = Socket()

    init {
        try {
            socket.connect(InetSocketAddress(host, port), 6_000)
            socket.soTimeout = 8_000
            if (!startTls) negotiateTls()
        } catch (error: Exception) {
            socket.close()
            if (error is IOException && error !is SSLException) throw RetryAlert()
            throw error
        }
    }

    override fun negotiateTls(): Boolean {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(socket, host, port, true) as SSLSocket
        socket = tls
        tls.soTimeout = 8_000
        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        tls.startHandshake()
        return true
    }

    override fun responseLine(): String? {
        try {
            val input = socket.getInputStream()
            val line = StringBuilder()
            while (line.length < 2048) {
                when (val byte = input.read()) {
                    -1 -> return null
                    10 -> return line.toString().removeSuffix("\r")
                    else -> line.append(byte.toChar())
                }
            }
        } catch (_: IOException) { return null }
        return null
    }

    override fun sendData(data: String): Boolean = try {
        socket.getOutputStream().apply { write(data.encodeToByteArray()); flush() }
        true
    } catch (_: IOException) { false }
    override fun disconnectMail() = socket.close()
}
