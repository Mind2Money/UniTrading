package com.unitrading.cloud

import com.unitrading.chart.pine.enableLicenses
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
            val layout = op == "cme-calendar" || op == "subaccount-aliases" || op == "drawing-templates" || op.startsWith("layout-") || op.startsWith("pine-")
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
            if (code != 200) throw CloudFailure(code)
            val limit = when {
                op == "cme-calendar" -> 2 * 1024 * 1024
                layout || op == "devices" -> CloudArchive.LIMIT
                else -> 256
            }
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

internal data class RemoteLayout(val title: String, val rev: String, val date: Long, val bytes: Int, val caption: String,
    val code: String = "", val favorite: Boolean = false, val history: Int = 0) {
    val query get() = "?name=" + escape(title) + "&rev=" + rev
}
internal data class LayoutVersion(val rev: String, val date: Long, val bytes: Int)
internal data class CommunityDevice(val id: String, val platform: String, val seen: Long, val current: Boolean)
internal class ChangeRequired : IOException()

/** The session lives in the Android ViewModel only. No persistent login or polling. */
internal class CommunityClient(private val transport: CommunityTransport) {
    @Volatile private var session: String? = null
    @Volatile private var epoch = 0L
    val pine = com.unitrading.ui.CommunityPine({ if (session == null) null else epoch }) { expected, op, data ->
        val key = session
        if (key == null || epoch != expected) throw com.unitrading.ui.PineHttpError(401)
        try { resolveMedia(op,transport.post(op, key, data)) }
        catch (failure: CloudFailure) {
            if (failure.status == 401 && session == key) clear()
            throw com.unitrading.ui.PineHttpError(failure.status)
        }
    }.enableLicenses()
    @Volatile var user = ""
        private set
    fun sessionId() = if (session != null) epoch else null
    val drawingTemplates = com.unitrading.chart.drawing.AccountDrawingTemplates(::sessionId) { expected, body ->
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val key = session
            if (key == null || epoch != expected) throw com.unitrading.chart.drawing.TemplateFailure(401)
            try { transport.post("drawing-templates",key,body) }
            catch (failure: CloudFailure) {
                if (failure.status == 401 && session == key && epoch == expected) clear()
                throw com.unitrading.chart.drawing.TemplateFailure(failure.status)
            }
        }
    }
    private val revision = Regex("[a-f0-9]{24}")
    private val shareCode = Regex("[a-zA-Z0-9_-]{32}")

    fun authenticate(name: String, password: String, register: Boolean = false, replacement: String? = null) {
        require(!register && session == null)
        require((name == "007" || name.matches(Regex("[A-Za-z0-9_]{4,32}"))) && password.length in 1..128)
        val body = ("name=" + escape(name) + "&password=" + escape(password) + "&platform=android" +
            (replacement?.let { "&new_password=" + escape(it) } ?: "")).encodeToByteArray()
        val response = try {
            transport.post(if (replacement == null) "login" else "activate", null, body).decodeToString()
        } finally { body.fill(0) }
        if (response == "CHANGE_REQUIRED") throw ChangeRequired()
        require(response.matches(Regex("[A-Za-z0-9_-]{43}")))
        epoch++
        session = response
        synchronized(this) { attempts.clear(); cached = null }
        user = name
    }
    fun logout() {
        val token = session
        clear()
        if (token != null) transport.post("logout", token, byteArrayOf())
    }
    fun clear() { user = ""; session = null; epoch++; cached = null }
    fun aliases(generation: Long, body: ByteArray): ByteArray {
        val token = checkNotNull(session)
        check(generation == epoch)
        return transport.post("subaccount-aliases",token,body).also { check(generation == epoch && token == session) }
    }
    private fun call(op: String, body: ByteArray = byteArrayOf()): ByteArray =
        transport.post("layout-$op", checkNotNull(session), body)
    fun devices(): List<CommunityDevice> {
        val data = transport.post("devices", checkNotNull(session), byteArrayOf()).decodeToString()
        require(data.startsWith("UTD1\n"))
        return data.drop(5).lines().filter { it.isNotBlank() }.map {
            val f = it.split('\t')
            require(f.size == 5 && revision.matches(f[0]) && f[4] in setOf("0","1"))
            CommunityDevice(f[0], f[1], f[3].toLong(), f[4] == "1")
        }.also { require(it.count { device -> device.current } == 1) }
    }
    fun revoke(device: CommunityDevice) {
        require(!device.current && revision.matches(device.id))
        check(transport.post("device-revoke", checkNotNull(session), "id=${device.id}".encodeToByteArray()).decodeToString() == "OK")
    }
    fun favorite(item: RemoteLayout): RemoteLayout {
        val value = if (item.favorite) "0" else "1"
        check(call("favorite" + item.query + "&on=" + value).decodeToString() == value)
        return item.copy(favorite = !item.favorite)
    }
    fun share(item: RemoteLayout): RemoteLayout {
        val enable = item.code.isEmpty()
        val result = call((if (enable) "share" else "unshare") + item.query).decodeToString()
        require(if (enable) shareCode.matches(result) else result == "OFF")
        return item.copy(code = if (enable) result else "")
    }
    fun importShared(code: String): CloudArchive {
        require(shareCode.matches(code))
        return CloudArchive.decode(call("import",code.encodeToByteArray())).sharedChart()
    }
    fun history(item: RemoteLayout): List<LayoutVersion> {
        val data = call("history" + item.query).decodeToString()
        require(data.startsWith("UTH1\n"))
        return data.drop(5).lines().filter { it.isNotBlank() }.map {
            val f = it.split('\t')
            require(f.size == 3 && revision.matches(f[0]))
            LayoutVersion(f[0], f[1].toLong(), f[2].toInt())
        }.also { require(it.size <= 3) }
    }
    fun restore(item: RemoteLayout, version: LayoutVersion) {
        require(revision.matches(version.rev))
        require(revision.matches(call("restore" + item.query + "&source=" + version.rev).decodeToString()))
    }
    fun change(item: RemoteLayout, dest: String, rename: Boolean): String {
        require(dest.matches(CloudArchive.name) && dest != item.title)
        return call((if (rename) "rename" else "copy") + item.query + "&dest=" + escape(dest))
            .decodeToString().also { require(revision.matches(it)) }
    }
    fun delete(item: RemoteLayout) {
        check(call("delete" + item.query).decodeToString() == "DELETED")
    }
    fun list(): List<RemoteLayout> {
        val index = call("index").decodeToString(throwOnInvalidSequence = true)
        require(index.startsWith("UT4\n"))
        return index.drop(4).lineSequence().filter { it.isNotBlank() }.map {
            val f = it.split('\t')
            require(f[0].matches(CloudArchive.name) && f[1].matches(revision))
            RemoteLayout(f[0], f[1], f[2].toLong(), f[3].toInt(), f.getOrNull(4).orEmpty().take(96),
                f.getOrNull(5).orEmpty().also { code -> require(code.isEmpty() || shareCode.matches(code)) },
                f.getOrNull(6) == "1", f.getOrNull(7)?.toInt() ?: 0)
        }.take(21).toList().also { require(it.size <= 20 && it.distinctBy { r -> r.title }.size == it.size) }
    }
    private data class Cached(val epoch: Long, val title: String, val rev: String, val archive: CloudArchive)
    @Volatile private var cached: Cached? = null
    fun download(item: RemoteLayout): CloudArchive {
        val generation = checkNotNull(sessionId())
        val token = checkNotNull(session)
        val hit = cached?.takeIf { it.epoch == generation && it.title == item.title && it.rev == item.rev }
        val data = transport.post("layout-get" + item.query + (if (hit != null) "&cached=" + item.rev else ""),token,byteArrayOf())
        check(generation == epoch && token == session)
        if (hit != null && data.contentEquals("UNCHANGED".encodeToByteArray())) return hit.archive
        val archive = CloudArchive.decode(data)
        check(generation == epoch && token == session)
        if (archive.files.values.sumOf { it.length.toLong() } <= 1_000_000L)
            cached = Cached(generation,item.title,item.rev,archive)
        return archive
    }
    private val attempts = ArrayDeque<Long>()
    @Synchronized private fun reserve(now: Long = System.nanoTime()) {
        while (attempts.isNotEmpty() && now - attempts.first() >= 60_000_000_000L) attempts.removeFirst()
        if (attempts.size >= 2) throw CloudFailure(429)
        attempts.addLast(now)
    }
    fun save(title: String, expected: String, archive: CloudArchive, generation: Long = epoch, immediate: Boolean = false,
             authorized: () -> Boolean = { true }): String {
        val token = checkNotNull(session)
        check(generation == epoch)
        require(title.matches(CloudArchive.name) && (expected.isEmpty() || revision.matches(expected)))
        val bytes = archive.encode()
        val item = RemoteLayout(title, expected, 0, bytes.size, "")
        val prefs = CloudArchive.json.decodeFromString<com.unitrading.app.ChartPreferences>(archive.files.getValue(CloudArchive.PREF))
        val seconds = prefs.lastTimeframe?.seconds ?: 60
        val caption = prefs.lastSymbols.values.firstOrNull()?.let {
            it + ", " + (if (seconds % 60 == 0) (seconds / 60).toString() else "${seconds}s")
        }.orEmpty()
        check(authorized() && generation == epoch && token == session)
        if (immediate) { require(expected.isNotEmpty()); reserve() }
        val route = if (immediate) "layout-save-now" else "layout-save"
        return transport.post(route + item.query + "&v=3&caption=" + escape(caption),token,bytes)
            .decodeToString().also { check(generation == epoch && token == session); require(revision.matches(it)) }
    }
}
