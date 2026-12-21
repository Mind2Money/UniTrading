package com.unitrading.cloud

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal fun escape(value: String): String = URLEncoder.encode(value, "UTF-8")
internal class CloudFailure(val status: Int) : IOException()
internal fun interface CommunityTransport {
    fun post(op: String, session: String?, data: ByteArray): ByteArray
}

internal object CommunityHttp : CommunityTransport {
    override fun post(op: String, session: String?, data: ByteArray): ByteArray {
        val con = URL("https://unitrading.online/ut/v1/$op").openConnection() as HttpURLConnection
        try {
            val layout = op.startsWith("layout-")
            con.instanceFollowRedirects = false
            con.requestMethod = "POST"
            con.connectTimeout = 9000
            con.readTimeout = if (layout) 35000 else 12000
            con.useCaches = false
            con.setRequestProperty("Content-Type", if (layout) "application/octet-stream" else "application/x-www-form-urlencoded; charset=UTF-8")
            if (session != null) con.setRequestProperty("Authorization", "Bearer $session")
            con.doOutput = true
            con.setFixedLengthStreamingMode(data.size)
            con.outputStream.use { it.write(data) }
            val code = con.responseCode
            if (code != 200 && !(op == "register" && code == 201)) throw CloudFailure(code)
            val limit = if (layout) CloudArchive.LIMIT else 256
            require(con.contentLengthLong <= limit)
            con.inputStream.use { input ->
                val sink = ByteArrayOutputStream()
                val buffer = ByteArray(16384)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(read <= limit - sink.size())
                    sink.write(buffer, 0, read)
                }
                return sink.toByteArray()
            }
        } finally { con.disconnect() }
    }
}

internal data class RemoteLayout(val title: String, val rev: String, val date: Long, val bytes: Int, val caption: String) {
    val query get() = "?name=" + escape(title) + "&rev=" + rev
}

/** Session is only kept by the Android ViewModel. No disk login or background requests. */
internal class CommunityClient(private val transport: CommunityTransport) {
    private var session: String? = null
    var user = ""
        private set
    private val revision = Regex("[a-f0-9]{24}")

    fun authenticate(name: String, password: String, register: Boolean) {
        require(name.matches(Regex("[A-Za-z0-9_]{4,32}")) && password.isNotEmpty() && password.length <= 128)
        val body = ("name=" + escape(name) + "&password=" + escape(password)).encodeToByteArray()
        val response = try {
            transport.post(if (register) "register" else "login", null, body).decodeToString()
        } finally { body.fill(0) }
        if (register) return require(response == "CREATED")
        require(response.matches(Regex("[A-Za-z0-9_-]{43}")))
        session = response
        user = name
    }
    fun logout() {
        val token = session
        clear()
        if (token != null) transport.post("logout", token, byteArrayOf())
    }
    fun clear() { user = ""; session = null }
    private fun call(op: String, body: ByteArray = byteArrayOf()): ByteArray =
        transport.post("layout-$op", checkNotNull(session), body)
    fun list(): List<RemoteLayout> {
        val index = call("index").decodeToString(throwOnInvalidSequence = true)
        require(index.startsWith("UT4\n"))
        return index.drop(4).lineSequence().filter { it.isNotBlank() }.map {
            val f = it.split('\t')
            require(f[0].matches(CloudArchive.name) && f[1].matches(revision))
            RemoteLayout(f[0], f[1], f[2].toLong(), f[3].toInt(), f.getOrNull(4).orEmpty().take(96))
        }.take(21).toList().also { require(it.size <= 20 && it.distinctBy { r -> r.title }.size == it.size) }
    }
    fun download(item: RemoteLayout) = CloudArchive.decode(call("get" + item.query))
    fun save(title: String, expected: String, archive: CloudArchive): String {
        require(title.matches(CloudArchive.name) && (expected.isEmpty() || revision.matches(expected)))
        val bytes = archive.encode()
        val item = RemoteLayout(title, expected, 0, bytes.size, "")
        val prefs = CloudArchive.json.decodeFromString<com.unitrading.app.ChartPreferences>(archive.files.getValue(CloudArchive.PREF))
        val seconds = prefs.lastTimeframe?.seconds ?: 60
        val caption = prefs.lastSymbols.values.firstOrNull()?.let {
            it + ", " + (if (seconds % 60 == 0) (seconds / 60).toString() else "${seconds}s")
        }.orEmpty()
        return call("save" + item.query + "&v=3&caption=" + escape(caption), bytes).decodeToString().also { require(revision.matches(it)) }
    }
}
