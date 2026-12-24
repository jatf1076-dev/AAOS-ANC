package com.example.carnc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import com.example.carnc.anc.AncAudioEngine
import com.example.carnc.anc.CarApiRpmSource
import com.example.carnc.anc.SimulatedRpmSource
import com.example.carnc.hum.HumCanceller
import com.example.carnc.mictest.MicTestActivity
import java.util.Timer
import kotlin.concurrent.schedule

class MainActivity : AppCompatActivity() {

    private val sliderRpm = SimulatedRpmSource(initialRpm = 800.0)
    private lateinit var rpmSource: CarApiRpmSource
    private lateinit var engine: AncAudioEngine
    private lateinit var statusText: TextView
    private lateinit var rpmText: TextView
    private lateinit var rpmSeekBar: SeekBar
    private lateinit var pauseButton: Button
    private var uiTimer: Timer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // engineCylinders defaults to 4; pass e.g. 8 to model a GM 6.2L V8
        // like the one in a Tahoe, Suburban, Yukon, or Escalade.
        rpmSource = CarApiRpmSource(applicationContext, sliderRpm)
        engine = AncAudioEngine(applicationContext, rpmSource)

        statusText = findViewById(R.id.statusText)
        rpmText = findViewById(R.id.rpmText)
        val startButton = findViewById<Button>(R.id.startButton)
        val stopButton = findViewById<Button>(R.id.stopButton)
        rpmSeekBar = findViewById(R.id.rpmSeekBar)

        rpmSeekBar.max = 6000
        rpmSeekBar.progress = 800
        rpmSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                sliderRpm.setRpm(progress.toDouble())
                showRpm()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        pauseButton = findViewById(R.id.pauseButton)
        pauseButton.setOnClickListener { setPaused(!engine.paused) }

        val rpmSwitch = findViewById<SwitchCompat>(R.id.rpmSwitch)
        rpmSwitch.setOnCheckedChangeListener { _, useRpm ->
            stopEngine()
            engine.followHum = !useRpm
            rpmText.visibility = if (useRpm) View.VISIBLE else View.GONE
            rpmSeekBar.visibility = rpmText.visibility
        }

        startButton.setOnClickListener { requestPermissionAndStart() }
        stopButton.setOnClickListener { stopEngine() }
        findViewById<Button>(R.id.micTestButton).setOnClickListener {
            stopEngine() // Only one of them can use the audio at a time.
            startActivity(Intent(this, MicTestActivity::class.java))
        }
    }

    private fun requestPermissionAndStart() {
        val granted = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        startEngine()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startEngine()
        } else {
            statusText.text = getString(R.string.status_mic_denied)
        }
    }

    private fun startEngine() {
        engine.start()
        setPaused(false)
        pauseButton.isEnabled = engine.followHum
        uiTimer?.cancel()
        uiTimer = Timer()
        uiTimer?.schedule(0, 250) {
            runOnUiThread {
                if (uiTimer == null) return@runOnUiThread
                showRpm()
                statusText.text = when (engine.state) {
                    AncAudioEngine.State.STOPPED -> getString(R.string.status_stopped)
                    AncAudioEngine.State.CALIBRATING -> getString(R.string.status_calibrating)
                    AncAudioEngine.State.RUNNING ->
                        engine.humStatus?.let(::describe)
                            ?: getString(R.string.status_running_level, engine.lastErrorRms)
                    AncAudioEngine.State.CALIBRATION_FAILED ->
                        getString(R.string.status_calibration_failed)
                    AncAudioEngine.State.AUDIO_UNSTABLE -> getString(R.string.status_audio_unstable)
                    AncAudioEngine.State.AUDIO_UNAVAILABLE ->
                        getString(R.string.status_audio_unavailable)
                }
            }
        }
    }

    private fun setPaused(paused: Boolean) {
        engine.paused = paused
        pauseButton.setText(if (paused) R.string.hum_resume else R.string.hum_pause)
    }

    private fun describe(hum: HumCanceller.Status): String = when (hum.state) {
        HumCanceller.State.SEARCHING -> getString(R.string.hum_searching)
        HumCanceller.State.LISTENING -> getString(R.string.hum_listening, hum.pitchHz)
        HumCanceller.State.PROBING -> getString(R.string.hum_probing, hum.pitchHz)
        HumCanceller.State.CANCELLING -> if (engine.paused) {
            getString(R.string.hum_paused, hum.pitchHz)
        } else {
            val (low, high) = hum.changeDb.map {
                if (it == null) getString(R.string.hum_not_playing) else getString(R.string.hum_change, it)
            }
            getString(R.string.hum_cancelling, hum.pitchHz, low, high)
        }
    }

    private fun stopEngine() {
        setPaused(false)
        pauseButton.isEnabled = false
        uiTimer?.cancel()
        uiTimer = null
        engine.stop()
        showRpm()
        statusText.text = getString(R.string.status_stopped)
    }

    private fun showRpm() {
        val fromVehicle = rpmSource.usingVehicle
        rpmSeekBar.isEnabled = !fromVehicle
        rpmText.text = getString(
            if (fromVehicle) R.string.rpm_label_vehicle else R.string.rpm_label,
            rpmSource.currentRpm().toInt()
        )
    }

    // The car covers this screen while driving, and Android silences the mic
    // of a hidden app. Without the mic we'd be playing sound blind, so stop.
    override fun onStop() {
        if (uiTimer != null) stopEngine()
        super.onStop()
    }

    companion object {
        private const val REQUEST_MIC = 42
    }
}
