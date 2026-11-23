package com.kove.mirror.auto

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.car.app.CarAppService
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kove.mirror.DebugLogger
import com.kove.mirror.R

/**
 * Entry point for Android Auto host connections.
 * Exposes KoveMirror's map and turn-by-turn navigation module to Android Auto.
 */
class KoveCarAppService : CarAppService() {

    companion object {
        private const val CHANNEL_ID = "kove_auto_location_channel"
        private const val NOTIF_ID = 2001

        @Volatile
        var instance: KoveCarAppService? = null
    }

    @Volatile
    private var isForegroundActive = false

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        stopLocationForeground()
        instance = null
        super.onDestroy()
    }

    override fun createHostValidator(): HostValidator {
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    }

    override fun onCreateSession(): Session {
        return KoveCarSession()
    }

    fun startLocationForeground() {
        if (isForegroundActive) return
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Android Auto GPS",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }

            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_car_my_location)
                .setContentTitle("KoveMirror Android Auto")
                .setContentText("GPS & Navigasyon aktif")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isForegroundActive = true
        } catch (e: Exception) {
            DebugLogger.warning("⚠️ [Android Auto] Foreground location start skipped: ${e.message}")
        }
    }

    fun stopLocationForeground() {
        if (!isForegroundActive) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        isForegroundActive = false
    }
}
