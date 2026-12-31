package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.unitrading.app.*
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyActivityTest {
    private val now = System.currentTimeMillis()
    private val b = CopyAccount("tdv", "B")
    private val fill = CopyReceipt("master-17", "child-1", "ord-A", 100, 100, 23, 1, 2, 3, 17, -0.25)
    private val first = CopyEvent(now, "ok", CopyEventKind.FILL, "desk", b, "NQH7", fill)
    private val skip = CopyEvent(now, "price skipped", CopyEventKind.SKIP, "desk",
        CopyAccount("rith", "C"), "NQH27", masterFill = fill.masterFill)

    @Test fun structuredExportEscapesAllTextAndDoesNotOverwriteExistingCsv() {
        val directory = Files.createTempDirectory("copy-export").toFile()
        try {
            val file = directory.resolve("copy.csv")
            exportCopyEvents(file, listOf(skip, first.copy(account = CopyAccount("tdv", "=malicious"),
                group = "token=private_value", message = "desk, A", receipt = fill.copy(fillPrice = "21846.25"))))
            val csv = file.readText()
            assertContains(csv, "master_fill,child_fill,order_id")
            assertContains(csv, "fill_quantity,fill_price")
            assertContains(csv, "\"21846.25\"")
            assertContains(csv, "\"desk, A\"")
            assertContains(csv, "\"'=malicious\"")
            assertFalse("private_value" in csv)
            assertContains(csv, "\"master-17\",\"child-1\",\"ord-A\",1,1,23,1,2,3,17,-0.25")
            assertTrue(csv.indexOf("ord-A") < csv.indexOf("price skipped"))
            assertFailsWith<java.nio.file.FileAlreadyExistsException> { exportCopyEvents(file, emptyList()) }
            assertEquals(csv, file.readText())
        } finally { directory.deleteRecursively() }
    }

    @Test fun filterAndLinkedResultsRespectTheGroupAndIncludeSkippedOrders() =
        runDesktopComposeUiTest(width = 440, height = 700) {
            val other = first.copy(group = "other", message = "different group")
            setContent {
                CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH) {
                    TradingTheme { CopyActivity(CopyView(events = listOf(first, skip, other))) {} }
                }
            }
            onNodeWithTag("copy-filter").performTextReplacement("nqh27")
            onNodeWithText("price skipped").assertExists()
            onNodeWithText("ok").assertDoesNotExist()
            onNodeWithText("All results for leader fill master-17").performClick()
            onNodeWithText("price skipped").assertExists()
            onNodeWithText("ok").assertExists()
            onNodeWithText("different group").assertDoesNotExist()
            onNodeWithTag("copy-issues").performClick()
            onNodeWithText("ok").assertDoesNotExist()
            onNodeWithText("price skipped").assertExists()
        }
}
