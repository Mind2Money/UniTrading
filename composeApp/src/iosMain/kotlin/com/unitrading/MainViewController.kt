package com.unitrading

import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.ComposeUIViewController
import com.unitrading.app.LicenseController
import com.unitrading.app.SnapshotStore
import com.unitrading.app.NativePlatformBridge
import com.unitrading.app.TradingRuntime
import com.unitrading.ui.LicenseGate
import com.unitrading.ui.TradingScreen
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSCachesDirectory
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

fun MainViewController(platform: NativePlatformBridge) = ComposeUIViewController {
    val store = remember { AppleSnapshotStore() }
    val runtime = remember {
        TradingRuntime(store, credentialStore = platform.credentials, replayStore = AppleReplaySnapshotStore())
    }
    val license = remember { LicenseController(platform.licenseCredentials) }
    DisposableEffect(runtime) { onDispose { runtime.registry.plugins.forEach { it.disconnect() } } }
    LaunchedEffect(runtime) { runtime.livePnl.run(platform.livePnlPresenter) }
    LicenseGate(license, runtime.theme) { TradingScreen(runtime, platform.login) }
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

    private fun path(key: String) = "$directory/$key.json"

    override fun keys(): List<String> = files.contentsOfDirectoryAtPath(directory, error = null).orEmpty().mapNotNull {
        (it as? String)?.takeIf { name -> name.endsWith(".json") }?.removeSuffix(".json")
    }

    override fun sizeBytes(key: String): Long? =
        (files.attributesOfItemAtPath(path(key), error = null)?.get(NSFileSize) as? NSNumber)?.longLongValue

    override fun read(key: String): String? =
        NSString.create(contentsOfFile = path(key), encoding = NSUTF8StringEncoding, error = null)?.toString()

    override fun write(key: String, value: String) {
        check(files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)) {
            "无法创建回放缓存目录"
        }
        val bytes = value.encodeToByteArray()
        val data = if (bytes.isEmpty()) NSData() else bytes.usePinned {
            NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong())
        }
        check(data.writeToFile(path(key), atomically = true)) {
            "无法写入回放缓存"
        }
    }

    override fun delete(key: String) {
        val file = path(key)
        if (files.fileExistsAtPath(file)) check(files.removeItemAtPath(file, error = null)) { "无法删除回放缓存" }
    }
}
