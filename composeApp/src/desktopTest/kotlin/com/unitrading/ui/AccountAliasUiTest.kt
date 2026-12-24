package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.BrokerRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AccountAliasUiTest {
    private val store = MemorySnapshotStore()
    private val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
    private val plugin = runtime.registry.plugins.first()
    private val account = plugin.accounts.first()

    private fun ComposeUiTest.render() =
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) { Box(Modifier.requiredSize(400.dp, 800.dp)) { TradingScreen(runtime) } } }

    private fun ComposeUiTest.rename(picker: String, row: String, alias: String) {
        onNodeWithTag(picker).performClick()
        onNodeWithTag(row).performClick()
        onNodeWithTag("alias-field").performTextReplacement(alias)
        onNodeWithTag("alias-save").performClick()
    }

    private fun ComposeUiTest.capture(name: String) {
        val file = File("../artifacts/$name.png"); file.parentFile.mkdirs()
        ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", file)
    }

    @Test fun editingAnotherAccountDoesNotSelectIt() = runDesktopComposeUiTest(width = 420, height = 640) {
        val broker = RiskFixture()
        val registry = BrokerRegistry(listOf(broker))
        val aliases = AccountAliasesController(MemorySnapshotStore())
        val current = broker.accounts.first().id
        val other = broker.accounts.last().id
        val switches = mutableListOf<String>()
        val edits = mutableListOf<String>()
        setContent {
            TradingTheme {
                AccountContextBar(registry, broker, current, { switches.add(it) }, { switches.add(it) },
                    aliases = aliases, onRename = { edits.add(it.original) })
            }
        }
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-account-$current").assertIsSelected()
        onNodeWithTag("quick-account-$other").assertIsNotSelected()
        onNodeWithTag("rename-account-$other").performClick()
        runOnIdle {
            assertEquals(listOf(broker.accounts.last().name), edits)
            assertEquals(emptyList(), switches)
        }
        onNodeWithTag("quick-login-picker").performClick()
        onNodeWithTag("quick-login-${broker.descriptor.id}").assertIsSelected()
        onNodeWithTag("rename-login-${broker.descriptor.id}").performClick()
        runOnIdle {
            assertEquals(listOf(broker.accounts.last().name, broker.descriptor.name), edits)
            assertEquals(emptyList(), switches)
        }
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-account-$other").performClick()
        runOnIdle { assertEquals(listOf(other), switches) }
    }

    @Test fun anAccountAliasShowsFirstWithTheBrokersNameUnderItAndResets() = runDesktopComposeUiTest(width = 400, height = 800) {
        render()
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("rename-account-${account.id}").performClick()
        onNodeWithTag("alias-field").performTextReplacement("日内 50K")
        capture("account-alias-inline")
        onNodeWithTag("alias-save").performClick()
        waitUntil(timeoutMillis = 5000) { runtime.accountAliases.aliases.value.account(plugin.descriptor.id, account) == "日内 50K" }
        onNodeWithTag("quick-account-picker").assertTextContains("日内 50K")
        assertEquals("日内 50K", AccountAliasesController(store).aliases.value.account(plugin.descriptor.id, account), "saved on this device")

        onNodeWithTag("quick-account-menu").assertIsDisplayed()
        onNodeWithTag("quick-account-${account.id}").assertTextContains("日内 50K").assertTextContains(account.name, substring = true)
        capture("account-alias-picker")
        onNodeWithTag("quick-account-${account.id}").performClick()
        onNodeWithTag("nav-4").performClick()
        onNodeWithText("${plugin.descriptor.name} · 日内 50K").assertExists()

        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("rename-account-${account.id}").performClick()
        onNodeWithTag("alias-field").performTextClearance()
        onNodeWithTag("alias-save").performClick()
        waitUntil(timeoutMillis = 5000) { runtime.accountAliases.aliases.value.account(plugin.descriptor.id, account) == account.name }
        onNodeWithTag("quick-account-picker").assertTextContains(account.name)
        onNodeWithText("${plugin.descriptor.name} · ${account.name}").assertExists()
    }

    @Test fun aLoginAliasNamesTheLoginInThePickerAndInSettings() = runDesktopComposeUiTest(width = 400, height = 800) {
        render()
        rename("quick-account-picker", "rename-login-${plugin.descriptor.id}", "练习号")
        waitUntil(timeoutMillis = 5000) { runtime.accountAliases.aliases.value.login(plugin.descriptor) == "练习号" }
        onNodeWithTag("quick-account-picker").assertTextContains("练习号")
        onNodeWithTag("quick-login-${plugin.descriptor.id}").assertTextContains("练习号")
        onNodeWithTag("picker-close").performClick()
        onNodeWithTag("nav-3").performClick()
        onNodeWithTag("settings-account").assertTextContains("练习号 · ${account.currency}")
    }

    // Moving from phone to tablet removes the phone account bar, just as hiding it for the IME does.
    // The unfinished editor and its text must outlive that bar on both mobile platforms.
    private fun aliasSurvivesAccountBarRemoval(platform: ChartPlatform, login: Boolean) =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val width = mutableStateOf(400.dp)
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                Box(Modifier.requiredSize(width.value, 800.dp)) { TradingScreen(runtime) }
            } }
            val picker = if (login) "quick-login-picker" else "quick-account-picker"
            val row = if (login) "rename-login-${plugin.descriptor.id}" else "rename-account-${account.id}"
            onNodeWithTag(picker).performClick()
            onNodeWithTag(row).performClick()
            onNodeWithTag("alias-field").performTextReplacement("编辑中的别名")
            runOnIdle { width.value = 800.dp }
            onNodeWithTag("tablet-workspace-header").assertExists()
            onNodeWithTag("alias-field").assertTextContains("编辑中的别名")
            onNodeWithTag("alias-field").performTextReplacement("继续输入后保存")
            onNodeWithTag("alias-save").performClick()
            onNodeWithTag("alias-field").assertDoesNotExist()
            val saved = AccountAliasesController(store).aliases.value
            assertEquals("继续输入后保存", if (login) saved.login(plugin.descriptor) else saved.account(plugin.descriptor.id, account))
        }

    @Test fun androidLoginAliasSurvivesAccountBarRemoval() = aliasSurvivesAccountBarRemoval(ChartPlatform.ANDROID, true)
    @Test fun androidAccountAliasSurvivesAccountBarRemoval() = aliasSurvivesAccountBarRemoval(ChartPlatform.ANDROID, false)
    @Test fun iosLoginAliasSurvivesAccountBarRemoval() = aliasSurvivesAccountBarRemoval(ChartPlatform.IOS, true)
    @Test fun iosAccountAliasSurvivesAccountBarRemoval() = aliasSurvivesAccountBarRemoval(ChartPlatform.IOS, false)

    @Test fun orderHeaderUsesPlatformAliasAndFallsBackToOriginalName() = runDesktopComposeUiTest(width = 1400, height = 900) {
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1400.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("order-platform").assertTextContains("模拟预览").performClick()
        fun verifyPlatform(name: String) {
            onNode(hasText(name) and hasAnyAncestor(isPopup())).assertIsDisplayed()
        }
        verifyPlatform(plugin.descriptor.name)
        runBlocking { runtime.accountAliases.setLogin(plugin.descriptor.id, "Funednext") }
        verifyPlatform("Funednext")
        runBlocking { runtime.accountAliases.setLogin(plugin.descriptor.id, "") }
        verifyPlatform(plugin.descriptor.name)
    }

    @Test fun anAliasThatCannotBeSavedKeepsTheEditorOpenWithTheReason() = runDesktopComposeUiTest(width = 400, height = 800) {
        val failing = object : SnapshotStore by store {
            override fun write(key: String, value: String) { if (key == AccountAliasesController.KEY) error("disk full") else store.write(key, value) }
        }
        val local = TradingRuntime(failing, includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) { Box(Modifier.requiredSize(400.dp, 800.dp)) { TradingScreen(local) } } }
        rename("quick-account-picker", "rename-account-${account.id}", "日内")
        onNodeWithTag("alias-field").assertExists()
        waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("picker-alias-status").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("账户别名保存失败，别名未变更。").assertExists()
        onNodeWithTag("alias-cancel").performClick()
        onNodeWithTag("quick-account-picker").assertTextContains(account.name)
    }
}
