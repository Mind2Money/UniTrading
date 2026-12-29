package com.unitrading.chart

// Custom runtimes can omit jdk.management. Do not change the VM's profiling settings.
private val allocationMeter: (() -> Long)? by lazy {
    runCatching {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        if (bean != null && bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled)
            ({ bean.currentThreadAllocatedBytes }) else null
    }.getOrNull()
}

internal actual fun pineAllocatedBytes(): Long? =
    allocationMeter?.let { read -> runCatching { read() }.getOrNull()?.takeIf { it >= 0 } }
