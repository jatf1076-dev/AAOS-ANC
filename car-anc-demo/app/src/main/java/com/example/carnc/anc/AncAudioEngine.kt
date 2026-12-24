package com.example.carnc.anc

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.carnc.hum.HumCanceller
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Owns the microphone-in / speaker-out loop: reads one sample from the
 * error microphone, hands it to a [HumCanceller], or to an
 * [EngineOrderCanceller] along with the current engine RPM, and plays the
 * resulting anti-noise sample back out.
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
    private val harmonics: Int = 3
) {
    enum class State { STOPPED, CALIBRATING, RUNNING, CALIBRATION_FAILED, AUDIO_UNSTABLE, AUDIO_UNAVAILABLE }

    @Volatile var state = State.STOPPED
        private set

    /** Find a hum by listening instead of using the RPM. Takes effect on [start]. */
    var followHum = true

    /** Keeps measuring but plays nothing, to compare with and without. */
    @Volatile var paused = false

    @Volatile private var hum: HumCanceller? = null

    /** What the hum canceller is doing, or null when it isn't in use. */
    val humStatus: HumCanceller.Status? get() = hum?.status

    @Volatile private var running = false
    private var audioThread: Thread? = null

    /** RMS level of the error-mic signal over the most recently processed buffer. */
    @Volatile var lastErrorRms: Float = 0f
        private set

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start() {
        if (running || !hasMicPermission()) return
        running = true
        paused = false
        hum = null
        state = State.CALIBRATING
        rpmSource.start()
        audioThread = thread(name = "anc-audio") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                runLoop()
            } catch (e: RuntimeException) {
                // For example, a car that doesn't let apps use its microphone.
                Log.w("AncAudioEngine", "Could not open audio.", e)
                state = State.AUDIO_UNAVAILABLE
                running = false
            }
        }
    }

    fun stop() {
        running = false
        audioThread?.join(500)
        audioThread = null
        rpmSource.stop()
        hum = null
        state = State.STOPPED
    }

    /** The device's native output rate avoids an extra resampling stage on the low-latency path. */
    private fun nativeSampleRate(): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: 48_000
    }

    @SuppressLint("MissingPermission") // start() returns early without it.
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
        val followHum = followHum
        val record = buildAudioRecord(sampleRate)
        val track = buildAudioTrack(sampleRate)

        val frameCount = 256
        val inputBuffer = FloatArray(frameCount)
        val outputBuffer = FloatArray(frameCount)

        // Measure and cancel over the same open streams: the delay between
        // them is only known, and only stays put, while they keep running.
        var calibrator: PathCalibrator? = PathCalibrator(sampleRate)
        var solver: PathSolver? = null
        var canceller: EngineOrderCanceller? = null
        var underruns = 0
        var calibrations = 1

        record.startRecording()
        track.play()
        try {
            while (running) {
                val read = record.read(inputBuffer, 0, frameCount, AudioRecord.READ_BLOCKING)
                if (read <= 0) continue

                val rpm = rpmSource.currentRpm()
                val hum = hum?.also { it.muted = paused }
                var sumSquares = 0f
                for (i in 0 until read) {
                    val errorSample = inputBuffer[i]
                    sumSquares += errorSample * errorSample
                    outputBuffer[i] = calibrator?.process(errorSample)
                        ?: hum?.process(errorSample)
                        ?: canceller?.process(rpm, errorSample)
                        ?: 0f
                }
                lastErrorRms = sqrt(sumSquares / read)
                track.write(outputBuffer, 0, read, AudioTrack.WRITE_BLOCKING)

                // Solving takes too long for this thread; stay silent meanwhile.
                calibrator?.let {
                    if (it.done) {
                        solver = PathSolver(it).also { s -> s.start() }
                        calibrator = null
                    }
                }
                solver?.let {
                    if (it.finished) {
                        solver = null
                        val path = it.path
                        if (path == null) {
                            state = State.CALIBRATION_FAILED
                        } else {
                            if (followHum) {
                                this.hum = HumCanceller(path, sampleRate)
                            } else {
                                canceller = EngineOrderCanceller(engineCylinders, harmonics, path, sampleRate)
                            }
                            state = State.RUNNING
                        }
                    }
                }

                // A dropout shifts the delay, so the measurement is now wrong.
                // Go quiet and measure again rather than risk adding noise.
                val now = track.underrunCount
                if (now != underruns) {
                    underruns = now
                    if (canceller != null || hum != null || solver != null) {
                        this.hum = null
                        canceller = null
                        solver = null
                        if (calibrations++ < MAX_CALIBRATIONS) {
                            calibrator = PathCalibrator(sampleRate)
                            state = State.CALIBRATING
                        } else {
                            state = State.AUDIO_UNSTABLE
                        }
                    }
                }
            }
        } finally {
            record.stop()
            record.release()
            track.stop()
            track.release()
        }
    }

    private class PathSolver(private val calibrator: PathCalibrator) {
        var path: SecondaryPath? = null
            private set
        @Volatile var finished = false
            private set

        fun start() {
            thread(name = "anc-calibration") {
                path = calibrator.solve()
                finished = true
            }
        }
    }

    private companion object {
        const val MAX_CALIBRATIONS = 3
    }
}
