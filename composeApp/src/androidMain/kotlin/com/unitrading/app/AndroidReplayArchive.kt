package com.unitrading.app

import android.content.res.AssetManager
import java.io.FileNotFoundException
import java.io.IOException

fun TradingRuntime.useBundledAndroidReplay(assets: AssetManager) {
    replayHistoryArchive = jvmReplayArchive { name ->
        val descriptor = try {
            assets.openFd("replay-data/$name")
        } catch (_: FileNotFoundException) {
            return@jvmReplayArchive null
        }
        try {
            JvmReplayArchiveInput(descriptor.createInputStream(), descriptor.startOffset, descriptor.length)
        } catch (failure: IOException) {
            descriptor.close()
            throw failure
        }
    }
}
