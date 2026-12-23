package com.unitrading.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import kotlinx.coroutines.*
import unitrading.composeapp.generated.resources.Res
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.*
import kotlin.math.log10

@Composable
internal actual fun rememberTradeSoundPlayer(): TradeSoundPlayer = remember { DesktopFillPlayer() }

internal fun decodeFillAudio(bytes: ByteArray): AudioInputStream {
    if (bytes.size >= 4 && bytes.decodeToString(0, 4) == "RIFF")
        return AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
    val stream = Bitstream(ByteArrayInputStream(bytes))
    val decoder = Decoder()
    val pcm = ByteArrayOutputStream()
    var format: AudioFormat? = null
    try {
        while (true) {
            val header = stream.readFrame() ?: break
            val frame = decoder.decodeFrame(header, stream) as SampleBuffer
            if (format == null) format = AudioFormat(frame.sampleFrequency.toFloat(), 16, frame.channelCount, true, false)
            val buffer = frame.buffer
            for (i in 0 until frame.bufferLength) {
                val value = buffer[i].toInt()
                pcm.write(value and 255)
                pcm.write(value ushr 8)
            }
            stream.closeFrame()
            if (pcm.size() >= format.frameRate * format.frameSize * 8) break
        }
    } finally { stream.close() }
    val f = requireNotNull(format)
    return AudioInputStream(ByteArrayInputStream(pcm.toByteArray()), f, pcm.size().toLong() / f.frameSize)
}

private class DesktopFillPlayer : TradeSoundPlayer {
    private val cache = LinkedHashMap<Pair<String, Boolean>, ByteArray>()

    override suspend fun play(resourcePath: String) = playClip(Res.readBytes(resourcePath), 100)

    override suspend fun playClip(bytes: ByteArray, volume: Int) = withContext(Dispatchers.IO) {
        if (volume <= 0) return@withContext
        decodeFillAudio(bytes).use { audio ->
            val f = audio.format
            require(f.frameSize in 1..16 && f.frameRate in 1000f..192000f && f.channels in 1..2)
            // A malformed WAV header must not cause Clip to allocate an unbounded buffer.
            val limit = minOf(f.frameRate.toInt() * 8, (4 * 1024 * 1024) / f.frameSize)
            val pcm = audio.readNBytes(limit * f.frameSize)
            require(pcm.isNotEmpty())
            AudioSystem.getClip().use { clip ->
                try {
                    clip.open(f, pcm, 0, pcm.size - pcm.size % f.frameSize)
                    if (clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                        val gain = clip.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                        gain.value = (20f * log10(volume / 100f)).coerceIn(gain.minimum, gain.maximum)
                    }
                    ensureActive()
                    clip.start()
                    delay(20)
                    while (clip.isRunning || clip.framePosition < clip.frameLength) delay(20)
                } finally { clip.stop() }
            }
        }
    }

    override suspend fun speak(text: String, english: Boolean, volume: Int) = withContext(Dispatchers.IO) {
        val key = text to english
        val bytes = synchronized(cache) { cache[key] } ?: synthesize(text, english).also {
            synchronized(cache) {
                if (cache.size >= 32) cache.remove(cache.keys.first())
                cache[key] = it
            }
        }
        playClip(bytes, volume)
    }

    private suspend fun synthesize(text: String, english: Boolean): ByteArray {
        val audio = Files.createTempFile("unitrading-voice-", ".wav")
        try {
            val os = System.getProperty("os.name")
            val builder = when {
                os.startsWith("Windows") -> {
                    val exe = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32",
                        "WindowsPowerShell", "v1.0", "powershell.exe")
                    // Fixed script only. No trade data, symbols or user input are interpolated as commands.
                    ProcessBuilder(exe.toString(), "-NoProfile", "-NonInteractive", "-Command", windowsSpeech).apply {
                        environment()["UT_VOICE_FILE"] = audio.toString()
                        environment()["UT_VOICE_LANG"] = if (english) "en" else "zh"
                        environment()["UT_VOICE_TEXT"] = text
                    }
                }
                os.startsWith("Mac") -> ProcessBuilder("/usr/bin/say", "-v", if (english) "Samantha" else "Tingting",
                    "--file-format=WAVE", "--data-format=LEI16@22050", "-o", audio.toString(), text)
                else -> ProcessBuilder("espeak-ng", "-v", if (english) "en-us+f3" else "cmn+f3", "-w", audio.toString(), text)
            }
            val process = builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                process.outputStream.close()
                while (process.isAlive) delay(25)
                check(process.exitValue() == 0 && Files.size(audio) in 45L..4_194_304L)
                return Files.readAllBytes(audio)
            } finally { if (process.isAlive) process.destroyForcibly() }
        } finally { runCatching { Files.deleteIfExists(audio) } }
    }
}

// OneCore and desktop SAPI both provide gender metadata. Never use a system default
// of unknown gender. If neither engine has a matching female voice, play the fallback tone.
private val windowsSpeech = $$"""
    $ErrorActionPreference = 'Stop'
    $lang = $env:UT_VOICE_LANG
    function Select-FillVoice($voices, $language) {
        $preferred = if ($language -eq 'zh') { 'zh-CN' } else { 'en-US' }
        $other = $null
        foreach ($v in $voices) {
            if ([string]$v.Gender -ne 'Female') { continue }
            $tag = if ($v.Language) { $v.Language } else { $v.Culture.Name }
            if ($tag -eq $preferred) { return $v }
            if (!$other -and $tag -like ($language + '-*')) { $other = $v }
        }
        if ($other) { return $other }
        throw 'No matching offline female voice'
    }
    $path = $env:UT_VOICE_FILE
    $text = $env:UT_VOICE_TEXT
    try {
        Add-Type -AssemblyName System.Runtime.WindowsRuntime
        $type = [Windows.Media.SpeechSynthesis.SpeechSynthesizer, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
        $streamType = [Windows.Media.SpeechSynthesis.SpeechSynthesisStream, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
        $voice = Select-FillVoice ($type::AllVoices) $lang
        $tts = New-Object Windows.Media.SpeechSynthesis.SpeechSynthesizer
        $tts.Voice = $voice
        if ($tts.Voice.Id -ne $voice.Id -or [string]$tts.Voice.Gender -ne 'Female') { throw 'Voice not selected' }
        $operation = $tts.SynthesizeTextToStreamAsync($text)
        $method = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
            $_.Name -eq 'AsTask' -and $_.IsGenericMethod -and $_.GetParameters().Count -eq 1 -and
            $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
        } | Select-Object -First 1
        $task = $method.MakeGenericMethod($streamType).Invoke($null, @($operation))
        $stream = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($task.Result)
        $file = [System.IO.File]::Create($path)
        try { $stream.CopyTo($file) } finally { $file.Dispose(); $stream.Dispose(); $tts.Dispose() }
    } catch {
        Add-Type -AssemblyName System.Speech
        $speaker = New-Object System.Speech.Synthesis.SpeechSynthesizer
        try {
            $voices = @($speaker.GetInstalledVoices() | Where-Object { $_.Enabled } | ForEach-Object { $_.VoiceInfo })
            $choice = Select-FillVoice $voices $lang
            $speaker.SelectVoice($choice.Name)
            if ($speaker.Voice.Id -ne $choice.Id -or [string]$speaker.Voice.Gender -ne 'Female') { throw 'Voice not selected' }
            $speaker.SetOutputToWaveFile($path)
            $speaker.Speak($text)
        } finally { $speaker.Dispose() }
    }
""".trimIndent()
