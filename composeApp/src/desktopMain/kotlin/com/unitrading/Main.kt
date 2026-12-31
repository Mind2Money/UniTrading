package com.unitrading

import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.TradingFormDialog
import androidx.compose.runtime.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.rememberTrayState
import com.unitrading.app.AlertPlatform
import com.unitrading.app.AlertMail
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import com.unitrading.ui.DesktopTitleBarSlot
import com.unitrading.ui.CopyDock
import com.unitrading.ui.LocalCopyDock
import com.unitrading.ui.DesktopCopyPanel
import com.unitrading.ui.DesktopCopyRail
import com.unitrading.ui.CopyExitDialog
import com.unitrading.ui.CopyAlarmEffect
import com.unitrading.app.CopyController
import com.unitrading.ui.LocalReplayExitGuard
import com.unitrading.ui.ReplayExitGuard
import com.unitrading.ui.LocalDesktopTitleBarSlot
import com.unitrading.ui.LocalChartFullscreenHost
import com.unitrading.ui.rememberWindowsFullscreenHost
import com.unitrading.ui.TradingTheme
import com.unitrading.ui.WindowsTitleBar
import com.unitrading.app.AnalyticsTradeCache
import com.unitrading.app.LicenseController
import com.unitrading.app.jvmReplayArchive
import com.unitrading.app.jvmReplayCache
import com.unitrading.app.CheckOnlyUpdateTarget
import com.unitrading.app.ReleaseUpdater
import com.unitrading.rithmic.RithmicCredentials
import com.unitrading.app.updateBlock
import com.unitrading.app.TradingRuntime
import com.unitrading.app.SnapshotStore
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LicenseGate
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import com.unitrading.ui.TradingScreen
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

class DesktopSnapshotStore(private val directory: Path = defaultDataDirectory()) : SnapshotStore {
    override fun read(key: String): String? {
        val file = directory.resolve("$key.json")
        return if (Files.exists(file)) Files.readString(file) else null
    }
    override fun sizeBytes(key: String): Long? = directory.resolve("$key.json").takeIf { Files.exists(it) }?.let(Files::size)
    override fun delete(key: String) { Files.deleteIfExists(directory.resolve("$key.json")) }
    override fun keys(): List<String> = if (!Files.isDirectory(directory)) emptyList() else Files.list(directory).use { entries ->
        entries.map { it.fileName.toString() }.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.toList()
    }
    override fun write(key: String, value: String) {
        Files.createDirectories(directory)
        val target = directory.resolve("$key.json")
        val temp = Files.createTempFile(directory, key, ".tmp")
        try {
            Files.writeString(temp, value)
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

private fun defaultDataDirectory(): Path = (System.getProperty("unitrading.dataDir") ?: System.getenv("UNITRADING_DATA_DIR"))?.let(Path::of)
    ?: userDataRoot().resolve("UniTrading").resolve("demo-v1")

fun main(args: Array<String>) {
    // The packaged launcher also sets this JVM flag before startup. Keep the fallback for source launches.
    if (System.getProperty("java.net.useSystemProxies") == null) System.setProperty("java.net.useSystemProxies", "true")
    // An update starts the copy it unpacked with this argument to check it, so it comes before anything else.
    if ("--version" in args) { println(System.getProperty("jpackage.app-version") ?: "source"); return }
    // The helper copy of a new version, opened by the version it replaces, puts the new version in place and exits.
    if (isMacOs && args.singleOrNull() == MacBundle.helperArgument) {
        val job = SelfUpdate.pendingJob(MacBundle.current()?.program) ?: exitProcess(2)
        exitProcess(SelfUpdate.install(job))
    }
    if (!isMacOs && args.isEmpty()) SelfUpdate.pendingJob(System.getProperty("jpackage.app-path")?.let(::File))?.let { exitProcess(SelfUpdate.install(it)) }
    if (System.getenv("UNITRADING_TDV_DIAGNOSTICS") == "1") com.unitrading.tradovate.ApiDiagnostics.enable()
    com.unitrading.broker.diagnostics.ApiRequestLog.enable()
    desktopApplication(args)
}

internal fun desktopCommunityEnabled(localDemo: Boolean, os: String) =
    !localDemo && (os.startsWith("Windows", true) || os.startsWith("Mac", true))

private fun desktopApplication(args: Array<String>) = application {
    val localDemo = "--local-demo" in args
    val communityEnabled = desktopCommunityEnabled(localDemo, System.getProperty("os.name"))
    val diskStore = remember {
        // Restore any interrupted legacy import before a controller reads the workspace.
        if (communityEnabled) {
            val dir = defaultDataDirectory()
            val vault = if (!isMacOs) null else object : com.unitrading.license.Snapshot.LoginVault {
                private val seal = KeychainSeal(dir, "community-login.keychain")
                override fun seal(bytes: ByteArray) = seal.seal(bytes)
                override fun open(bytes: ByteArray) = seal.open(bytes)
                override fun forget() = seal.forget()
            }
            com.unitrading.license.Snapshot.startup(dir, vault)
        }
        DesktopSnapshotStore()
    }
    val demoValues = remember { mutableMapOf<String, String>() }
    val demoStore = remember { object : SnapshotStore {
        override fun read(key: String) = demoValues[key]
        override fun write(key: String, value: String) { demoValues[key] = value }
    } }
    val samplingSettings = remember(diskStore, demoStore) {
        com.unitrading.chart.ChartSamplingSettings(if (localDemo) demoStore else diskStore) { DesktopChartSampler(it) }
    }
    DisposableEffect(samplingSettings) {
        com.unitrading.chart.desktopSampling = samplingSettings
        onDispose {
            if (com.unitrading.chart.desktopSampling === samplingSettings) com.unitrading.chart.desktopSampling = null
        }
    }
    val workspaceStore = remember {
        if (localDemo) DesktopWorkspaceSessionStore(demoStore) { demoValues.remove(it) }
        else DesktopWorkspaceSessionStore(diskStore, diskStore::delete)
    }
    val tray = rememberTrayState()
    val trayAvailable = remember { isTraySupported }
    val alerts = remember {
        val vault = if (isMacOs || System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
            DesktopCredentialStore(fileName = if (localDemo) "demo-alert-channels.dpapi" else "alert-channels.dpapi") else null
        AlertPlatform(vault, ::AlertMail, true) { title, body ->
            if (trayAvailable) tray.sendNotification(Notification(title, body))
            trayAvailable
        }
    }
    val runtime = remember {
        if (localDemo) TradingRuntime(workspaceStore, alertPlatform = alerts, includeDemoBrokers = true, chartCacheBars = 10_000, chartCacheMaximum = 100_000, automaticHistoryLimit = 10_000).also {
            // The demo keeps its state in memory, so its runtime trims nothing on disk; the trades normal runs cached
            // still leave the data folder after six months.
            AnalyticsTradeCache(DesktopSnapshotStore()).pruneInBackground()
        }
        else {
            val cacheDirectory = defaultDataDirectory().resolve("replay-candles-v1")
            val loginVault = DesktopCredentialStore()
            TradingRuntime(workspaceStore, alertPlatform = alerts,
                credentialStore = if (isWindows) WindowsLoginStore(loginVault) else loginVault, chartCacheBars = 10_000,
                chartCacheMaximum = 100_000, automaticHistoryLimit = 10_000,
                verifiedFillFeeItemsHost = System.getenv("UNITRADING_TDV_FILL_FEE_ITEMS_HOST")?.trim()?.lowercase(),
                replayStore = jvmReplayCache(cacheDirectory.toFile(), DesktopSnapshotStore(cacheDirectory))).apply {
                val launcherDirectory = System.getProperty("jpackage.app-path")?.let(::File)?.absoluteFile?.parentFile
                val adjacentArchive = (launcherDirectory ?: File(".")).resolve("replay-data")
                val archiveDirectory = System.getProperty("unitrading.replayDataDir")?.let(::File)
                    ?: adjacentArchive.takeIf { it.isDirectory }
                    ?: System.getProperty("compose.application.resources.dir")?.let { File(it, "replay-data") }
                    ?: adjacentArchive
                replayHistoryArchive = jvmReplayArchive(archiveDirectory)
            }
        }
    }
    val community = remember(runtime) {
        if (communityEnabled) WindowsCommunity(runtime, workspaceStore) else null
    }
    DisposableEffect(community) {
        community?.start()
        onDispose { community?.stop() }
    }
    val updateTarget = remember {
        when {
            localDemo -> null
            isMacOs -> MacBundle.current()?.takeIf(MacBundle::writable)
            else -> UpdateLayout.locate(System.getProperty("jpackage.app-path"))
        }?.let { DesktopUpdateTarget(it) }
    }
    // Source, demos and read-only locations can still check for a release.
    val updates = remember {
        val packaged = System.getProperty("jpackage.app-version")
        ReleaseUpdater(packaged ?: RithmicCredentials.DEFAULT_APP_VERSION, updateTarget?.takeIf { packaged != null } ?: CheckOnlyUpdateTarget, blocked = { runtime.registry.updateBlock() })
    }
    // One activation per OS user, shared by both modes; the local demo is gated like the real terminal.
    val license = remember { LicenseController(DesktopCredentialStore(fileName = DesktopCredentialStore.LICENSE_FILE)) }
    if (!localDemo) LaunchedEffect(license) {
        com.unitrading.cloud.syncCmeCalendar(license, defaultDataDirectory().toFile())
    }
    val scope = rememberCoroutineScope()
    var inTray by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var exitError by remember { mutableStateOf<String?>(null) }
    val replayExit = remember { ReplayExitGuard() }
    var copyController by remember { mutableStateOf<CopyController?>(null) }
    var confirmCopyExit by remember { mutableStateOf(false) }
    fun finishClose() {
        if (closing) return
        exitError = null
        closing = true
        scope.launch {
            // Honor a setting change that was already being persisted when the window closed.
            runtime.tradingPreferences.saving.first { !it }
            val failure = prepareDesktopExit(
                saveWorkspace = runtime.tradingPreferences.preferences.value.saveWorkspaceOnExit,
                saveWorkspaceNow = runtime.desktopWorkspaceSaver,
                discardWorkspace = workspaceStore::discard,
                resumeWorkspaceWrites = workspaceStore::resumeWrites,
                saveApplication = { runtime.startupError.value != null || runtime.save() },
            )
            if (failure == null) {
                runtime.registry.plugins.forEach { it.disconnect() }
                // Keep the process alive until the last Copy page is durable and its lock released.
                copyController?.closeAsync()?.join()
                exitApplication()
            } else { inTray = false; exitError = failure; closing = false }
        }
    }
    val windowState = rememberWindowState(width = 1440.dp, height = 940.dp)
    fun checkCopyBeforeExit() {
        if (copyController?.state?.value?.active.isNullOrEmpty()) finishClose()
        else {
            inTray = false
            windowState.isMinimized = false
            confirmCopyExit = true
        }
    }
    fun requestClose() {
        val replay = replayExit.tab
        if (replay == null) checkCopyBeforeExit() else {
            inTray = false
            windowState.isMinimized = false
            replay.requestClose(::checkCopyBeforeExit)
        }
    }
    LaunchedEffect(updateTarget) { updateTarget?.exit = { withContext(Dispatchers.Main) { requestClose() } } }
    val customTitle = remember { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) || System.getProperty("unitrading.customTitleBar") == "true" }
    val titleSlot = remember { DesktopTitleBarSlot() }
    val preferences by runtime.tradingPreferences.preferences.collectAsState()
    // Optional marker for side-by-side portable test builds. Release titles and update versions stay unchanged.
    val previewId = remember {
        System.getProperty("unitrading.previewId")?.takeIf { it.matches(Regex("PR[0-9]{1,6}-[0-9a-f]{7,12}")) }
    }
    val windowTitle = preferences.language.render(if (localDemo) "UniTrading · 本地模拟 · 不连接真实账户" else "UniTrading · 交易终端") +
        (previewId?.let { "  ·  $it" } ?: "")
    if (trayAvailable) {
        fun restore() { inTray = false; windowState.isMinimized = false }
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val style = remember(preferences.language) { trayMenuStyle(preferences.language, windows) }
        Tray(rememberVectorPainter(AppIcons.LogoTile), tray, windowTitle, onAction = ::restore) {
            Item(style.labels[0], onClick = ::restore)
            Item(style.labels[1], onClick = { inTray = true })
            Separator()
            Item(style.labels[2], onClick = ::requestClose)
        }
        if (windows && style.usesChineseFont) {
            val actions by rememberUpdatedState(listOf<() -> Unit>(::restore, { inTray = true }, ::requestClose))
            DisposableEffect(windowTitle, style) {
                val popup = WindowsTrayPopup(windowTitle, style) { index -> actions[index]() }
                onDispose { popup.close() }
            }
        }
    }
    Window(onCloseRequest = ::requestClose, visible = !inTray, title = windowTitle, state = windowState, undecorated = customTitle,
        icon = rememberVectorPainter(AppIcons.LogoTile)) {
        CompositionLocalProvider(LocalLanguage provides preferences.language, LocalReplayExitGuard provides replayExit) {
            val content: @Composable () -> Unit = {
                val login = remember(runtime) {
                    if (localDemo) null else DesktopTradovateLogin(launch = { command ->
                        startLoginWindow(command, runtime.tradingPreferences.preferences.value.language)
                    })
                }
                LicenseGate(license, runtime.theme, runtime.tradingPreferences) {
                    val copy = remember(runtime) { CopyController(runtime, workspaceStore) }
                    DisposableEffect(copy) {
                        copyController = copy
                        onDispose {
                            copyController = null
                            copy.closeAsync()
                        }
                    }
                    CopyAlarmEffect(copy) { message ->
                        if (trayAvailable) {
                            val title = if (preferences.language == com.unitrading.app.UiLanguage.ENGLISH) "UniTrading · Copy" else "UniTrading · 复制"
                            tray.sendNotification(Notification(title, message))
                        }
                    }
                    val copyDock = remember(copy) {
                        CopyDock(rail = { open, toggle -> DesktopCopyRail(copy, open, toggle) },
                            panel = { close -> DesktopCopyPanel(copy, close) })
                    }
                    CompositionLocalProvider(com.unitrading.ui.LocalCommunity provides community?.actions,
                        LocalCopyDock provides copyDock,
                        com.unitrading.ui.LocalRiskMembership provides { broker, account ->
                            com.unitrading.ui.DesktopRiskMembership(copy.state.collectAsState().value, broker, account)
                        },
                        com.unitrading.ui.LocalTicketRole provides { broker, account ->
                            com.unitrading.ui.ticketRole(copy, broker, account)
                        },
                        com.unitrading.ui.LocalCopyExportRow provides {
                            val view by copy.state.collectAsState()
                            com.unitrading.ui.DesktopCopyExportRow({ view.logs }, archive = { view.events },
                                loading = view.archiveLoading)
                        },
                        com.unitrading.ui.LocalApiExportRow provides { com.unitrading.ui.DesktopApiExportRow() }) {
                        TradingScreen(runtime, login, updates = updates)
                    }
                }
            }
            if (customTitle) {
                val theme by runtime.theme.settings.collectAsState()
                val fullscreenHost = rememberWindowsFullscreenHost(window, windowState)
                CompositionLocalProvider(LocalDesktopTitleBarSlot provides titleSlot, LocalChartFullscreenHost provides fullscreenHost) {
                    Column(Modifier.fillMaxSize()) {
                        TradingTheme(theme) { WindowsTitleBar(titleSlot, windowState, windowTitle, ::requestClose) }
                        Box(Modifier.weight(1f).fillMaxSize()) { content() }
                    }
                }
            } else content()
            if (confirmCopyExit) {
                val theme by runtime.theme.settings.collectAsState()
                TradingTheme(theme) {
                    CopyExitDialog(onDismiss = { confirmCopyExit = false }) {
                        confirmCopyExit = false
                        copyController?.let { copy -> copy.state.value.active.forEach(copy::pause) }
                        finishClose()
                    }
                }
            }
            exitError?.let { error -> TradingFormDialog(onDismissRequest = { exitError = null },
                title = { Text("无法退出") }, text = { Text(error) },
                confirmButton = { DialogActionButton(onClick = ::requestClose, modifier = Modifier.testTag("retry-workspace-exit")) { Text("重试") } },
                dismissButton = { DialogCancelButton(onClick = { exitError = null }) { Text("返回") } }) }
        }
    }
}
