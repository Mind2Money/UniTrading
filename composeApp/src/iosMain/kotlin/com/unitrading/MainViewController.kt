package com.unitrading

import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import com.unitrading.app.UiLanguage
import com.unitrading.ui.LocalLanguage
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.ComposeUIViewController
import com.unitrading.app.LicenseController
import com.unitrading.app.KxzArchiveInput
import com.unitrading.app.KxzArchiveIOException
import com.unitrading.app.KxzCompression
import com.unitrading.app.KxzReplayArchive
import com.unitrading.app.KxzReplayCacheStore
import com.unitrading.app.ReplayCacheFiles
import com.unitrading.app.SnapshotStore
import com.unitrading.app.NativePlatformBridge
import com.unitrading.app.TradingRuntime
import com.unitrading.ui.AppleCommunityHost
import com.unitrading.ui.LicenseGate
import com.unitrading.ui.TradingScreen
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.NSUserDefaults
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.darwin.COMPRESSION_LZMA
import platform.darwin.compression_decode_buffer
import platform.darwin.compression_encode_buffer
import platform.posix.memcpy
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell

@OptIn(ExperimentalForeignApi::class)
fun MainViewController(platform: NativePlatformBridge) = ComposeUIViewController {
    val store = remember { AppleSnapshotStore() }
    val runtime = remember {
        TradingRuntime(store, credentialStore = platform.credentials, alertPlatform = platform.alertPlatform, replayStore = AppleReplaySnapshotStore().asKxzStore()).apply {
            NSBundle.mainBundle.resourcePath?.let { resources ->
                replayHistoryArchive = KxzReplayArchive(
                    { name -> openAppleReplayArchive("$resources/replay-data/$name") },
                    AppleKxzCompression::decompress,
                )
            }
        }
    }
    val license = remember { LicenseController(platform.licenseCredentials) }
    DisposableEffect(runtime) { onDispose { runtime.registry.plugins.forEach { it.disconnect() } } }
    LaunchedEffect(runtime) { runtime.livePnl.run(platform.livePnlPresenter) }
    val language = runtime.tradingPreferences.preferences.collectAsState().value.language
    SideEffect { platform.englishInterface = language == UiLanguage.ENGLISH }
    CompositionLocalProvider(LocalLanguage provides language) {
        LicenseGate(license, runtime.theme, runtime.tradingPreferences) {
            AppleCommunityHost(runtime) { TradingScreen(runtime, platform.login) }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun openAppleReplayArchive(path: String): KxzArchiveInput? {
    val file = fopen(path, "rb") ?: return null
    val fileLength = if (fseek(file, 0, SEEK_END) == 0) ftell(file) else -1
    if (fileLength < 0) {
        fclose(file)
        throw KxzArchiveIOException()
    }
    return object : KxzArchiveInput {
        override val length = fileLength

        override fun read(offset: Long, size: Int): ByteArray {
            if (offset < 0 || size < 0 || offset > length - size || fseek(file, offset, SEEK_SET) != 0) {
                throw KxzArchiveIOException()
            }
            return ByteArray(size).also { data ->
                if (data.isNotEmpty() && data.usePinned { fread(it.addressOf(0), 1uL, size.toULong(), file) } != size.toULong()) {
                    throw KxzArchiveIOException()
                }
            }
        }

        override fun close() { fclose(file) }
    }
}

private class AppleSnapshotStore : SnapshotStore {
    private val defaults = NSUserDefaults.standardUserDefaults
    override fun keys(): List<String> = defaults.dictionaryRepresentation().keys.mapNotNull { key ->
        (key as? String)?.takeIf { it.startsWith("unitrading.demo.v1.") }?.removePrefix("unitrading.demo.v1.")
    }
    override fun delete(key: String) { defaults.removeObjectForKey("unitrading.demo.v1.$key") }
    override fun read(key: String): String? = defaults.stringForKey("unitrading.demo.v1.$key")
    override fun write(key: String, value: String) { defaults.setObject(value, forKey = "unitrading.demo.v1.$key") }
}

/** Replay histories are larger than preferences and live in their own disk cache. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class AppleReplaySnapshotStore : SnapshotStore {
    private val files = NSFileManager.defaultManager
    private val directory by lazy {
        val root = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String
        "$root/replay-candles-v1"
    }

    private fun path(key: String, extension: String = "json") = "$directory/$key.$extension"

    private fun fileKeys(extension: String): List<String> = files.contentsOfDirectoryAtPath(directory, error = null).orEmpty().mapNotNull {
        (it as? String)?.takeIf { name -> name.endsWith(".$extension") }?.removeSuffix(".$extension")
    }
    override fun keys() = fileKeys("json")

    private fun fileSize(path: String): Long? =
        (files.attributesOfItemAtPath(path, error = null)?.get(NSFileSize) as? NSNumber)?.longLongValue
    override fun sizeBytes(key: String) = fileSize(path(key))

    override fun read(key: String): String? =
        NSString.create(contentsOfFile = path(key), encoding = NSUTF8StringEncoding, error = null)?.toString()

    override fun write(key: String, value: String) = writeFile(path(key), value.encodeToByteArray())

    private fun writeFile(path: String, bytes: ByteArray) {
        check(files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)) {
            "无法创建回放缓存目录"
        }
        val data = if (bytes.isEmpty()) NSData() else bytes.usePinned {
            NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong())
        }
        check(data.writeToFile(path, atomically = true)) {
            "无法写入回放缓存"
        }
    }

    override fun delete(key: String) = removeFile(path(key))

    private fun removeFile(path: String) {
        if (files.fileExistsAtPath(path)) check(files.removeItemAtPath(path, error = null)) { "无法删除回放缓存" }
    }

    fun asKxzStore(): SnapshotStore = KxzReplayCacheStore(this, object : ReplayCacheFiles {
        override fun keys() = fileKeys("kxz")
        override fun size(key: String) = fileSize(path(key, "kxz"))
        override fun write(key: String, value: ByteArray) = writeFile(path(key, "kxz"), value)
        override fun delete(key: String) = removeFile(path(key, "kxz"))
        override fun read(key: String): ByteArray? {
            val data = files.contentsAtPath(path(key, "kxz")) ?: return null
            require(data.length <= Int.MAX_VALUE.toULong())
            return ByteArray(data.length.toInt()).also { bytes ->
                if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
            }
        }
    }, AppleKxzCompression)
}

@OptIn(ExperimentalForeignApi::class)
private object AppleKxzCompression : KxzCompression {
    override fun compress(bytes: ByteArray): ByteArray {
        val output = ByteArray(bytes.size + 65_536)
        val size = output.usePinned { destination -> bytes.usePinned { source ->
            compression_encode_buffer(destination.addressOf(0).reinterpret(), output.size.toULong(),
                source.addressOf(0).reinterpret(), bytes.size.toULong(), null, COMPRESSION_LZMA).toInt()
        } }
        check(size > 0)
        return output.copyOf(size)
    }

    override fun decompress(bytes: ByteArray, size: Int): ByteArray {
        val output = ByteArray(size + 1)
        val written = output.usePinned { destination -> bytes.usePinned { source ->
            compression_decode_buffer(destination.addressOf(0).reinterpret(), output.size.toULong(),
                source.addressOf(0).reinterpret(), bytes.size.toULong(), null, COMPRESSION_LZMA).toInt()
        } }
        require(written == size)
        return output.copyOf(size)
    }
}
