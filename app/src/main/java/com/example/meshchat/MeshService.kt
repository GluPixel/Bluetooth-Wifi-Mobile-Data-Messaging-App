package com.example.meshchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Foreground service: the persistent notification is what stops Android from killing Bluetooth when the screen is off. */
class MeshService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Nothing in here may throw: a crashing foreground service takes the whole app down with it.
        val n = try {
            buildNotification()
        } catch (t: Throwable) {
            CrashLog.record("service notification", t)
            null
        }
        if (n != null) {
            var started = false
            if (Build.VERSION.SDK_INT >= 29) {
                started = try {
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    true
                } catch (t: Throwable) {
                    CrashLog.record("foreground service type", t)
                    false
                }
            }
            if (!started) {
                try { startForeground(1, n) } catch (t: Throwable) { CrashLog.record("foreground service", t) }
            }
        }
        try {
            MeshRuntime.start(this)
        } catch (t: Throwable) {
            CrashLog.record("service start", t)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mesh", "MeshChat running", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "mesh")
            .setContentTitle("MeshChat is running")
            .setContentText("Relaying messages over Bluetooth")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        try { MeshRuntime.stop() } catch (t: Throwable) { CrashLog.record("service stop", t) }
        super.onDestroy()
    }
}