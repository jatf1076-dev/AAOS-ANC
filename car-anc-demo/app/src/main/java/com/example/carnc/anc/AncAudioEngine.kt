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
import com.example.carnc.hum.CarSpeed
import com.example.carnc.hum.DriveLog
import com.example.carnc.hum.HumBand
import com.example.carnc.hum.HumCanceller
import kotlin.concurrent.thread

/**
 * Owns the microphone-in / speaker-out loop: reads one sample from the
 * microphone, hands it to a [HumCanceller], and plays the result.
 *
 * This is built on the plain Java AudioRecord/AudioTrack APIs in their
 * low-latency modes. A factory system has its own hardware; see README.md,
 * "What this can and can't do".
 */
class AncAudioEngine(private val context: Context) {
    enum class State {
        STOPPED, CALIBRATING, RUNNING, MIC_BLOCKED, CALIBRATION_FAILED, AUDIO_UNSTABLE, AUDIO_UNAVAILABLE
    }

    private val speed = CarSpeed(context)

    /** The car's speed, or null when it isn't shared. */
    val mph: Double? get() = speed.mph

    /** Totals for the current or most recent run. */
    @Volatile var driveLog = DriveLog()
        private set

    /** How long it has been since we last had a hum to cancel or saw the car move. */
    @Volatile var idleSeconds = 0.0
        private set

    /** See [HumCanceller.syncDegrees]. */
    @Volatile var syncDegrees = listOf(0.0, 0.0)

    @Volatile var state = State.STOPPED
        private set

    /** Keeps measuring but plays nothing, to compare with and without. */
    @Volatile var paused = false

    @Volatile private var hum: HumCanceller? = null

    /** What the hum canceller is doing, or null when it isn't in use. */
    val humStatus: HumCanceller.Status? get() = hum?.status

    @Volatile private var running = false
    private var audioThread: Thread? = null

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start() {
        if (running || !hasMicPermission()) return
        running = true
        paused = false
        hum = null
        state = State.CALIBRATING
        idleSeconds = 0.0
        driveLog = DriveLog()
        speed.start()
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
        speed.stop()
        hum = null
        // Keep the reason on screen if the audio never opened.
        if (state != State.AUDIO_UNAVAILABLE) state = State.STOPPED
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
        val record = buildAudioRecord(sampleRate)
        val track = buildAudioTrack(sampleRate)

        val frameCount = 256
        val inputBuffer = FloatArray(frameCount)
        val outputBuffer = FloatArray(frameCount)

        // Measure and cancel over the same open streams: the delay between
        // them is only known, and only stays put, while they keep running.
        var calibrator: PathCalibrator? = PathCalibrator(sampleRate)
        var solver: PathSolver? = null
        var path: SecondaryPath? = null
        var underruns = 0
        var recentDropouts = 0.0
        var zeros = 0
        var sinceLog = 0

        record.startRecording()
        track.play()
        try {
            while (running) {
                val read = record.read(inputBuffer, 0, frameCount, AudioRecord.READ_BLOCKING)
                check(read >= 0) { "The microphone stopped: $read" }

                // Android feeds zeros when something else, such as a call, takes
                // the mic. Playing on without hearing would be blind.
                for (i in 0 until read) zeros = if (inputBuffer[i] == 0f) zeros + 1 else 0
                val blocked = zeros > sampleRate / 10
                if (path != null && state != State.AUDIO_UNSTABLE) {
                    state = if (blocked) State.MIC_BLOCKED else State.RUNNING
                }

                val hum = hum?.also {
                    it.muted = paused
                    it.syncDegrees = syncDegrees
                    it.band = if (blocked) null else HumBand.forSpeed(speed.mph)
                }
                for (i in 0 until read) {
                    outputBuffer[i] = calibrator?.process(inputBuffer[i]) ?: hum?.process(inputBuffer[i]) ?: 0f
                }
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
                        path = it.path
                        this.hum = it.path?.let { p -> HumCanceller(p, sampleRate) }
                        state = if (path == null) State.CALIBRATION_FAILED else State.RUNNING
                    }
                }

                // A dropout shifts the delay. While calibrating, start over.
                // Later, the hum canceller's own speaker check absorbs a small
                // shift, and measuring again would fail over road noise.
                val now = track.underrunCount
                if (now != underruns) {
                    underruns = now
                    driveLog.addDropout()
                    recentDropouts++
                    if (recentDropouts > MAX_RECENT_DROPOUTS) {
                        calibrator = null
                        solver = null
                        this.hum = null
                        state = State.AUDIO_UNSTABLE
                    } else if (path != null) {
                        this.hum = HumCanceller(path!!, sampleRate)
                    } else if (calibrator != null || solver != null) {
                        solver = null
                        calibrator = PathCalibrator(sampleRate)
                    }
                }

                sinceLog += read
                if (sinceLog >= sampleRate / 2) {
                    val elapsed = sinceLog.toDouble() / sampleRate
                    sinceLog = 0
                    recentDropouts *= 0.99 // Forgets one within about a minute.
                    log(elapsed)
                }
            }
        } finally {
            record.stop()
            record.release()
            track.stop()
            track.release()
        }
    }

    private fun log(elapsed: Double) {
        val mph = speed.mph
        val status = hum?.status
        val doing = when {
            state == State.MIC_BLOCKED -> DriveLog.Doing.MIC_BLOCKED
            state != State.RUNNING || status == null -> DriveLog.Doing.OTHER
            HumBand.forSpeed(mph) == null -> DriveLog.Doing.TOO_SLOW
            paused -> DriveLog.Doing.PAUSED
            status.state == HumCanceller.State.CANCELLING -> DriveLog.Doing.CANCELLING
            else -> DriveLog.Doing.SEARCHING
        }
        driveLog.add(elapsed, mph, doing, status)
        val busy = doing == DriveLog.Doing.CANCELLING || (mph ?: 0.0) >= 3
        idleSeconds = if (busy) 0.0 else idleSeconds + elapsed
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
        const val MAX_RECENT_DROPOUTS = 6
    }
}
