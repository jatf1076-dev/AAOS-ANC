package com.example.carnc.mictest

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.carnc.R
import java.util.Locale

/** Runs [MicTest] and shows the results as one table that fits in a photo. */
class MicTestActivity : AppCompatActivity() {
    private lateinit var micTest: MicTest
    private lateinit var status: TextView
    private lateinit var table: TextView
    private lateinit var startButton: Button

    private val askForMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) run() else status.setText(R.string.status_mic_denied)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mic_test)
        micTest = MicTest(applicationContext)
        status = findViewById(R.id.micTestStatus)
        table = findViewById(R.id.micTestTable)
        startButton = findViewById(R.id.micTestStart)
        startButton.setOnClickListener {
            val permission = Manifest.permission.RECORD_AUDIO
            if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
                run()
            } else {
                askForMic.launch(permission)
            }
        }
        findViewById<Button>(R.id.micTestBack).setOnClickListener { finish() }
    }

    private fun run() {
        startButton.isEnabled = false
        table.text = ""
        micTest.start(
            onProgress = { done, total, results ->
                runOnUiThread {
                    status.text = getString(R.string.mic_test_progress, done + 1, total)
                    table.text = format(results)
                }
            },
            onFinished = { results ->
                runOnUiThread {
                    startButton.isEnabled = true
                    table.text = getString(R.string.mic_test_table, format(results), micTest.describeInputs())
                    val passing = results.filter { it.heardHz.isNotEmpty() }
                    status.text = if (passing.isEmpty()) {
                        getString(R.string.mic_test_none)
                    } else {
                        getString(R.string.mic_test_some, passing.joinToString { r ->
                            r.name + r.heardHz.joinToString("+", " (", " Hz)") { "%.0f".format(Locale.US, it) }
                        })
                    }
                }
            }
        )
    }

    override fun onStop() {
        micTest.stop()
        if (!startButton.isEnabled) {
            startButton.isEnabled = true
            status.setText(R.string.mic_test_stopped)
        }
        super.onStop()
    }

    private fun format(results: List<MicTest.Result>): String {
        fun numbers(values: List<Double>) =
            values.joinToString("") { "%6.0f".format(Locale.US, it) }

        val header = "%-13s%6s |%12s |%12s |%s".format(
            Locale.US, "Mode", "Level", "At start", "At end", "  Car speaker tones"
        ) + "\n%-13s%6s |%s |%s |%s".format(
            Locale.US, "Hz", "dB",
            numbers(MicTest.EXTERNAL_TONES_HZ), numbers(MicTest.EXTERNAL_TONES_HZ), numbers(MicTest.OWN_TONES_HZ)
        )
        return header + results.joinToString("") { r ->
            "\n%-13s".format(Locale.US, r.name) + if (r.problem != null) {
                "  ${r.problem}"
            } else {
                "%6.0f |%s |%s |%s".format(
                    Locale.US, r.rmsDb, numbers(r.externalEarlyDb), numbers(r.externalLateDb), numbers(r.ownDb)
                )
            }
        }
    }
}
