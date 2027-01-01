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
import com.carnokey.app.ble.WatchRelayServer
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
    private lateinit var watchRelayServer: WatchRelayServer
    private var lastNotifText: Pair<String, String>? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        bleManager = CarBleManager(this)
        watchRelayServer = WatchRelayServer(this, bleManager)
        val initialState = bleManager.uiState.value
        lastNotifText = formatNotificationText(initialState)
        try {
            startForeground(NOTIFICATION_ID, buildNotification(initialState))
        } catch (_: Exception) {
            // Android 14/15 권한 미충족 예외 방어
            stopSelf()
            return
        }

        serviceScope.launch {
            bleManager.uiState.collectLatest { state ->
                watchRelayServer.syncWithCarState(state)
                val text = formatNotificationText(state)
                if (text != lastNotifText) {
                    lastNotifText = text
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (::bleManager.isInitialized && !bleManager.uiState.value.connected) {
            bleManager.startScan(forceRestart = false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        serviceScope.cancel()
        if (::watchRelayServer.isInitialized) {
            watchRelayServer.stop()
        }
        if (::bleManager.isInitialized) {
            bleManager.close()
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Seltos 키",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "셀토스 디지털 키 백그라운드 연결 상태"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun formatNotificationText(state: CarUiState): Pair<String, String> {
        val body = when {
            state.connected && state.valetMinutesRemaining > 0 ->
                "연결됨 · 발렛 ${state.valetMinutesRemaining}분 남음"
            state.connected ->
                "키 연결됨"
            state.autoKeyEnabled ->
                "키 켜짐"
            else ->
                "키 꺼짐"
        }
        return "Seltos" to body
    }

    private fun buildNotification(state: CarUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val (title, body) = formatNotificationText(state)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openAppIntent)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "carnokey_auto_key"
        private const val NOTIFICATION_ID = 1001
    }
}
