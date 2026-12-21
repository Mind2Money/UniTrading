package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.drawing.*
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PrivateTemplatesTest {
    private val tool=DrawingTool.TREND_LINE
    private val draft=Drawing("example",tool,emptyList(),DrawingStyle("#123456",3f),text="DO_NOT_SYNC_THIS")
    private val preset=DrawingDefaults.of(draft)
    private val wire=Json { encodeDefaults=true }
    private val rev="a".repeat(24)
    private fun page(entries:List<AccountDrawingTemplates.Entry>) =
        wire.encodeToString(AccountDrawingTemplates.Page(tool.name,entries)).encodeToByteArray()

    @Test fun lateResponseAndIncorrectRevisionCannotShowSuccess() = runBlocking {
        var current=1L
        var calls=0
        val client=AccountDrawingTemplates({current}) { _,_->
            calls++
            if (calls==1) current++
            page(listOf(AccountDrawingTemplates.Entry("A",rev,preset)))
        }
        assertFails { client.list(1,tool) }
        assertFails { client.edit(1,tool,"A",rev,null) }
        assertEquals(1,calls)
        assertFails { client.edit(2,tool,"A",rev,preset) }
        assertFails { client.edit(2,tool,"A",rev,null) }
        assertEquals(3,calls)
    }
    @Test fun invalidOrDuplicateEntryCannotReplaceAList() = runBlocking {
        val entry=AccountDrawingTemplates.Entry("A",rev,preset)
        for (rows in listOf(listOf(entry,entry),listOf(entry.copy(revision="")))) {
            assertFails { AccountDrawingTemplates({1L}) { _,_-> page(rows) }.list(1L,tool) }
        }
    }
    private fun DesktopComposeUiTest.ready(tag: String) {
        val end=System.nanoTime()+8_000_000_000L
        do {
            Thread.sleep(25)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            if (onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()) return
        } while(System.nanoTime()<end)
        onNodeWithTag(tag).assertIsEnabled()
    }
    @Test fun deviceUploadKeepsLocalAndCommunityDeleteDoesNotTouchIt() {
        for (width in listOf(390,950)) runDesktopComposeUiTest(width=width,height=800) {
            val local=DrawingTemplates(MemorySnapshotStore())
            runBlocking { local.edit(tool,"Blue",null,preset) }
            val calls=mutableListOf<String>()
            var entries=emptyList<AccountDrawingTemplates.Entry>()
            val actions=CommunityActions({},{})
            actions.drawingTemplates=AccountDrawingTemplates({1L}) { _,body ->
                assertFalse(body.decodeToString().contains("DO_NOT_SYNC_THIS"))
                val request=wire.parseToJsonElement(body.decodeToString()).jsonObject
                val op=request.getValue("op").jsonPrimitive.content
                calls.add(op)
                when(op) {
                    "save" -> {
                        assertEquals("",request.getValue("revision").jsonPrimitive.content)
                        entries=listOf(AccountDrawingTemplates.Entry("Blue",rev,preset))
                    }
                    "delete" -> {
                        assertEquals(rev,request.getValue("revision").jsonPrimitive.content)
                        entries=emptyList()
                    }
                    "list" -> Unit
                    else -> error("Unexpected route")
                }
                page(entries)
            }
            setContent {
                CompositionLocalProvider(LocalCommunity provides actions) {
                    TradingTheme { DrawingTemplateDialog(local,draft,true,false,{}) { _,_-> } }
                }
            }
            ready("template-name")
            onNodeWithTag("templates-local").performClick()
            ready("template-upload-0")
            onNodeWithTag("template-upload-0").performClick()
            ready("template-name")
            onNodeWithTag("templates-account").performClick()
            ready("template-delete-0")
            onNodeWithTag("template-delete-0").performClick()
            onNodeWithTag("template-confirm").performClick()
            ready("template-name")
            onNodeWithTag("template-apply-0").assertDoesNotExist()
            assertEquals(listOf("list","save","list","delete"),calls)
            assertEquals(preset,runBlocking { local.list(tool).getValue("Blue") })
        }
    }
    @Test fun exportWithoutFileDialogShowsAbsolutePathAndSupportsRepeatedSaves() =
        runDesktopComposeUiTest(width=900,height=370) {
            val home=Files.createTempDirectory("测试 目录").toFile()
            val before=System.getProperty("user.home")
            try {
                System.setProperty("user.home",home.absolutePath)
                setContent { TradingTheme { DesktopApiExportRow() } }
                val dest=File(home,"UniTrading/Logs")
                repeat(2) { i ->
                    onNodeWithTag("settings-export-api-log").performClick()
                    ready("settings-export-api-log")
                    val files=dest.listFiles().orEmpty()
                    assertEquals(i+1,files.size)
                    assertTrue(files.all { it.name.startsWith("UniTrading-API-") && it.extension=="zip" })
                    assertTrue(files.any { onAllNodesWithText(it.absolutePath,substring=true).fetchSemanticsNodes().isNotEmpty() })
                    for(file in files) ZipFile(file).use { assertNotNull(it.getEntry("requests.csv")) }
                }
            } finally {
                System.setProperty("user.home",before)
                home.deleteRecursively()
            }
        }
}
