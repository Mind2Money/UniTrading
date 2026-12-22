package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals

class LicenseGateTest {
    @get:Rule val compose = createComposeRule()
    private val key = testLicenseKey("key-ui", "ui-test-key-123")
    private var now = 1_800_000_000_000L
    private fun license(store: CredentialStore) = LicenseController(store, OfflineLicenseVerifier(listOf(key)), clock = { now })

    /** Saved broker logins; reading them means the trading UI started restoring connections. */
    private class SavedLogins : CredentialStore {
        var reads = 0
        override suspend fun read(): String? { reads++; return null }
        override suspend fun write(value: String) {}
        override suspend fun clear() {}
    }

    /** The key as drawn, after the field's visual transformation. */
    private fun displayedKey(): String {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("license-key").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.first().layoutInput.text.text
    }

    private fun capture(name: String) {
        val target = File("../artifacts/$name.png"); target.parentFile.mkdirs()
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", target)
    }

    @Test fun activationFitsAboveTheKeyboard() {
        val runtime = TradingRuntime(MemorySnapshotStore())
        val license = license(TestLicenseStore())
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(360.dp, 300.dp)) {
                    LicenseGate(license, runtime.theme, runtime.tradingPreferences) {
                        Text("Activated", Modifier.testTag("test-activated"))
                    }
                }
            }
        }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.REQUIRED }
        compose.onNodeWithTag("license-key").assertIsDisplayed().performTextInput("ui-test-key-123")
        compose.onNodeWithTag("license-submit").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE }
        compose.onNodeWithTag("test-activated").assertIsDisplayed()
    }

    @Test fun activationAndSignInShareLanguageWithoutResettingTheCodeOrOpeningALogin() {
        val store = MemorySnapshotStore()
        val saved = SavedLogins()
        val runtime = TradingRuntime(store, credentialStore = saved)
        val license = license(TestLicenseStore())
        val preferences = runtime.tradingPreferences
        compose.setContent {
            val language = preferences.preferences.collectAsState().value.language
            CompositionLocalProvider(LocalLanguage provides language) {
                LicenseGate(license, runtime.theme, preferences) { TradingScreen(runtime) }
            }
        }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.REQUIRED }
        val en = compose.onNodeWithTag("login-language-ENGLISH")
        val zh = compose.onNodeWithTag("login-language-CHINESE")
        zh.assertIsSelected().assertTextEquals("简体中文")
        compose.onNodeWithTag("license-key").performTextInput("ui-test-key-123")
        en.performClick()
        compose.waitUntil(5_000) { preferences.preferences.value.language == UiLanguage.ENGLISH }
        compose.onNodeWithText("Enter activation code").assertIsDisplayed()
        compose.onNodeWithTag("license-submit").assertTextEquals("Verify and enter")
        assertEquals("•".repeat(15), displayedKey())
        assertEquals(0, saved.reads)
        compose.onNodeWithTag("license-submit").performClick()
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE && saved.reads > 0 }
        en.assertIsSelected()
        zh.assertTextEquals("Chinese")
        compose.onNodeWithTag("welcome-login").assertTextEquals("Sign in to Tradovate")
        assertEquals(UiLanguage.ENGLISH, TradingPreferencesController(store).preferences.value.language)
        zh.performClick()
        compose.waitUntil(5_000) { preferences.preferences.value.language == UiLanguage.CHINESE }
        compose.onNodeWithText("登录交易账户").assertIsDisplayed()
        compose.onNodeWithTag("welcome-login").assertTextEquals("登录 Tradovate")
        assertEquals(UiLanguage.CHINESE, TradingPreferencesController(store).preferences.value.language)
        assertEquals(LicenseStatus.ACTIVE, license.state.value.status)
    }

    @Test fun signInLanguageCanBeChangedBeforeConnectingAndPersistsAcrossRestart() {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, credentialStore = SavedLogins())
        compose.setContent { TradingScreen(runtime) }
        compose.onNodeWithTag("login-language-CHINESE").assertIsSelected()
        compose.onNodeWithTag("login-language-ENGLISH").performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.language == UiLanguage.ENGLISH }
        compose.onNodeWithTag("welcome-login").assertTextEquals("Sign in to Tradovate").performClick()
        compose.onNodeWithText("Connect Tradovate").assertIsDisplayed()
        compose.onNodeWithText("Open official sign-in page").assertIsDisplayed()
        compose.onNodeWithTag("cancel-login").performClick()
        assertEquals(UiLanguage.ENGLISH, TradingRuntime(store).tradingPreferences.preferences.value.language)
    }

    @Test fun tradingAndSavedLoginsStayClosedUntilAValidKeyIsEntered() {
        val logins = SavedLogins()
        val runtime = TradingRuntime(MemorySnapshotStore(), credentialStore = logins)
        val store = TestLicenseStore()
        val license = license(store)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.75f)) {
            Box(Modifier.requiredSize(400.dp, 740.dp)) { LicenseGate(license, runtime.theme) { TradingScreen(runtime) } }
        } }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.REQUIRED }
        compose.onNodeWithTag("license-gate").assertIsDisplayed()
        compose.onNodeWithTag("welcome-login").assertDoesNotExist()
        compose.onNodeWithTag("license-submit").assertIsNotEnabled()
        capture("license-gate-phone")

        compose.onNodeWithTag("license-key").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).performTextInput("wrong-key-000")
        assertEquals("•".repeat(13), displayedKey())
        compose.onNodeWithTag("license-reveal").assertContentDescriptionEquals("显示授权码").performClick()
        assertEquals("wrong-key-000", displayedKey())
        compose.onNodeWithTag("license-reveal").assertContentDescriptionEquals("隐藏授权码").performClick()
        assertEquals("•".repeat(13), displayedKey())
        compose.onNodeWithTag("license-submit").performClick()
        compose.waitUntil(5_000) { license.state.value.message != null }
        compose.onNodeWithTag("license-message", useUnmergedTree = true).assertTextEquals("授权码无效，还可尝试 4 次。")
        capture("license-gate-wrong-key")
        assertEquals(0, logins.reads)

        compose.onNodeWithTag("license-key").performTextReplacement("ui-test-key-123")
        compose.onNodeWithTag("license-key").performImeAction()
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE }
        compose.onNodeWithTag("welcome-login").assertIsDisplayed()
        compose.onNodeWithTag("license-gate").assertDoesNotExist()
        compose.waitUntil(5_000) { logins.reads > 0 }
    }

    @Test fun activatedInstallationOpensWithoutTheGate() {
        val store = TestLicenseStore()
        runBlocking { license(store).activate("ui-test-key-123") }
        val license = license(store)
        val runtime = TradingRuntime(MemorySnapshotStore())
        compose.setContent { LicenseGate(license, runtime.theme) { Text("trading", Modifier.testTag("content")) } }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE }
        compose.onNodeWithTag("content").assertIsDisplayed()
        compose.onNodeWithTag("license-key").assertDoesNotExist()
    }

    @Test fun lockedAttemptsDisableSubmitUntilTheWaitEnds() {
        val store = TestLicenseStore()
        runBlocking { license(store).apply { repeat(5) { activate("wrong-key-$it") } } }
        val license = license(store)
        val runtime = TradingRuntime(MemorySnapshotStore())
        compose.setContent { LicenseGate(license, runtime.theme) { Text("trading", Modifier.testTag("content")) } }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.REQUIRED }
        compose.onNodeWithTag("license-key").performTextInput("ui-test-key-123")
        compose.onNodeWithTag("license-submit").assertIsNotEnabled()
        compose.onNodeWithTag("license-message", useUnmergedTree = true).assertTextEquals("输错次数过多，请在 30 秒后重试。")
        now += 30_000
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("license-message", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("license-submit").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE }
        compose.onNodeWithTag("content").assertIsDisplayed()
    }

    @Test fun unsavedActivationIsReportedOverTheApp() {
        val store = TestLicenseStore().apply { failWrite = true }
        val license = license(store)
        val runtime = TradingRuntime(MemorySnapshotStore())
        compose.setContent { LicenseGate(license, runtime.theme) { Text("trading", Modifier.testTag("content")) } }
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.REQUIRED }
        compose.onNodeWithTag("license-key").performTextInput("ui-test-key-123")
        compose.onNodeWithTag("license-submit").performClick()
        compose.waitUntil(5_000) { license.state.value.status == LicenseStatus.ACTIVE }
        compose.onNodeWithText("授权未保存").assertIsDisplayed()
        compose.onNodeWithTag("license-notice-ok").performClick()
        compose.onNodeWithText("授权未保存").assertDoesNotExist()
        compose.onNodeWithTag("content").assertIsDisplayed()
    }
}
