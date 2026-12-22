package com.unitrading.ui

import androidx.compose.ui.input.key.*

internal fun KeyEvent.replayChord(): String? =
    if (key == Key.Spacebar && !isCtrlPressed && !isAltPressed && !isShiftPressed && !isMetaPressed) "Space"
    else tradingChord()

private val keyNames = buildMap {
    listOf(Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
        Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z)
        .forEachIndexed { i, k -> put(k, ('A' + i).toString()) }
    listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)
        .forEachIndexed { i, k -> put(k, i.toString()) }
    listOf(Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4, Key.NumPad5, Key.NumPad6,
        Key.NumPad7, Key.NumPad8, Key.NumPad9).forEachIndexed { i, k -> put(k, "Num$i") }
    listOf(Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12)
        .forEachIndexed { i, k -> put(k, "F${i + 1}") }
    put(Key.DirectionUp, "↑"); put(Key.DirectionDown, "↓")
    put(Key.Minus, "-"); put(Key.Equals, "=")
    put(Key.NumPadAdd, "NumAdd"); put(Key.NumPadSubtract, "NumSub")
}

internal fun KeyEvent.tradingChord(): String? {
    val name = keyNames[key] ?: return null
    return buildString {
        if (isCtrlPressed) append("Ctrl+")
        if (isAltPressed) append("Alt+")
        if (isShiftPressed) append("Shift+")
        if (isMetaPressed) append("Meta+")
        append(name)
    }
}
