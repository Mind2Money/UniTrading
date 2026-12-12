package com.unitrading

import androidx.compose.runtime.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import com.unitrading.ui.DesktopTitleBarSlot
import com.unitrading.ui.LocalDesktopTitleBarSlot
import com.unitrading.ui.TradingTheme
import com.unitrading.ui.WindowsTitleBar
import com.unitrading.app.AnalyticsTradeCache
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.LicenseController
import com.unitrading.app.NATIVE_CHART_PAGING_DIAGNOSTICS
import com.unitrading.app.jvmReplayArchive
import com.unitrading.app.jvmReplayCache
import com.unitrading.app.CheckOnlyUpdateTarget
import com.unitrading.app.ReleaseUpdater
import com.unitrading.rithmic.RithmicCredentials
import com.unitrading.app.updateBlock
import com.unitrading.app.TradingRuntime
import com.unitrading.app.SnapshotStore
import com.unitrading.tradovate.NATIVE_HISTORY_DIAGNOSTICS
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LicenseGate
import com.unitrading.ui.TradingScreen
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import kotlin.system.exitProcess

class DesktopSnapshotStore(private val directory: Path = defaultDataDirectory()) : SnapshotStore {
    override fun read(key: String): String? {
        val file = directory.resolve("$key.json")
        return if (Files.exists(file)) Files.readString(file) else null
    }
    override val atomicConcurrentReads = true
    override fun tail(key: String, limit: Int): String? {
        val file = directory.resolve("$key.json")
        return try {
            java.nio.channels.FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                val buffer = java.nio.ByteBuffer.allocate(minOf(size, limit.toLong()).toInt())
                channel.position(size - buffer.capacity())
                while (buffer.hasRemaining() && channel.read(buffer) > 0) { /* Read the committed snapshot suffix. */ }
                String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
            }
        } catch (_: java.nio.file.NoSuchFileException) { null }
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
    if (args.firstOrNull() == "--export-native-history") {
        val result = runCatching { nativeHistoryFileCommand(args) }
        result.exceptionOrNull()?.let { error ->
            System.err.println(error.message ?: "历史数据文件处理失败")
            exitProcess(1)
        }
        return
    }
    // The helper copy of a new version, opened by the version it replaces, puts the new version in place and exits.
    if (args.isEmpty()) SelfUpdate.pendingJob(System.getProperty("jpackage.app-path")?.let(::File))?.let { exitProcess(SelfUpdate.install(it)) }
    desktopApplication(args)
}

private fun nativeHistoryFileCommand(args: Array<String>) {
    val disk = DesktopSnapshotStore()
    require(args.size in listOf(2, 5, 6)) { "--export-native-history <new-json-file> [ROOT1! yyyy-mm-dd yyyy-mm-dd [DEMO|LIVE]]" }
    val comparison = if (args.size >= 5) kotlinx.coroutines.runBlocking {
        nativeDailyReadOnly(disk, args[2], args[3], args[4], args.getOrNull(5) ?: "DEMO")
    } else null
    val rows = disk.read(NATIVE_HISTORY_DIAGNOSTICS)
    val paging = disk.read(NATIVE_CHART_PAGING_DIAGNOSTICS)
    require(rows != null || paging != null || comparison != null) { "尚无历史诊断，请先打开自建连续图表并加载历史" }
    val zone = ZoneId.of(ChartPreferencesController(disk).preferences.value.chartTimeZone.zoneId)
    fun withDisplayTime(value: JsonElement): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map(::withDisplayTime))
        is JsonObject -> {
            val time = (value["utc"] as? JsonPrimitive)?.takeIf { "exchange" in value }?.contentOrNull
            if (time != null) JsonObject(value + ("display" to JsonPrimitive(Instant.parse(time).atZone(zone).toString())))
            else JsonObject(value.mapValues { withDisplayTime(it.value) })
        }
        else -> value
    }
    val report = buildJsonObject {
        put("chartTimeZoneAtExport", zone.id)
        comparison?.let { put("comparison", it) }
        put("rows", withDisplayTime(rows?.let(Json::parseToJsonElement) ?: JsonArray(emptyList())))
        put("chartPaging", paging?.let(Json::parseToJsonElement) ?: JsonArray(emptyList()))
    }
    Files.writeString(Path.of(args[1]), report.toString(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
}

private fun desktopApplication(args: Array<String>) = application {
    val localDemo = "--local-demo" in args
    val diskStore = remember { DesktopSnapshotStore() }
    val demoValues = remember { mutableMapOf<String, String>() }
    val demoStore = remember { object : SnapshotStore {
        override fun read(key: String) = demoValues[key]
        override fun write(key: String, value: String) { demoValues[key] = value }
    } }
    val workspaceStore = remember {
        if (localDemo) DesktopWorkspaceSessionStore(demoStore) { demoValues.remove(it) }
        else DesktopWorkspaceSessionStore(diskStore, diskStore::delete)
    }
    val runtime = remember {
        if (localDemo) TradingRuntime(workspaceStore, includeDemoBrokers = true, chartCacheBars = 10_000, chartCacheMaximum = 100_000, automaticHistoryLimit = 10_000).also {
            // The demo keeps its state in memory, so its runtime trims nothing on disk; the trades normal runs cached
            // still leave the data folder after 30 days.
            AnalyticsTradeCache(DesktopSnapshotStore()).pruneInBackground()
        }
        else {
            val cacheDirectory = defaultDataDirectory().resolve("replay-candles-v1")
            TradingRuntime(workspaceStore, credentialStore = DesktopCredentialStore(), chartCacheBars = 10_000,
                chartCacheMaximum = 100_000, automaticHistoryLimit = 10_000,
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
    val updateTarget = remember { if (localDemo) null else UpdateLayout.locate(System.getProperty("jpackage.app-path"))?.let { DesktopUpdateTarget(it) } }
    // A run that cannot replace itself (from source, --local-demo, the macOS package) still checks for new versions.
    val updates = remember {
        val packaged = System.getProperty("jpackage.app-version")
        ReleaseUpdater(packaged ?: RithmicCredentials.DEFAULT_APP_VERSION, updateTarget?.takeIf { packaged != null } ?: CheckOnlyUpdateTarget, blocked = { runtime.registry.updateBlock() })
    }
    // One activation per OS user, shared by both modes; the local demo is gated like the real terminal.
    val license = remember { LicenseController(DesktopCredentialStore(fileName = DesktopCredentialStore.LICENSE_FILE)) }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    var exitError by remember { mutableStateOf<String?>(null) }
    fun requestClose() {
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
                exitApplication()
            } else { exitError = failure; closing = false }
        }
    }
    LaunchedEffect(updateTarget) { updateTarget?.exit = { withContext(Dispatchers.Main) { requestClose() } } }
    val windowState = rememberWindowState(width = 1440.dp, height = 940.dp)
    val customTitle = remember { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) || System.getProperty("unitrading.customTitleBar") == "true" }
    val titleSlot = remember { DesktopTitleBarSlot() }
    val windowTitle = if (localDemo) "UniTrading · 本地模拟 · 不连接真实账户" else "UniTrading · 交易终端"
    Window(onCloseRequest = ::requestClose, title = windowTitle, state = windowState, undecorated = customTitle,
        icon = rememberVectorPainter(AppIcons.LogoTile)) {
        val content: @Composable () -> Unit = {
            LicenseGate(license, runtime.theme, runtime.tradingPreferences) {
                TradingScreen(runtime, remember { if (localDemo) null else DesktopTradovateLogin() }, updates = updates)
            }
        }
        if (customTitle) {
            val theme by runtime.theme.settings.collectAsState()
            CompositionLocalProvider(LocalDesktopTitleBarSlot provides titleSlot) {
                Column(Modifier.fillMaxSize()) {
                    TradingTheme(theme) { WindowsTitleBar(titleSlot, windowState, windowTitle, ::requestClose) }
                    Box(Modifier.weight(1f).fillMaxSize()) { content() }
                }
            }
        } else content()
        exitError?.let { error -> AlertDialog(onDismissRequest = { exitError = null },
            title = { Text("无法退出") }, text = { Text(error) },
            confirmButton = { TextButton(onClick = ::requestClose, modifier = Modifier.testTag("retry-workspace-exit")) { Text("重试") } },
            dismissButton = { TextButton(onClick = { exitError = null }) { Text("返回") } }) }
    }
}
