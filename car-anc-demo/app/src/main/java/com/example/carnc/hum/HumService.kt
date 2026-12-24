package com.example.carnc.hum

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.carnc.MainActivity
import com.example.carnc.R
import com.example.carnc.anc.AncAudioEngine

/**
 * Keeps cancelling while the car covers the app's screen. Android only allows
 * this for the mic when the service is started from the visible screen, and
 * shows a notification and mic indicator meanwhile.
 */
class HumService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val stopWhenForgotten = object : Runnable {
        override fun run() {
            val engine = engine(this@HumService)
            if (engine.state == AncAudioEngine.State.AUDIO_UNAVAILABLE || engine.idleSeconds > FORGOTTEN_SECONDS) stopSelf()
            else handler.postDelayed(this, 10_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: RuntimeException) { // Not allowed in this state or without the mic permission.
            Log.w("HumService", "Could not keep running in the background.", e)
            stopSelf()
            return START_NOT_STICKY
        }
        engine(this).start()
        handler.removeCallbacks(stopWhenForgotten)
        handler.postDelayed(stopWhenForgotten, 10_000)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) = stopSelf()

    override fun onDestroy() {
        handler.removeCallbacks(stopWhenForgotten)
        engine(this).stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HumService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_hum)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(open)
            .addAction(0, getString(R.string.stop), stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "hum"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val FORGOTTEN_SECONDS = 20 * 60.0

        @SuppressLint("StaticFieldLeak") // Holds the application context only.
        private var shared: AncAudioEngine? = null

        /** The one engine, shared by the service and the screen. Main thread only. */
        fun engine(context: Context): AncAudioEngine =
            shared ?: AncAudioEngine(context.applicationContext).also { shared = it }

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, HumService::class.java))

        fun stop(context: Context) {
            engine(context).stop() // Frees the mic right away.
            context.stopService(Intent(context, HumService::class.java))
        }
    }
}
