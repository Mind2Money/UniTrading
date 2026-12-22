package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.UiLanguage
import com.unitrading.tradovate.*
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
        onNodeWithText("Export Tradovate API log").assertExists()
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
