package com.unitrading.ui

internal actual val nativeChartPlatform = ChartPlatform.DESKTOP
internal actual val nativeProcessorCount: Int get() = Runtime.getRuntime().availableProcessors()
