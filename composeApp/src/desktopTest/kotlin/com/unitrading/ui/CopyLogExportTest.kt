package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.UiLanguage
import java.awt.EventQueue
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyLogExportTest {
    @Test fun csvOrdersEventsEscapesNamesAndDoesNotReplaceFiles() {
        val dir = Files.createTempDirectory("copy-csv").toFile()
        try {
            val file = dir.resolve("日志.csv")
            val logs = listOf(
                "2026-12-27 08:09:10.123  组A · 101 · NQH7 → MNQH7",
                "12-26 08:09:10  =1+1,\"名称\"\n第二行",
                "之前的记录",
            )
            exportCopyLog(file, logs)
            val csv = file.readText()
            assertEquals("\uFEFFsequence,local_time,event\r\n" +
                "1,\"\",\"之前的记录\"\r\n" +
                "2,\"12-26 08:09:10\",\"'=1+1,\"\"名称\"\" 第二行\"\r\n" +
                "3,\"2026-12-27 08:09:10.123\",\"组A · 101 · NQH7 → MNQH7\"\r\n", csv)
            assertFailsWith<FileAlreadyExistsException> { exportCopyLog(file, emptyList()) }
            assertEquals(csv, file.readText())
            assertEquals(listOf(file), dir.listFiles()!!.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun credentialLikeErrorMessagesAreExcluded() {
        val dir = Files.createTempDirectory("copy-errors").toFile()
        try {
            val file = dir.resolve("out.csv")
            val events = listOf("Bearer private_value", "AccessToken=private_value", "密码：private_value",
                "{\"password\":\"private_value\"}", "api-key:private_value", "eyJ123456789_private_value")
            exportCopyLog(file, events.map { "12-26 10:00:00  交易 · 暂停 · $it" })
            val result = file.readText()
            assertFalse("private_value" in result)
            assertEquals(events.size, result.lines().count { "[redacted]" in it })
        } finally { dir.deleteRecursively() }
    }

    @Test fun emptyThenCancelledThenSaved() = runDesktopComposeUiTest(width = 640, height = 200) {
        val dir = Files.createTempDirectory("copy-ui").toFile()
        val file = dir.resolve("out.csv")
        var events = emptyList<String>()
        var loading by mutableStateOf(true)
        val opened = AtomicInteger()
        try {
            setContent {
                CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH) {
                    DesktopCopyExportRow({ events }, loading = loading) {
                        check(EventQueue.isDispatchThread())
                        if (opened.incrementAndGet() == 1) null else file
                    }
                }
            }
            val row = onNodeWithTag(COPY_EXPORT_TAG)
            fun clickAndWait(expected: Int) {
                row.performClick()
                waitUntil(timeoutMillis = 10000) { opened.get() == expected && isEnabled().matches(row.fetchSemanticsNode()) }
            }
            onNodeWithText("Export copy trading log").assertExists()
            onNodeWithText("Loading history…").assertExists()
            row.assertIsNotEnabled()
            runOnIdle { loading = false }
            row.assertIsEnabled()
            clickAndWait(0)
            onNodeWithText("No copy trading activity to export").assertExists()
            runOnIdle { events = listOf("12-26 10:00:00  已保存 · 组1") }
            clickAndWait(1)
            assertFalse(file.exists())
            clickAndWait(2)
            assertContains(file.readText(), "已保存 · 组1")
        } finally { dir.deleteRecursively() }
    }

    @Test fun desktopSettingsSearchFindsExportEvenWhenPanelClosed() =
        runDesktopComposeUiTest(width = 950, height = 790) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
            val plugin = runtime.registry.plugins.first { it.accounts.isNotEmpty() }
            var tablet by mutableStateOf(false)
            var phone by mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP,
                    LocalTabletWorkspace provides tablet,
                    LocalCopyExportRow provides { DesktopCopyExportRow({ emptyList() }) }) {
                    TradingTheme {
                        SettingsPage(runtime, plugin, plugin.accounts.first().id, plugin.market.value, false,
                            onBroker = {}, onAccount = {}, onActivity = {}, onConnect = {}, onDisconnect = {},
                            onForgotten = {}, onSync = {}, onReset = {}, phone = phone)
                    }
                }
            }
            onNodeWithTag("settings-nav-SETTINGS_OTHER").performClick()
            onNodeWithTag(COPY_EXPORT_TAG).assertIsDisplayed()
            onNodeWithTag("settings-search").performTextReplacement("复制日志")
            onNodeWithTag(COPY_EXPORT_TAG).assertIsDisplayed().assertHasClickAction()
            runOnIdle { tablet = true }
            onNodeWithTag(COPY_EXPORT_TAG).assertDoesNotExist()
            runOnIdle { tablet = false; phone = true }
            onNodeWithTag(COPY_EXPORT_TAG).assertDoesNotExist()
        }
}
