package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.unitrading.app.DesktopAppearance

internal val LocalDesktopUi = staticCompositionLocalOf { DesktopAppearance() }

// The desktop shell supplies a read-only badge for the exact broker and selected account.
// Compact clients and replay have no binding.
internal val LocalTicketRole = staticCompositionLocalOf<@Composable (String, String) -> String?> { { _, _ -> null } }
internal val LocalTicketCopyLabel = compositionLocalOf<String?> { null }
