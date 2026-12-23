package com.unitrading.app

import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import android.speech.tts.UtteranceProgressListener
import android.media.MediaDataSource
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import unitrading.composeapp.generated.resources.Res
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Composable
internal actual fun rememberTradeSoundPlayer(): TradeSoundPlayer {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember(context) { AndroidFillPlayer(context) }
}

private class AndroidFillPlayer(private val context: android.content.Context) : TradeSoundPlayer {
    override suspend fun play(resourcePath: String) = playClip(Res.readBytes(resourcePath), 100)
    override suspend fun playClip(bytes: ByteArray, volume: Int) {
        withContext(Dispatchers.Main) {
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                player.isLooping = false
                player.setVolume(volume / 100f, volume / 100f)
                player.setDataSource(object : MediaDataSource() {
                    override fun getSize() = bytes.size.toLong()
                    override fun close() {}
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (size == 0) return 0
                        if (position < 0 || position >= bytes.size) return -1
                        val count = minOf(size, bytes.size - position.toInt())
                        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                        return count
                    }
                })
                suspendCancellableCoroutine<Unit> { continuation ->
                    player.setOnPreparedListener { if (continuation.isActive) it.start() }
                    player.setOnCompletionListener { if (continuation.isActive) continuation.resume(Unit) }
                    player.setOnErrorListener { _, what, extra ->
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Audio playback failed: $what/$extra"))
                        true
                    }
                    player.prepareAsync()
                }
            } finally { player.release() }
        }
    }

    override suspend fun speak(text: String, english: Boolean, volume: Int) {
        withContext(Dispatchers.Main) {
            val ready = CompletableDeferred<Int>()
            val tts = TextToSpeech(context) { ready.complete(it) }
            try {
                check(ready.await() == TextToSpeech.SUCCESS)
                val locale = if (english) java.util.Locale.US else java.util.Locale.SIMPLIFIED_CHINESE
                // Android has no standard gender field. Require an explicit engine label and
                // avoid a network voice or the engine's unlabelled default.
                val offline = tts.voices.orEmpty().filter {
                    !it.isNetworkConnectionRequired && it.locale.language == locale.language &&
                        (femaleVoiceLabel.containsMatchIn(it.name) || it.features.orEmpty().any(femaleVoiceLabel::containsMatchIn))
                }
                val voice = offline.firstOrNull { it.locale.country == locale.country } ?: offline.firstOrNull()
                check(voice != null && tts.setVoice(voice) == TextToSpeech.SUCCESS && tts.voice?.name == voice.name)
                val done = CompletableDeferred<Boolean>()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { done.complete(true) }
                    @Deprecated("Android legacy TTS callback")
                    override fun onError(utteranceId: String?) { done.complete(false) }
                })
                val args = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume / 100f) }
                check(tts.speak(text, TextToSpeech.QUEUE_FLUSH, args, "trade-fill") == TextToSpeech.SUCCESS)
                check(done.await())
            } finally { tts.stop(); tts.shutdown() }
        }
    }
}


private val femaleVoiceLabel = Regex("""(?i)(?:^|[^a-z])(?:female|woman|f[0-9]+)(?:[^a-z]|$)|女声|女聲""")
