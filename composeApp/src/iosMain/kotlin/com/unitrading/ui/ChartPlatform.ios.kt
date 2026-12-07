package com.unitrading.ui

import platform.Foundation.NSProcessInfo

internal actual val nativeChartPlatform = ChartPlatform.IOS
internal actual val nativeProcessorCount: Int get() = NSProcessInfo.processInfo.activeProcessorCount.toInt()
