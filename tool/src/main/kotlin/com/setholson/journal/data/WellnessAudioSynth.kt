package com.setholson.journal.data

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

data class AudioCueMarker(
    val offsetSec: Int,
    val cue: String, // "COUNTDOWN_3", "COUNTDOWN_2", "COUNTDOWN_1", "BEGIN", "Inhale", "Hold", "Exhale", "TRANSITION"
)

/**
 * Pure-Kotlin PCM WAV generator for the screen-off Meditation Timer.
 *
 * Uses lightweight cached WAV files inside `filesDir/wellness_audio/`:
 * - 8 kHz, 8-bit unsigned PCM mono for silent countdown intervals (only ~8 KB/sec).
 * - 11.025 kHz, 16-bit signed PCM mono for ONE continuous countdown + breathing track so
 *   detached playback never drops audio focus or trips across tiny 4-second item boundaries.
 * - 22.05 kHz, 16-bit signed PCM mono for a warm 3-strike singing-bowl completion chime.
 */
object WellnessAudioSynth {

    private const val SILENCE_SAMPLE_RATE = 8_000
    private const val CUE_TRACK_SAMPLE_RATE = 11_025
    private const val CHIME_SAMPLE_RATE = 22_050
    private const val WAV_HEADER_BYTES = 44

    fun audioDir(filesDir: File): File =
        File(filesDir, "wellness_audio").apply { if (!exists()) mkdirs() }

    /**
     * Synthesizes ONE single continuous WAV file spanning [durationSec] seconds (covering the
     * 3-2-1 start countdown + all breathing cycles + transition into silent meditation).
     *
     * Playing one unbroken WAV through LightOS's detached `LightAudioService` eliminates
     * per-4-second queue transitions that caused timer jumps and screen-off haptic drops.
     */
    fun writeContinuousCueTrackWav(
        filesDir: File,
        durationSec: Int,
        cues: List<AudioCueMarker>,
        playTones: Boolean,
        fileName: String = "session_intro_active.wav",
    ): File {
        require(durationSec > 0) { "durationSec must be positive" }
        val dir = audioDir(filesDir)
        val outFile = File(dir, fileName)
        if (!playTones || cues.isEmpty()) {
            writeSilence8BitWav(outFile, SILENCE_SAMPLE_RATE, durationSec)
            return outFile
        }

        val sr = CUE_TRACK_SAMPLE_RATE
        val totalSamples = sr * durationSec
        val pcm = ShortArray(totalSamples)

        fun mixTone(
            startSec: Double,
            lengthSec: Double,
            freqStartHz: Double,
            freqEndHz: Double,
            volume: Double,
            decayRate: Double,
            harmonic2Gain: Double = 0.22,
        ) {
            val startIdx = (startSec * sr).toInt().coerceIn(0, totalSamples)
            val endIdx = ((startSec + lengthSec) * sr).toInt().coerceIn(startIdx, totalSamples)
            val attackSec = 0.014
            var phase = 0.0
            for (i in startIdx until endIdx) {
                val dt = (i - startIdx).toDouble() / sr
                val frac = (dt / lengthSec).coerceIn(0.0, 1.0)
                val freq = freqStartHz + (freqEndHz - freqStartHz) * frac
                phase += 2.0 * PI * freq / sr
                val attack = min(1.0, dt / attackSec)
                val release = if (lengthSec - dt < 0.03) ((lengthSec - dt) / 0.03).coerceAtLeast(0.0) else 1.0
                val env = attack * exp(-decayRate * dt) * release
                val sample = (sin(phase) + harmonic2Gain * sin(phase * 2.0)) * env * volume
                val existing = pcm[i].toDouble() / Short.MAX_VALUE
                val combined = (existing + sample).coerceIn(-0.92, 0.92)
                pcm[i] = (combined * Short.MAX_VALUE).toInt().toShort()
            }
        }

        for (marker in cues) {
            val t = marker.offsetSec.toDouble()
            if (t >= durationSec) continue
            when (marker.cue) {
                "COUNTDOWN_3" -> mixTone(t, 0.18, 396.0, 396.0, volume = 0.34, decayRate = 10.0)
                "COUNTDOWN_2" -> mixTone(t, 0.18, 440.0, 440.0, volume = 0.36, decayRate = 10.0)
                "COUNTDOWN_1" -> mixTone(t, 0.42, 528.0, 528.0, volume = 0.44, decayRate = 5.5)
                "BEGIN" -> mixTone(t, 0.95, 432.0, 432.0, volume = 0.42, decayRate = 3.2, harmonic2Gain = 0.30)
                "Inhale" -> mixTone(t, 0.32, 396.0, 460.0, volume = 0.28, decayRate = 5.0)
                "Hold" -> mixTone(t, 0.16, 440.0, 440.0, volume = 0.18, decayRate = 11.0)
                "Exhale" -> mixTone(t, 0.38, 440.0, 352.0, volume = 0.26, decayRate = 4.5)
                "TRANSITION" -> {
                    mixTone(t, 1.35, 432.0, 432.0, volume = 0.45, decayRate = 2.4, harmonic2Gain = 0.32)
                    mixTone(t + 0.30, 1.15, 648.0, 648.0, volume = 0.28, decayRate = 2.8, harmonic2Gain = 0.20)
                }
            }
        }

        writePcm16Wav(outFile, sr, pcm)
        return outFile
    }

    /**
     * Ensures a silent mono WAV of [durationSec] seconds exists on disk.
     * Reuses the cached file if its byte length already matches.
     */
    fun ensureSilenceWav(
        filesDir: File,
        durationSec: Int,
        fileName: String,
    ): File {
        require(durationSec > 0) { "durationSec must be positive" }
        val dir = audioDir(filesDir)
        val outFile = File(dir, fileName)
        val dataBytes = SILENCE_SAMPLE_RATE * durationSec
        val expectedLength = (WAV_HEADER_BYTES + dataBytes).toLong()
        if (outFile.exists() && outFile.length() == expectedLength) {
            return outFile
        }
        writeSilence8BitWav(outFile, SILENCE_SAMPLE_RATE, durationSec)
        return outFile
    }

    /**
     * Ensures a gentle, unmistakable 6-second 3-strike singing-bowl chime WAV exists.
     */
    fun ensureMeditationChimeWav(filesDir: File): File {
        val dir = audioDir(filesDir)
        val outFile = File(dir, "meditation_chime_v1.wav")
        val durationSec = 6
        val totalSamples = CHIME_SAMPLE_RATE * durationSec
        val expectedLength = (WAV_HEADER_BYTES + totalSamples * 2).toLong()
        if (outFile.exists() && outFile.length() == expectedLength) {
            return outFile
        }

        val pcm = ShortArray(totalSamples)
        // Three soft singing-bowl strikes at t = 0.0s, 2.0s, 4.0s
        val strikeTimesSec = doubleArrayOf(0.0, 2.0, 4.0)
        val attackSec = 0.018

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / CHIME_SAMPLE_RATE
            var mix = 0.0
            for (strikeStart in strikeTimesSec) {
                val dt = t - strikeStart
                if (dt >= 0.0 && dt < 2.2) {
                    val attack = min(1.0, dt / attackSec)
                    val decay = exp(-2.2 * dt)
                    val env = attack * decay
                    // Warm harmonic singing bowl (432 Hz fundamental + octave + fifth/twelfth shimmer)
                    val fundamental = sin(2.0 * PI * 432.0 * dt)
                    val harmonic2 = 0.34 * sin(2.0 * PI * 864.0 * dt)
                    val harmonic3 = 0.14 * sin(2.0 * PI * 1296.0 * dt)
                    mix += (fundamental + harmonic2 + harmonic3) * env * 0.52
                }
            }
            val clamped = mix.coerceIn(-0.92, 0.92)
            pcm[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
        }

        writePcm16Wav(outFile, CHIME_SAMPLE_RATE, pcm)
        return outFile
    }

    /**
     * Short 2-second silent marker WAV used as the terminal queue item when the user
     * disables chime sound (Vibrate-only mode), so the detached audio service still
     * wakes our completion callback at the exact second.
     */
    fun ensureSilentEndMarkerWav(filesDir: File): File =
        ensureSilenceWav(filesDir, durationSec = 2, fileName = "silent_end_marker_v1.wav")

    /**
     * Ensures a ~30-second repeating two-tone gentle chime WAV for daily Journal &
     * Meditation reminders. Plays a soft bell pair every 4.5 seconds for 30 seconds
     * so it reliably gets your attention while the screen is off and stops immediately
     * when you open Journal.
     */
    fun ensureReminderAlarm30sWav(filesDir: File): File {
        val dir = audioDir(filesDir)
        val outFile = File(dir, "reminder_alarm_30s_v1.wav")
        val durationSec = 30
        val totalSamples = CHIME_SAMPLE_RATE * durationSec
        val expectedLength = (WAV_HEADER_BYTES + totalSamples * 2).toLong()
        if (outFile.exists() && outFile.length() == expectedLength) {
            return outFile
        }

        val pcm = ShortArray(totalSamples)
        val attackSec = 0.015
        // Two-tone chime pair every 4.5s across 30s: (t, freqHz)
        val strikes = buildList {
            var base = 0.0
            while (base < 28.5) {
                add(base to 528.0)
                add((base + 0.55) to 660.0)
                base += 4.5
            }
        }

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / CHIME_SAMPLE_RATE
            var mix = 0.0
            for ((start, freq) in strikes) {
                val dt = t - start
                if (dt >= 0.0 && dt < 2.4) {
                    val attack = min(1.0, dt / attackSec)
                    val decay = exp(-2.4 * dt)
                    val env = attack * decay
                    val fundamental = sin(2.0 * PI * freq * dt)
                    val harmonic2 = 0.30 * sin(2.0 * PI * (freq * 2.0) * dt)
                    mix += (fundamental + harmonic2) * env * 0.50
                }
            }
            val clamped = mix.coerceIn(-0.92, 0.92)
            pcm[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
        }

        writePcm16Wav(outFile, CHIME_SAMPLE_RATE, pcm)
        return outFile
    }

    private fun writeSilence8BitWav(outFile: File, sampleRate: Int, durationSec: Int) {
        val dataBytes = sampleRate * durationSec
        val header = buildWavHeader(
            sampleRate = sampleRate,
            channels = 1,
            bitsPerSample = 8,
            dataByteCount = dataBytes,
        )
        // 8-bit PCM WAV is unsigned: 0x80 (128) is exact digital silence (zero DC offset)
        val chunk = ByteArray(8_000) { 0x80.toByte() }
        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
            out.write(header)
            var remaining = dataBytes
            while (remaining > 0) {
                val toWrite = min(remaining, chunk.size)
                out.write(chunk, 0, toWrite)
                remaining -= toWrite
            }
        }
    }

    private fun writePcm16Wav(outFile: File, sampleRate: Int, samples: ShortArray) {
        val dataBytes = samples.size * 2
        val header = buildWavHeader(
            sampleRate = sampleRate,
            channels = 1,
            bitsPerSample = 16,
            dataByteCount = dataBytes,
        )
        val sampleBuf = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            sampleBuf.putShort(s)
        }
        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
            out.write(header)
            out.write(sampleBuf.array())
        }
    }

    private fun buildWavHeader(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        dataByteCount: Int,
    ): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val buf = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataByteCount)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // PCM format
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataByteCount)
        return buf.array()
    }
}
