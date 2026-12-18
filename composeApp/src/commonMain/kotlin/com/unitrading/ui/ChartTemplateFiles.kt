package com.unitrading.ui

import androidx.compose.runtime.Composable

internal class TemplateFiles(val read: () -> Unit, val write: (ByteArray) -> Unit)

@Composable
internal expect fun rememberTemplateFiles(onRead: (Result<ByteArray>) -> Unit, onWrite: (Result<Unit>) -> Unit): TemplateFiles
