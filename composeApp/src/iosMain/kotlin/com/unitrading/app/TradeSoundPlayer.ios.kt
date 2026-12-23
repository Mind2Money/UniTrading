package com.unitrading.app

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechUtterance
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoiceGender
import platform.Foundation.NSData
import platform.Foundation.create
import unitrading.composeapp.generated.resources.Res
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
@Composable
internal actual fun rememberTradeSoundPlayer(): TradeSoundPlayer = remember { AppleFillPlayer() }

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class AppleFillPlayer : TradeSoundPlayer {
    override suspend fun play(resourcePath: String) = playClip(Res.readBytes(resourcePath), 100)
    override suspend fun playClip(bytes: ByteArray, volume: Int) {
        withContext(Dispatchers.Main) {
            val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
            val player = AVAudioPlayer(data = data, error = null)
            try {
                player.numberOfLoops = 0
                player.volume = volume / 100f
                check(player.prepareToPlay() && player.play()) { "Audio playback unavailable" }
                while (player.playing) delay(20)
            } finally { player.stop() }
        }
    }

    override suspend fun speak(text: String, english: Boolean, volume: Int) {
        withContext(Dispatchers.Main) {
            val synth = AVSpeechSynthesizer()
            val utterance = AVSpeechUtterance.speechUtteranceWithString(text)
            val locale = if (english) "en-US" else "zh-CN"
            val voices = AVSpeechSynthesisVoice.speechVoices().filterIsInstance<AVSpeechSynthesisVoice>().filter {
                it.gender == AVSpeechSynthesisVoiceGender.AVSpeechSynthesisVoiceGenderFemale &&
                    it.language.startsWith(locale.take(3), ignoreCase = true)
            }
            utterance.voice = requireNotNull(voices.firstOrNull { it.language.equals(locale, true) } ?: voices.firstOrNull())
            utterance.volume = volume / 100f
            try {
                synth.speakUtterance(utterance)
                delay(80)
                while (synth.speaking) delay(30)
            } finally { synth.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate) }
        }
    }
}
