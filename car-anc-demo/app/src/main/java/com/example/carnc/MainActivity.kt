package com.example.carnc

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.example.carnc.anc.AncAudioEngine
import com.example.carnc.anc.SimulatedRpmSource
import java.util.Timer
import kotlin.concurrent.schedule

class MainActivity : AppCompatActivity() {

    private val rpmSource = SimulatedRpmSource(initialRpm = 800.0)
    private lateinit var engine: AncAudioEngine
    private lateinit var statusText: TextView
    private lateinit var rpmText: TextView
    private var uiTimer: Timer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // engineCylinders defaults to 4; pass e.g. 8 to model a GM 6.2L V8
        // like the one in a Tahoe, Suburban, Yukon, or Escalade.
        engine = AncAudioEngine(applicationContext, rpmSource)

        statusText = findViewById(R.id.statusText)
        rpmText = findViewById(R.id.rpmText)
        val startButton = findViewById<Button>(R.id.startButton)
        val stopButton = findViewById<Button>(R.id.stopButton)
        val rpmSeekBar = findViewById<SeekBar>(R.id.rpmSeekBar)

        rpmSeekBar.max = 6000
        rpmSeekBar.progress = 800
        rpmSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                rpmSource.setRpm(progress.toDouble())
                rpmText.text = getString(R.string.rpm_label, progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        startButton.setOnClickListener { requestPermissionAndStart() }
        stopButton.setOnClickListener { stopEngine() }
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
        uiTimer?.cancel()
        uiTimer = Timer()
        uiTimer?.schedule(0, 250) {
            runOnUiThread {
                if (uiTimer == null) return@runOnUiThread
                statusText.text = when (engine.state) {
                    AncAudioEngine.State.STOPPED -> getString(R.string.status_stopped)
                    AncAudioEngine.State.CALIBRATING -> getString(R.string.status_calibrating)
                    AncAudioEngine.State.RUNNING ->
                        getString(R.string.status_running_level, engine.lastErrorRms)
                    AncAudioEngine.State.CALIBRATION_FAILED ->
                        getString(R.string.status_calibration_failed)
                    AncAudioEngine.State.AUDIO_UNSTABLE -> getString(R.string.status_audio_unstable)
                }
            }
        }
    }

    private fun stopEngine() {
        uiTimer?.cancel()
        uiTimer = null
        engine.stop()
        statusText.text = getString(R.string.status_stopped)
    }

    override fun onDestroy() {
        stopEngine()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_MIC = 42
    }
}
