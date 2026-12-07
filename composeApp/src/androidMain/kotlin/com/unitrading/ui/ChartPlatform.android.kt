package com.unitrading.ui

internal actual val nativeChartPlatform = ChartPlatform.ANDROID
internal actual val nativeProcessorCount: Int get() = Runtime.getRuntime().availableProcessors()
