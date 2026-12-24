package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** The network and file half of an update, the same on the desktop and on Android. */
object ReleaseTransfer {
    private const val UserAgent = "UniTrading-update"
    private const val MaxMetadataBytes = 1 shl 20

    /** Release files redirect from GitHub to its own download hosts, and nowhere else. */
    fun allowedAddress(url: String): Boolean = runCatching {
        val address = URI(url)
        val host = address.host.orEmpty().lowercase()
        address.scheme == "https" && address.userInfo == null && (host == "api.github.com" || host == "github.com" || host.endsWith(".githubusercontent.com"))
    }.getOrDefault(false)

    private fun connect(url: String, accept: String): HttpURLConnection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 30_000
        useCaches = false
        setRequestProperty("User-Agent", UserAgent)
        setRequestProperty("Accept", accept)
    }

    /** GitHub's JSON for the latest release, read anonymously. */
    fun latestRelease(): String {
        val connection = try { connect(LatestReleaseUrl, "application/vnd.github+json") } catch (cause: IOException) { throw UpdateFailure("UPDATE_UNAVAILABLE", "Cannot reach GitHub", cause) }
        try {
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            val status = try { connection.responseCode } catch (cause: IOException) { throw UpdateFailure("UPDATE_UNAVAILABLE", "Cannot reach GitHub", cause) }
            when {
                status == 429 || status == 403 && (connection.getHeaderField("Retry-After") != null || connection.getHeaderField("X-RateLimit-Remaining") == "0") ->
                    throw UpdateFailure("UPDATE_RATE_LIMITED", "GitHub answered $status")
                status == 404 -> throw UpdateFailure("UPDATE_NOT_PUBLIC", "GitHub lists no release")
                status != 200 -> throw UpdateFailure("UPDATE_UNAVAILABLE", "GitHub answered $status")
            }
            return try {
                connection.inputStream.use { stream ->
                    // InputStream.readNBytes only exists from Android 13.
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(1 shl 13)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        bytes.write(buffer, 0, read)
                        if (bytes.size() > MaxMetadataBytes) throw UpdateFailure("UPDATE_INVALID", "The release data is too large")
                    }
                    bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
                }
            } catch (cause: IOException) { throw UpdateFailure("UPDATE_UNAVAILABLE", "The release data did not arrive", cause) }
            catch (cause: CharacterCodingException) { throw UpdateFailure("UPDATE_INVALID", "The release data is not text", cause) }
        } finally { connection.disconnect() }
    }

    /** No credentials, no cookies, and each redirect checked before it is followed. */
    private fun openAddress(url: String): InputStream = request(url, null, 0)

    /** Only a complete, correctly addressed interval can be used to reconstruct an entry. */
    internal fun matchesRange(status: Int, header: String?, length: Long, span: LongRange, size: Long): Boolean =
        status == 206 && header == "bytes ${span.first}-${span.last}/$size" &&
            (length == -1L || length == span.last - span.first + 1)

    fun openRange(release: ReleasePackage, span: LongRange): InputStream {
        require(!span.isEmpty() && span.first >= 0 && span.last < release.bytes)
        // Use the public asset route first to avoid one REST API call per changed file.
        return open(release.copy(urls = release.urls.asReversed())) { request(it, span, release.bytes) }
    }

    private fun request(url: String, span: LongRange?, size: Long): InputStream {
        var address = url
        repeat(6) {
            if (!allowedAddress(address)) throw UpdateFailure("UPDATE_DOWNLOAD", "Download address refused")
            val connection = connect(address, "application/octet-stream")
            var handedOff = false
            try {
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (span != null) connection.setRequestProperty("Range", "bytes=${span.first}-${span.last}")
                val status = connection.responseCode
                if (if (span == null) status == 200 else matchesRange(status, connection.getHeaderField("Content-Range"),
                    connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1, span, size)) {
                    return connection.inputStream.also { handedOff = true }
                }
                val next = connection.getHeaderField("Location")
                if (status !in 300..399 || next == null) throw UpdateFailure("UPDATE_DOWNLOAD", "Download answered $status")
                address = URI(address).resolve(next).toString()
            } finally {
                if (!handedOff) connection.disconnect()
            }
        }
        throw UpdateFailure("UPDATE_DOWNLOAD", "Too many download redirects")
    }

    /** The first of the package's addresses that answers. */
    fun open(release: ReleasePackage, attempt: (String) -> InputStream = ::openAddress): InputStream {
        var failure: Exception? = null
        for (url in release.urls) {
            try { return attempt(url) }
            catch (problem: UpdateFailure) { failure = problem }
            catch (problem: IOException) { failure = problem }
        }
        throw UpdateFailure("UPDATE_DOWNLOAD", "No download address answered", failure)
    }

    /** Stores the download; a wrong size or SHA-256 leaves nothing usable behind. */
    fun download(source: InputStream, file: File, release: ReleasePackage, alive: () -> Boolean, progress: (Long) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        source.use { input -> file.outputStream().use { output ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                if (!alive()) throw CancellationException("Update cancelled")
                val read = input.read(buffer)
                if (read < 0) break
                received += read
                if (received > release.bytes) throw UpdateFailure("UPDATE_CORRUPT", "The download exceeds the published size")
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
                progress(received)
            }
        } }
        if (received != release.bytes) throw UpdateFailure("UPDATE_DOWNLOAD", "The download ended at $received of ${release.bytes} bytes")
        if (digest.digest().joinToString("") { "%02x".format(it) } != release.sha256) throw UpdateFailure("UPDATE_CORRUPT", "The download does not match the published SHA-256")
    }
}

/** What differs per platform: which file of a release is ours, where it goes and how it gets installed. */
interface UpdateTarget {
    val install: UpdateInstall
    /** Matches this platform's file name among the assets of the release of [version]. */
    fun assetName(version: String): Regex
    /** An empty location for the download, ready to be written. */
    fun archive(release: ReleasePackage): File
    /** The platform's own checks of the verified download; throws [UpdateFailure]. */
    fun prepare(archive: File, release: ReleasePackage)
    /** Desktop only. Return the transferred index + interval bytes after verifying the staged application. */
    fun prepareIncremental(
        release: ReleasePackage, open: (ReleasePackage) -> InputStream, alive: () -> Boolean,
        report: (UpdateProgress) -> Unit,
    ): Long? = null
    /** True once nothing is left behind by an earlier attempt. */
    fun clear(): Boolean
    /** Hands over to the installer. On a [UpdateInstall.RESTART] platform this ends with the application exiting. */
    suspend fun handOff(release: ReleasePackage)
    /** What the previous run's update ended as. */
    fun lastOutcome(): UpdateProgress
}

/** For a run that cannot replace itself: the check still works and finds no file of its own, so the settings page links to the download. */
object CheckOnlyUpdateTarget : UpdateTarget {
    override val install = UpdateInstall.MANUAL
    override fun assetName(version: String) = Regex("(?!)")
    override fun archive(release: ReleasePackage): File { throw UpdateFailure("UPDATE_DOWNLOAD", "This run cannot update itself") }
    override fun prepare(archive: File, release: ReleasePackage) { throw UpdateFailure("UPDATE_PACKAGE", "This run cannot update itself") }
    override fun clear() = true
    override suspend fun handOff(release: ReleasePackage) { throw UpdateFailure("UPDATE_HANDOFF", "This run cannot update itself") }
    override fun lastOutcome(): UpdateProgress = UpdateProgress.Idle
}

/** State of one update, kept here so it survives leaving the settings page. */
class ReleaseUpdater(
    override val currentVersion: String,
    private val target: UpdateTarget,
    /** Consulted before the download and again before the last step: a position opened meanwhile holds the update. */
    private val blocked: () -> UpdateBlock?,
    private val latest: () -> String = ReleaseTransfer::latestRelease,
    private val open: (ReleasePackage) -> InputStream = ReleaseTransfer::open,
) : AppUpdates {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkState = MutableStateFlow<UpdateCheck>(UpdateCheck.Idle)
    private val checkedAt = MutableStateFlow<Long?>(null)
    private val state = MutableStateFlow(target.lastOutcome())
    private var work: Job? = null
    private var prepared: ReleasePackage? = null
    override val install get() = target.install
    override val check = checkState.asStateFlow()
    override val checkedAtMs = checkedAt.asStateFlow()
    override val progress = state.asStateFlow()

    // The update helper may still be on its way out when the new version starts.
    init { work = scope.launch { repeat(15) { if (runCatching { target.clear() }.getOrDefault(false)) return@launch; delay(2000) } } }

    override fun checkNow() {
        if (checkState.value == UpdateCheck.Checking) return
        checkState.value = UpdateCheck.Checking
        scope.launch {
            val result = try {
                val release = parseLatestRelease(latest(), target::assetName)
                val order = compareVersions(release.version, currentVersion)
                if (order > 0) UpdateCheck.Available(release) else if (order < 0) UpdateCheck.Ahead(release.version) else UpdateCheck.Current(release.version)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: UpdateFailure) { UpdateCheck.Failed(failure.code) }
            catch (_: Exception) { UpdateCheck.Failed("UPDATE_UNAVAILABLE") }
            checkedAt.value = System.currentTimeMillis()
            checkState.value = result
        }
    }

    override fun start(release: ReleasePackage) {
        val current = state.value
        if (current is UpdateProgress.Downloading || current is UpdateProgress.Preparing || current is UpdateProgress.Restarting) return
        if (blocked() != null) { state.value = UpdateProgress.Failed("UPDATE_TRADING_ACTIVE", release.version); return }
        val previous = work
        prepared = null
        state.value = UpdateProgress.Downloading(release.version, 0, release.bytes,
            if (release.index == null) TransferMode.FULL else TransferMode.CHECKING_FILES)
        work = scope.launch {
            previous?.cancelAndJoin()
            try {
                val incrementalBytes = prepare(release)
                prepared = release
                state.value = UpdateProgress.Ready(release.version, incrementalBytes)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { runCatching { target.clear() } }
                state.value = UpdateProgress.Idle
                throw cancelled
            } catch (failure: Exception) {
                withContext(NonCancellable) { runCatching { target.clear() } }
                state.value = UpdateProgress.Failed((failure as? UpdateFailure)?.code ?: "UPDATE_DOWNLOAD", release.version)
                return@launch
            }
            if (target.install != UpdateInstall.RESTART) handOff(release)
        }
    }

    private suspend fun prepare(release: ReleasePackage): Long? {
        if (!target.clear()) throw UpdateFailure("UPDATE_FILES_BUSY", "An earlier update is still in use")
        val job = currentCoroutineContext().job
        if (release.index != null) {
            val bytes = try {
                target.prepareIncremental(release, open, { job.isActive }) { state.value = it }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (failure is UpdateFailure && failure.code == "UPDATE_LOCATION") throw failure
                null // Bad/missing index, invalid local file, unsupported ranges or failed preflight.
            }
            job.ensureActive()
            if (bytes != null) return bytes
            if (!target.clear()) throw UpdateFailure("UPDATE_FILES_BUSY", "Cannot discard incomplete update")
        }
        val mode = if (release.index == null) TransferMode.FULL else TransferMode.FALLBACK
        state.value = UpdateProgress.Downloading(release.version, 0, release.bytes, mode)
        val archive = target.archive(release)
        var percent = -1L
        ReleaseTransfer.download(open(release), archive, release, { job.isActive }) { received ->
            val now = received * 100 / release.bytes
            if (now != percent) { percent = now; state.value = UpdateProgress.Downloading(release.version, received, release.bytes, mode) }
        }
        state.value = UpdateProgress.Preparing(release.version)
        target.prepare(archive, release)
        currentCoroutineContext().ensureActive()
        return null
    }

    private suspend fun handOff(release: ReleasePackage) {
        if (blocked() != null) { state.value = UpdateProgress.Ready(release.version); return }
        if (target.install == UpdateInstall.RESTART) state.value = UpdateProgress.Restarting(release.version)
        try { target.handOff(release) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { state.value = UpdateProgress.Failed((failure as? UpdateFailure)?.code ?: "UPDATE_HANDOFF", release.version) }
    }

    override fun cancel() {
        if (state.value !is UpdateProgress.Downloading) return
        work?.cancel()
        state.value = UpdateProgress.Idle
    }

    override fun finish() {
        val ready = state.value as? UpdateProgress.Ready ?: return
        val release = prepared ?: return
        if (blocked() != null) return
        if (target.install == UpdateInstall.RESTART && !state.compareAndSet(ready, UpdateProgress.Restarting(ready.version))) return
        work = scope.launch { handOff(release) }
    }

    /** Stops anything still running; for owners that end before the process does. */
    fun close() = scope.cancel()
}
