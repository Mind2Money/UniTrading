package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.UiLanguage
import com.unitrading.app.TradingRuntime
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.tradovate.*
import com.unitrading.broker.diagnostics.ApiBroker
import com.unitrading.broker.diagnostics.RequestJournal
import com.unitrading.rithmic.RithmicWire
import com.unitrading.rithmic.RithmicWireSocket
import com.unitrading.rithmic.rithmicSystemNames
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ApiLogExportTest {
    @Test fun settingsRowIsLocalized() = runDesktopComposeUiTest(width = 550, height = 160) {
        setContent {
            CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH) { DesktopApiExportRow() }
        }
        onNodeWithTag("settings-export-api-log").assertHasClickAction()
        onNodeWithText("Export API log").assertExists()
        onNodeWithText("Tradovate / Rithmic", substring = true).assertExists()
    }

    @Test fun settingsSearchShowsExactlyOneOriginalExportRowForEitherBroker() =
        runDesktopComposeUiTest(width = 1240, height = 900) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP,
                    LocalApiExportRow provides { DesktopApiExportRow() }) { TradingScreen(runtime) }
            }
            onNodeWithTag("open-settings").performClick()
            for (query in listOf("Rithmic API", "TDV API", "导出API日志")) {
                onNodeWithTag("settings-search").performTextReplacement(query)
                waitForIdle()
                onNodeWithTag("settings-export-api-log").assertIsDisplayed().assertHasClickAction()
            }
        }

    @Test fun oneArchiveSeparatesBothBrokersWithinTheSameMinute() = runTest {
        val saved = ApiRequestLog.journal
        val log = RequestJournal(10, { 1_800_000_000_000L }, testScheduler.timeSource)
        val dir = Files.createTempDirectory("combined-log-test").toFile()
        ApiRequestLog.install(log)
        try {
            val rithmic = object : RithmicWire {
                override suspend fun socket(url: String) = object : RithmicWireSocket {
                    override suspend fun send(bytes: ByteArray) { error("private-error-for-$url") }
                    override suspend fun receive(): ByteArray? = awaitCancellation()
                    override suspend fun close() {}
                }
                override fun close() {}
            }
            val gateway = "wss://private-test.rithmic.com:443"
            assertFailsWith<IllegalStateException> { rithmicSystemNames(gateway, rithmic) }
            log.start(ApiBroker.TRADOVATE, null, "WS", "authorize", ApiSource.AUTH, "", false)(200, "RESPONSE")
            val zipFile = dir.resolve("requests.zip")
            assertEquals(2, exportApiLog(zipFile, ApiRequestLog.snapshot()))
            ZipFile(zipFile).use { zip ->
                assertEquals(4, zip.size())
                fun rows(name: String): List<Map<String, String>> {
                    val csv = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                    assertFalse("private" in csv || "rithmic.com" in csv)
                    val lines = csv.removePrefix("\uFEFF").trimEnd().lines()
                    val header = lines.first().split(',')
                    return lines.drop(1).map { row ->
                        val values = row.split(',')
                        assertEquals(header.size, values.size)
                        header.zip(values).toMap()
                    }
                }
                val requests = rows("requests.csv")
                assertEquals(listOf("RITHMIC", "TRADOVATE"), requests.map { it["broker"] })
                val first = requests.first()
                assertEquals("systemInfo", first["endpoint"])
                assertEquals("PROBE", first["plant"])
                assertEquals("16", first["template_id"])
                assertEquals("NETWORK", first["response"])
                assertEquals("", first["status"])
                assertEquals("200", requests.last()["status"])
                for (name in listOf("endpoints.csv", "minutes.csv")) {
                    val totals = rows(name)
                    assertEquals(2, totals.size)
                    assertEquals(setOf("RITHMIC", "TRADOVATE"), totals.map { it["broker"] }.toSet())
                    assertTrue(totals.all { it["requests"] == "1" && it["status_429"] == "0" })
                    assertEquals("1", totals.single { it["broker"] == "RITHMIC" }["network_errors"])
                }
            }
        } finally {
            ApiRequestLog.install(saved)
            dir.deleteRecursively()
        }
    }

    @Test fun emptyExportDoesNotOverwriteAnExistingFile() {
        val folder = Files.createTempDirectory("log-test").toFile()
        try {
            val file = folder.resolve("out.zip")
            val empty = ApiLogSnapshot(0, emptyList())
            assertEquals(0,exportApiLog(file, empty))
            val original = file.readBytes()
            assertFailsWith<java.nio.file.FileAlreadyExistsException> { exportApiLog(file, empty) }
            assertContentEquals(original, file.readBytes())
            assertEquals(1,folder.listFiles()!!.size)
        } finally { folder.deleteRecursively() }
    }

    @Test fun deniedLoginIsCountedOnceInEveryCsvWithoutSensitiveContents() = runTest {
        val wire = object : TradovateWire {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String,
                path: String, body: JsonObject?): JsonElement = throw TradovateRemoteException(429, "private_error")
            override suspend fun socket(url: String): TradovateWireSocket = error("Unexpected socket")
            override fun close() {}
        }
        ApiRequestLog.enable()
        val before = ApiRequestLog.snapshot().total
        val session = TradovateSession(TradovateEnvironment.DEMO,"private_access_token",null,91001723,"private_account",4102444800000)
        val broker = TradovateBroker(session,wire,CoroutineScope(backgroundScope.coroutineContext +
            SupervisorJob(backgroundScope.coroutineContext.job)),budgets=TradovateRequestBudgets(testScheduler.timeSource))
        val dir=Files.createTempDirectory("request-log-test").toFile()
        try {
            assertTrue(runCatching { broker.connect() }.isFailure)
            val real = ApiRequestLog.snapshot().requests.filter { it.number > before }
            assertEquals(1,real.size)
            val file = dir.resolve("test.zip")
            assertEquals(1,exportApiLog(file, ApiLogSnapshot(1,real)))
            ZipFile(file).use { zip ->
                assertEquals(4,zip.size())
                fun read(name: String) = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                for (name in listOf("minutes.csv","requests.csv","endpoints.csv")) {
                    val csv = read(name)
                    assertFalse(csv.contains("private_") || csv.contains("91001723"))
                    assertEquals(2,csv.trim().lines().size)
                }
                assertContains(read("requests.csv"),",REST,account/list,")
                assertContains(read("requests.csv"),",429,HTTP_429,")
                assertContains(read("minutes.csv"),",1,0,0,1,0,1,")
                assertContains(read("endpoints.csv"),",1,0,1,0,0,0,0,")
            }
        } finally { broker.disconnect();dir.deleteRecursively() }
    }
}
