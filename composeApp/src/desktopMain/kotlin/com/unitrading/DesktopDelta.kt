package com.unitrading

import com.unitrading.app.ReleasePackage
import com.unitrading.app.ReleaseTransfer
import com.unitrading.app.TransferMode
import com.unitrading.app.UpdateProgress
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Format produced from the final release asset by scripts/desktop-update-index.py. */
@Serializable
private data class DesktopIndex(val format: Int, val archive: String, val sha256: String, val files: List<DesktopEntry>)

@Serializable
private data class DesktopEntry(
    val path: String, val offset: Long, val packed: Long, val size: Long, val method: Int,
    val executable: Boolean, val sha256: String,
) {
    val end get() = offset + packed
}

/** No URL, shell command or install destination is accepted from the index. */
internal object DesktopDelta {
    private val hash = Regex("[a-f0-9]{64}")
    private val windowsRoots = setOf("UniTrading.exe", "app", "runtime", "replay-data")
    private val devices = Regex("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")

    private fun validate(index: DesktopIndex, release: ReleasePackage, mac: Boolean) {
        require(index.format == 1 && index.archive == release.name && index.sha256 == release.sha256)
        require(index.files.size in 1..20_000)
        var offset = 0L
        var total = 0L
        val names = hashSetOf<String>()
        for (entry in index.files) {
            val parts = entry.path.split('/')
            require(parts.all { it.isNotEmpty() && !it.endsWith('.') && !it.endsWith(' ') &&
                !devices.matches(it) && it.none { c -> c < ' ' || c in "\\:*?\"<>|" } })
            require(if (mac) parts.first() == "Contents" else parts.first() in windowsRoots)
            require(names.add(entry.path.lowercase(Locale.ROOT)))
            require(entry.size in 0..(4L shl 30) && hash.matches(entry.sha256))
            total += entry.size
            require(total <= 4L shl 30)
            require(entry.offset in offset..release.bytes && entry.packed in 0..(release.bytes - entry.offset))
            require(entry.method == 8 || (entry.method == 0 && entry.size == entry.packed))
            require(entry.size == 0L || entry.packed > 0)
            require(mac || !entry.executable)
            offset = entry.end
        }
        require(index.files.any { if (mac) it.path == "Contents/MacOS/UniTrading" && it.executable else it.path == "UniTrading.exe" })
    }

    /** Limit the inflater to a single ZIP member. The next member can be in the same HTTP response. */
    private class Slice(val source: InputStream, var left: Long) : InputStream() {
        override fun read(): Int {
            if (left == 0L) return -1
            val value = source.read()
            if (value >= 0) left--
            return value
        }

        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (left == 0L) return -1
            val n = source.read(bytes, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    /** Copy into a fresh staging file, verifying the bytes actually written, not a filename or a timestamp. */
    private fun materialize(
        input: InputStream, entry: DesktopEntry, out: Path, alive: () -> Boolean,
    ): Boolean {
        Files.createDirectories(out.parent)
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        var size = 0L
        Files.newOutputStream(out, CREATE_NEW).use { writer ->
            while (true) {
                if (!alive()) throw CancellationException("Cancelled during update")
                val n = input.read(buf)
                if (n == -1) break
                size += n
                if (size > entry.size) return false
                writer.write(buf, 0, n)
                digest.update(buf, 0, n)
            }
        }
        if (size != entry.size || digest.digest().toHexString() != entry.sha256) return false
        if (entry.executable && !out.toFile().setExecutable(true, false)) throw IOException("Missing executable permission")
        return true
    }

    private fun inventory(layout: UpdateLayout): Map<Long, List<Path>> {
        val candidates = mutableMapOf<Long, MutableList<Path>>()
        for (dir in if (layout.mac) setOf("Contents") else windowsRoots) {
            val root = layout.target.toPath().resolve(dir)
            if (!Files.exists(root, NOFOLLOW_LINKS)) continue
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach {
                    candidates.getOrPut(Files.size(it)) { arrayListOf() }.add(it)
                }
            }
        }
        return candidates
    }

    /** Returns the actual requested bytes, including ZIP framing and index, or null if full transfer is cheaper. */
    fun prepare(
        layout: UpdateLayout, release: ReleasePackage, indexFile: File,
        open: (ReleasePackage) -> InputStream, ranges: (ReleasePackage, LongRange) -> InputStream,
        alive: () -> Boolean, report: (UpdateProgress) -> Unit,
    ): Long? {
        val asset = requireNotNull(release.index)
        require(asset.name == release.name + ".index.json" && asset.bytes in 1..(4L shl 20))
        ReleaseTransfer.download(open(asset), indexFile, asset, alive) {}
        val index = Json.decodeFromString<DesktopIndex>(indexFile.readText())
        validate(index, release, layout.mac)
        Files.delete(indexFile.toPath())
        val candidates = inventory(layout)
        val root = layout.payload.toPath()
        val batches = mutableListOf<MutableList<DesktopEntry>>()
        var batch: MutableList<DesktopEntry>? = null
        for (entry in index.files) {
            if (!alive()) throw CancellationException("Cancelled during scan")
            val out = root.resolve(entry.path)
            val local = layout.target.toPath().resolve(entry.path)
            val reused = if (entry.size == 0L) {
                materialize(InputStream.nullInputStream(), entry, out, alive).also { require(it) }
            } else {
                // A dependency can acquire a different packaging suffix without changing its contents.
                candidates[entry.size].orEmpty().sortedBy { it != local }.any { candidate ->
                    val ok = Files.newInputStream(candidate, NOFOLLOW_LINKS).use { materialize(it, entry, out, alive) }
                    if (!ok) Files.delete(out)
                    ok
                }
            }
            if (reused) {
                batch = null
            } else {
                // Only combine consecutive missing members, never redownload a reusable member in a gap.
                if (batch == null || entry.offset - batch.last().end > 4096) {
                    batch = arrayListOf()
                    batches.add(batch)
                }
                batch.add(entry)
            }
        }
        val total = asset.bytes + batches.sumOf { it.last().end - it.first().offset }
        if (total >= release.bytes) return null
        var received = asset.bytes
        var percent = -1L
        fun progress() {
            val next = received * 100 / total
            if (next != percent) {
                percent = next
                report(UpdateProgress.Downloading(release.version, received, total, TransferMode.INCREMENTAL))
            }
        }
        progress()
        for (items in batches) {
            if (!alive()) throw CancellationException("Cancelled before download")
            val span = items.first().offset until items.last().end
            ranges(release, span).use { body ->
                val source = object : java.io.FilterInputStream(body) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!alive()) throw CancellationException("Cancelled during download")
                        val n = super.read(b, off, len)
                        if (n > 0) { received += n; progress() }
                        return n
                    }
                }
                var position = span.first
                for (entry in items) {
                    val gap = (entry.offset - position).toInt()
                    if (gap != 0) {
                        val header = ByteArray(gap)
                        var read = 0
                        while (read < gap) {
                            val n = source.read(header, read, gap - read)
                            require(n > 0)
                            read += n
                        }
                    }
                    val part = Slice(source, entry.packed)
                    val inflater = if (entry.method == 8) Inflater(true) else null
                    try {
                        val input = if (inflater == null) part else InflaterInputStream(part, inflater, 65536)
                        require(materialize(input, entry, root.resolve(entry.path), alive))
                        require(part.left == 0L && (inflater == null || inflater.finished() && inflater.remaining == 0))
                    } finally { inflater?.end() }
                    position = entry.end
                }
                require(body.read() == -1)
            }
        }
        require(received == total)
        return received
    }
}
