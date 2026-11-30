package com.unitrading.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.CredentialStore
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

class HyperpropKeyUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savedKeyIsNeverShownAndReplacementIsAPasswordField() {
        val store = object : CredentialStore {
            var value: String? = null
            override suspend fun read() = value
            override suspend fun write(value: String) { this.value = value }
            override suspend fun clear() { value = null }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), credentialStore = store)
        runBlocking { assertTrue(runtime.savedLogins.saveHyperpropKey("hpp_never_display_this")) }
        compose.setContent { TradingTheme { HyperpropConnectionDialog(runtime, {}, {}) } }
        compose.onNodeWithTag("hyperprop-saved-key").assertTextContains("••••", substring = true)
        compose.onNodeWithText("hpp_never_display_this", substring = true).assertDoesNotExist()
        compose.onNodeWithText("更换密钥").performClick()
        val field = compose.onNodeWithTag("hyperprop-api-key")
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput("hpp_new_test_key")
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
    }
}
