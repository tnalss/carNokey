package com.carnokey.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.carnokey.app.R
import com.carnokey.app.ble.CarBleManager
import com.carnokey.app.ble.CarUiState
import com.carnokey.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 안드로이드 OS가 백그라운드 BLE 연결을 종료하지 않도록 유지하는 포그라운드 서비스
 */
class AutoKeyForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getBleManager(): CarBleManager = bleManager
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var bleManager: CarBleManager

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        bleManager = CarBleManager(this)
        startForeground(NOTIFICATION_ID, buildNotification(CarUiState()))

        serviceScope.launch {
            bleManager.uiState.collectLatest { state ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(state))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!bleManager.uiState.value.connected) {
            bleManager.startScan()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        serviceScope.cancel()
        bleManager.close()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CarNokey 오토 폰키 상태",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "셀토스 BLE 디지털키 연결 및 건전지 상태를 표시합니다."
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: CarUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val battText = state.status?.let { "${it.batteryMv / 1000.0}V" } ?: "-"
        val rssiText = if (state.phoneRssiAvg > -120) "${state.phoneRssiAvg}dBm" else "-"
        val title = if (state.connected) "CarNokey 연결됨" else "CarNokey 대기/검색 중"
        val body = "${state.status?.state?.label ?: state.statusText} · RSSI $rssiText · 키 건전지 $battText"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_key)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "carnokey_auto_key"
        private const val NOTIFICATION_ID = 1001
    }
}
