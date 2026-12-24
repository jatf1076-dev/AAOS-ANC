package com.example.carnc.mictest

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder.AudioSource
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Tries every microphone mode Android offers and measures whether steady
 * low sounds get through, which noise cancelling depends on.
 *
 * For each mode it first listens silently for [EXTERNAL_TONES_HZ] played by
 * another device, then plays its own set of tones through the speakers.
 * Audio is measured in memory and discarded.
 */
class MicTest(private val context: Context) {

    class Result(
        val name: String,
        /** Set if the mode could not be used at all. */
        val problem: String? = null,
        val rmsDb: Double = 0.0,
        /** How far each of [EXTERNAL_TONES_HZ] stands out at first, and after 2 s. */
        val externalEarlyDb: List<Double> = emptyList(),
        val externalLateDb: List<Double> = emptyList(),
        /** How far each of [OWN_TONES_HZ] stands out. */
        val ownDb: List<Double> = emptyList()
    ) {
        /** The external tones that were still clearly heard at the end. */
        val heardHz: List<Double>
            get() = EXTERNAL_TONES_HZ.zip(externalLateDb).filter { it.second >= HEARD_DB }.map { it.first }
    }

    private class Mode(val name: String, val source: Int, val device: AudioDeviceInfo? = null)

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val sampleRate =
        audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48_000

    @Volatile private var running = false
    private var worker: Thread? = null

    /** Callbacks arrive on a background thread. */
    fun start(onProgress: (done: Int, total: Int, List<Result>) -> Unit, onFinished: (List<Result>) -> Unit) {
        if (running) return
        running = true
        worker = thread(name = "mic-test") {
            val modes = modes()
            val results = mutableListOf<Result>()
            for ((i, mode) in modes.withIndex()) {
                if (!running) return@thread
                onProgress(i, modes.size, results.toList())
                results += try {
                    measure(mode)
                } catch (e: RuntimeException) {
                    Log.w("MicTest", "${mode.name} failed", e)
                    Result(mode.name, problem = "not allowed")
                }
            }
            if (running) {
                running = false
                onFinished(results)
            }
        }
    }

    fun stop() {
        running = false
        worker?.join(1000)
        worker = null
    }

    fun describeInputs(): String = inputs().joinToString("\n") {
        "Input: type ${it.type}, ${it.productName}, channels ${it.channelCounts.toList()}"
    }

    private fun inputs() = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()

    private fun modes(): List<Mode> {
        val bySource = listOf(
            Mode("Unprocessed", AudioSource.UNPROCESSED),
            Mode("Recognition", AudioSource.VOICE_RECOGNITION),
            Mode("Mic", AudioSource.MIC),
            Mode("Camcorder", AudioSource.CAMCORDER),
            Mode("Performance", AudioSource.VOICE_PERFORMANCE),
            Mode("Call", AudioSource.VOICE_COMMUNICATION)
        )
        val devices = inputs()
        if (devices.size < 2) return bySource
        return bySource + devices.take(6).map { Mode("Input type ${it.type}", AudioSource.UNPROCESSED, it) }
    }

    @SuppressLint("MissingPermission") // MicTestActivity asks before starting.
    private fun measure(mode: Mode): Result {
        val encoding = AudioFormat.ENCODING_PCM_FLOAT
        val inBytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding)
        val outBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, encoding)
        var record: AudioRecord? = null
        var track: AudioTrack? = null
        val effects = mutableListOf<AudioEffect>()
        try {
            record = AudioRecord.Builder()
                .setAudioSource(mode.source)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(encoding).build()
                )
                .setBufferSizeInBytes(inBytes * 4)
                .build()
            if (mode.device != null) record.preferredDevice = mode.device
            effects += disableProcessing(record.audioSessionId)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(encoding).build()
                )
                .setBufferSizeInBytes(outBytes * 2)
                .build()

            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return Result(mode.name, problem = "would not start")
            }
            val listening = read(record, LISTEN_SECONDS, null) ?: return stopped(mode)
            val silenced = record.activeRecordingConfiguration?.isClientSilenced == true
            track.play()
            val playing = read(record, PLAY_SECONDS, track) ?: return stopped(mode)
            if (silenced) return Result(mode.name, problem = "muted by the car")

            val half = sampleRate / 2
            val end = listening.size
            // Skip the start of playback: the tones take a moment to arrive.
            val from = playing.size - sampleRate
            return Result(
                name = mode.name,
                rmsDb = ToneMeter.rmsDb(listening, end - 2 * half, end),
                externalEarlyDb = EXTERNAL_TONES_HZ.map { prominence(listening, half / 2, half / 2 + half, it) },
                externalLateDb = EXTERNAL_TONES_HZ.map { prominence(listening, end - half, end, it) },
                ownDb = OWN_TONES_HZ.map { prominence(playing, from, playing.size, it) }
            )
        } finally {
            effects.forEach { it.release() }
            record?.release()
            track?.release()
        }
    }

    private fun stopped(mode: Mode) = Result(mode.name, problem = "stopped")

    private fun prominence(samples: FloatArray, from: Int, until: Int, hz: Double) =
        ToneMeter.prominenceDb(samples, from, until, hz, sampleRate)

    /** Records for [seconds] while optionally playing the test tones. Null if stopped or failed. */
    private fun read(record: AudioRecord, seconds: Double, track: AudioTrack?): FloatArray? {
        val samples = FloatArray((seconds * sampleRate).toInt())
        val out = FloatArray(BLOCK)
        var n = 0
        while (n < samples.size) {
            if (!running) return null
            val got = record.read(samples, n, minOf(BLOCK, samples.size - n), AudioRecord.READ_BLOCKING)
            check(got > 0) { "read returned $got" }
            if (track != null) {
                for (i in 0 until got) out[i] = testTones(n + i, samples.size)
                track.write(out, 0, got, AudioTrack.WRITE_BLOCKING)
            }
            n += got
        }
        return samples
    }

    private fun testTones(n: Int, total: Int): Float {
        // Fade in and out so there is no click.
        val fade = minOf(1f, n / (0.05f * sampleRate), (total - n) / (0.05f * sampleRate))
        var y = 0.0
        for ((i, hz) in OWN_TONES_HZ.withIndex()) y += sin(2 * PI * hz * n / sampleRate + i)
        return (TONE_LEVEL * fade * y).toFloat()
    }

    /** Turns off Android's own voice clean-up. The car's built-in processing may still apply. */
    private fun disableProcessing(session: Int): List<AudioEffect> = listOfNotNull(
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session) else null,
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session) else null,
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session) else null
    ).onEach { it.enabled = false }

    companion object {
        /** The Bolt's hum at about 76 mph, and its overtone. */
        val EXTERNAL_TONES_HZ = listOf(200.0, 400.0)

        /** Chosen to stay clear of the external tones and their harmonics. */
        val OWN_TONES_HZ = listOf(63.0, 125.0, 250.0, 500.0, 1100.0)

        /** A tone standing out by this much is clearly audible to the app. */
        const val HEARD_DB = 12.0

        private const val LISTEN_SECONDS = 3.0
        private const val PLAY_SECONDS = 2.0
        private const val TONE_LEVEL = 0.05
        private const val BLOCK = 480
    }
}
