package com.unitrading.ui

import androidx.compose.runtime.staticCompositionLocalOf

internal class CommunityActions(val account: () -> Unit, val layouts: (String) -> Unit)
internal val LocalCommunity = staticCompositionLocalOf<CommunityActions?> { null }
