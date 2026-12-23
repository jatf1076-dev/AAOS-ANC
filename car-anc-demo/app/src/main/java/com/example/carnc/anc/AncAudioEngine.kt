package com.example.carnc.anc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Owns the microphone-in / speaker-out loop: reads one sample from the
 * error microphone, hands it to an [EngineOrderCanceller] along with the
 * current engine RPM, and plays the resulting anti-noise sample back out.
 *
 * This is built on the plain Java AudioRecord/AudioTrack APIs in their
 * low-latency modes, which is enough to demonstrate real cancellation of a
 * steady tone. It is NOT what a production vehicle uses -- see README.md,
 * "What this can and can't do", for why. Treat this as a working prototype
 * of the algorithm, not a drop-in replacement for a car's factory ANC
 * hardware.
 */
class AncAudioEngine(
    private val context: Context,
    private val rpmSource: EngineRpmSource,
    private val engineCylinders: Int = 4,
    private val harmonics: Int = 3,
    private val stepSize: Float = 0.05f
) {
    // A stand-in for the "secondary path" -- the acoustic path from the
    // canceling speaker, through cabin air, to the error microphone. A real
    // installation MUST measure this for its actual speaker/mic placement
    // (see README.md, "What this can and can't do"); this fixed short
    // low-pass filter only exists so the demo runs out of the box.
    private val secondaryPathEstimate = floatArrayOf(
        0.05f, 0.15f, 0.25f, 0.25f, 0.15f, 0.10f, 0.05f
    )

    @Volatile private var running = false
    private var audioThread: Thread? = null
    private var canceller: EngineOrderCanceller? = null

    /** RMS level of the error-mic signal over the most recently processed buffer. */
    @Volatile var lastErrorRms: Float = 0f
        private set

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start() {
        if (running || !hasMicPermission()) return
        running = true
        rpmSource.start()
        audioThread = thread(name = "anc-audio") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runLoop()
        }
    }

    fun stop() {
        running = false
        audioThread?.join(500)
        audioThread = null
        rpmSource.stop()
        canceller?.reset()
    }

    /** The device's native output rate avoids an extra resampling stage on the low-latency path. */
    private fun nativeSampleRate(): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: 48_000
    }

    private fun buildAudioRecord(sampleRate: Int): AudioRecord {
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .build()
        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )

        // UNPROCESSED asks the platform to skip its own echo-cancellation /
        // noise-suppression / gain-control, which would otherwise fight our
        // own adaptive filter. Not every device honors every source, so we
        // fall back gracefully.
        val sourcesToTry = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sourcesToTry) {
            try {
                val candidate = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBufferBytes * 2)
                    .build()
                if (candidate.state == AudioRecord.STATE_INITIALIZED) return candidate
                candidate.release()
            } catch (_: UnsupportedOperationException) {
                // try the next source
            } catch (_: IllegalArgumentException) {
                // try the next source
            }
        }
        error("No usable audio input source on this device.")
    }

    private fun buildAudioTrack(sampleRate: Int): AudioTrack {
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .build()
        val minBufferBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufferBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    private fun runLoop() {
        val sampleRate = nativeSampleRate()
        canceller = EngineOrderCanceller(
            cylinders = engineCylinders,
            harmonics = harmonics,
            secondaryPathEstimate = secondaryPathEstimate,
            stepSize = stepSize,
            sampleRateHz = sampleRate
        )

        val record = buildAudioRecord(sampleRate)
        val track = buildAudioTrack(sampleRate)

        val frameCount = 256
        val inputBuffer = FloatArray(frameCount)
        val outputBuffer = FloatArray(frameCount)

        record.startRecording()
        track.play()
        try {
            while (running) {
                val read = record.read(inputBuffer, 0, frameCount, AudioRecord.READ_BLOCKING)
                if (read <= 0) continue

                val rpm = rpmSource.currentRpm()
                var sumSquares = 0f
                for (i in 0 until read) {
                    val errorSample = inputBuffer[i]
                    sumSquares += errorSample * errorSample
                    outputBuffer[i] = canceller?.process(rpm, errorSample) ?: 0f
                }
                lastErrorRms = sqrt(sumSquares / read)

                track.write(outputBuffer, 0, read, AudioTrack.WRITE_BLOCKING)
            }
        } finally {
            record.stop()
            record.release()
            track.stop()
            track.release()
        }
    }
}
