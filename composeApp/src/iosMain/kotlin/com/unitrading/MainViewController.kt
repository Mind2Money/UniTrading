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
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPad

fun MainViewController(platform: NativePlatformBridge) = ComposeUIViewController {
    val store = remember { AppleSnapshotStore() }
    val runtime = remember { TradingRuntime(store, credentialStore = platform.credentials,
        chartCacheBars = if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPad) 200_000 else 50_000) }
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
