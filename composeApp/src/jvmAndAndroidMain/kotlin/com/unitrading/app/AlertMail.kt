package com.unitrading.app

import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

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
        val input = socket.getInputStream()
        val line = StringBuilder()
        while (line.length < 2048) {
            when (val byte = input.read()) {
                -1 -> return null
                10 -> return line.toString().removeSuffix("\r")
                else -> line.append(byte.toChar())
            }
        }
        return null
    }

    override fun sendData(data: String): Boolean {
        socket.getOutputStream().apply { write(data.encodeToByteArray()); flush() }
        return true
    }
    override fun disconnectMail() = socket.close()
}
