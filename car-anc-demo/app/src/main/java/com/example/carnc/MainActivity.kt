package com.example.carnc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.example.carnc.anc.AncAudioEngine
import com.example.carnc.hum.CarSpeed
import com.example.carnc.hum.DriveLog
import com.example.carnc.hum.HumBand
import com.example.carnc.hum.HumCanceller
import com.example.carnc.hum.HumService
import com.example.carnc.mictest.MicTestActivity
import kotlin.math.roundToInt

/**
 * Starts and stops [HumService], which does the work and carries on when the
 * car covers this screen.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var engine: AncAudioEngine
    private lateinit var statusText: TextView
    private lateinit var speedText: TextView
    private lateinit var driveText: TextView
    private lateinit var pauseButton: Button
    private lateinit var syncBars: List<SeekBar>
    private lateinit var syncTexts: List<TextView>

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        engine = HumService.engine(this)

        statusText = findViewById(R.id.statusText)
        speedText = findViewById(R.id.speedText)
        driveText = findViewById(R.id.driveText)
        pauseButton = findViewById(R.id.pauseButton)
        syncBars = listOf(findViewById(R.id.syncLowBar), findViewById(R.id.syncHighBar))
        syncTexts = listOf(findViewById(R.id.syncLowText), findViewById(R.id.syncHighText))

        findViewById<Button>(R.id.startButton).setOnClickListener { requestPermissionsAndStart() }
        findViewById<Button>(R.id.stopButton).setOnClickListener { HumService.stop(this) }
        pauseButton.setOnClickListener { engine.paused = !engine.paused }
        findViewById<Button>(R.id.micTestButton).setOnClickListener {
            HumService.stop(this) // Only one of them can use the audio at a time.
            startActivity(Intent(this, MicTestActivity::class.java))
        }

        val saved = getPreferences(MODE_PRIVATE)
        syncBars.forEachIndexed { t, bar ->
            bar.max = 360 / SYNC_STEP
            bar.progress = saved.getInt("sync$t", 0) / SYNC_STEP + bar.max / 2
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = applySync()
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        findViewById<Button>(R.id.syncResetButton).setOnClickListener {
            syncBars.forEach { it.progress = it.max / 2 }
        }
        applySync()
    }

    private fun applySync() {
        val degrees = syncBars.map { (it.progress - it.max / 2) * SYNC_STEP }
        engine.syncDegrees = degrees.map { it.toDouble() }
        syncTexts[0].text = getString(R.string.sync_low, degrees[0])
        syncTexts[1].text = getString(R.string.sync_high, degrees[1])
        getPreferences(MODE_PRIVATE).edit().apply {
            degrees.forEachIndexed { t, value -> putInt("sync$t", value) }
        }.apply()
    }

    override fun onStart() {
        super.onStart()
        handler.post(refresh)
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        super.onStop()
    }

    private fun granted(permission: String) =
        ActivityCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsAndStart() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO, CarSpeed.PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filterNot(::granted)
        if (missing.isEmpty()) HumService.start(this)
        else ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS || permissions.isEmpty()) return
        // Only the mic is essential.
        micDenied = !granted(Manifest.permission.RECORD_AUDIO)
        if (!micDenied) HumService.start(this)
    }

    private var micDenied = false

    private fun show() {
        val state = engine.state
        statusText.text = when (state) {
            AncAudioEngine.State.STOPPED ->
                getString(if (micDenied) R.string.status_mic_denied else R.string.status_stopped)
            AncAudioEngine.State.CALIBRATING -> getString(R.string.status_calibrating)
            AncAudioEngine.State.RUNNING -> engine.humStatus?.let(::describe).orEmpty()
            AncAudioEngine.State.MIC_BLOCKED -> getString(R.string.status_mic_blocked)
            AncAudioEngine.State.CALIBRATION_FAILED -> getString(R.string.status_calibration_failed)
            AncAudioEngine.State.AUDIO_UNSTABLE -> getString(R.string.status_audio_unstable)
            AncAudioEngine.State.AUDIO_UNAVAILABLE -> getString(R.string.status_audio_unavailable)
        }
        pauseButton.isEnabled = state == AncAudioEngine.State.RUNNING
        pauseButton.setText(if (engine.paused) R.string.hum_resume else R.string.hum_pause)
        speedText.text = when {
            state == AncAudioEngine.State.STOPPED -> getString(R.string.speed_stopped)
            !granted(CarSpeed.PERMISSION) -> getString(R.string.speed_denied)
            else -> engine.mph?.let { getString(R.string.speed, it) } ?: getString(R.string.speed_unknown)
        }
        driveText.text = engine.driveLog.summary()?.let(::describe) ?: getString(R.string.drive_none)
    }

    private fun describe(hum: HumCanceller.Status): String = when {
        HumBand.forSpeed(engine.mph) == null -> getString(R.string.hum_too_slow, HumBand.MIN_MPH)
        hum.state == HumCanceller.State.SEARCHING -> getString(R.string.hum_searching)
        hum.state == HumCanceller.State.LISTENING -> getString(R.string.hum_listening, hum.pitchHz)
        hum.state == HumCanceller.State.PROBING -> getString(R.string.hum_probing, hum.pitchHz)
        engine.paused -> getString(R.string.hum_paused, hum.pitchHz)
        else -> {
            val (low, high) = hum.changeDb.map(::change)
            getString(R.string.hum_cancelling, hum.pitchHz, low, high)
        }
    }

    private fun change(db: Double?): String =
        if (db == null) getString(R.string.hum_not_playing) else getString(R.string.hum_change, db)

    private fun describe(drive: DriveLog.Summary): String {
        fun time(doing: DriveLog.Doing) = drive.seconds.getValue(doing).roundToInt().let { "%d:%02d".format(it / 60, it % 60) }
        val total = drive.totalSeconds.roundToInt()
        return getString(
            R.string.drive_summary,
            "%d:%02d".format(total / 60, total % 60),
            time(DriveLog.Doing.CANCELLING),
            time(DriveLog.Doing.SEARCHING),
            time(DriveLog.Doing.TOO_SLOW),
            time(DriveLog.Doing.MIC_BLOCKED),
            drive.changeDb[0]?.let { getString(R.string.hum_change, it) } ?: "–",
            drive.changeDb[1]?.let { getString(R.string.hum_change, it) } ?: "–",
            drive.hzPerMph?.let { "%.3f".format(it) } ?: "–",
            drive.dropouts
        )
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 42
        const val SYNC_STEP = 5
    }
}
