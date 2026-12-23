package ru.taxisharan.driver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GpsTrackingService : Service() {
    companion object {
        const val ACTION_START = "START"
        var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL = "TaxiTrackerChannel"
        private const val HEARTBEAT_MS = 30 * 60 * 1000L // 30 минут жестко
        private const val FAIL_DELAY_MS = 5000L          // 5 секунд ТОЛЬКО при ошибке связи
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sound: SoundPlayer
    private lateinit var buffer: GpsBuffer
    private var lm: LocationManager? = null
    private var driverId = ""
    private var token = ""

    // Динамические параметры от сервера
    private var serverGpsInterval = 0      // 0 = выкл, >0 = включен
    private var lastLocation: Location? = null
    private var lastSentAt = 0L
    private var lastHeartbeatAt = 0L
    private var currentActionId = ""

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { lastLocation = loc; saveLast(loc) }
        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Такси Трекер", NotificationManager.IMPORTANCE_LOW))
        }
        sound = SoundPlayer(this)
        buffer = GpsBuffer(this)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        driverId = intent?.getStringExtra("driver_id") ?: p.getString("driver_id", "") ?: ""
        token = intent?.getStringExtra("token") ?: p.getString("token", "") ?: ""
        startForegroundCompat()

        // Запускаем главный цикл собачки
        scope.launch { dogLoop() }

        return START_STICKY
    }

    /**
     * ГЛАВНЫЙ ЦИКЛ "СОБАЧКИ" (ИСПРАВЛЕННАЯ ВЕРСИЯ)
     * - Нет лишних пауз после успешного ответа.
     * - Пауза 5 сек ТОЛЬКО при ошибке сети.
     * - Long-poll держит соединение, ответ приходит моментально.
     */
    private suspend fun dogLoop() {
        while (scope.isActive) {
            val now = System.currentTimeMillis()

            // 1. Формируем запрос
            val req = JSONObject().apply {
                put("driver_id", driverId)
                put("token", token)
                put("last_action_id", currentActionId)

                // Прикладываем свежую точку если сервер просил GPS
                val f = fresh(lastLocation)
                if (f != null && serverGpsInterval > 0 && (now - lastSentAt > 10000)) {
                    put("lat", f.latitude)
                    put("lng", f.longitude)
                    put("accuracy", f.accuracy.toDouble())
                    put("mode", "online")
                    put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
                    lastSentAt = now
                }

                // Heartbeat флаг (раз в 30 мин)
                if (now - lastHeartbeatAt > HEARTBEAT_MS) {
                    put("heartbeat", true)
                    lastHeartbeatAt = now
                }
            }

            // 2. Стучимся к серверу (Long Poll внутри PHP до 25 сек)
            val r = ApiClient.post("get_commands.php", req)

            if (r.code == 200 && r.body != null) {
                try {
                    handleServerResponse(JSONObject(r.body))
                    AppLog.flush(driverId, token)
                    
                    // ★★★ КЛЮЧЕВОЕ ИСПРАВЛЕНИЕ ★★★
                    // Если ответ успешный — НИКАКОЙ ПАУЗЫ.
                    // Сразу идем на следующий виток цикла (новый long-poll).
                    // Это обеспечивает моментальную реакцию.
                    continue 
                    
                } catch (e: Exception) {
                    AppLog.e("parse", e.message ?: "")
                    // Ошибка парсинга — ждем 5 сек чтобы не долбить сервер битыми запросами
                    delay(FAIL_DELAY_MS)
                }
            } else {
                // ОШИБКА СВЯЗИ / СЕТИ
                AppLog.e("net", "Fail: ${r.err ?: r.code}")
                // Ждем 5 секунд перед повтором
                delay(FAIL_DELAY_MS)
            }
        }
    }

    private fun handleServerResponse(json: JSONObject) {
        // Обновляем настройки GPS от сервера
        val newGps = json.optInt("gps_interval", 0)
        if (newGps != serverGpsInterval) {
            serverGpsInterval = newGps
            startGps()
            updateNotif()
        }

        // Моментальное выполнение звука
        val sounds = json.optJSONArray("sounds")
        val aid = json.optString("action_id", "")

        if (sounds != null && sounds.length() > 0 && aid.isNotEmpty()) {
            currentActionId = aid
            val soundId = sounds.optInt(0, 1)
            // Играем звук (повторы, ttl берет из конфига или дефолтные)
            sound.play(soundId, 10, 0, 5)

            // МОМЕНТАЛЬНО шлем ACK
            scope.launch { sendAck(aid) }
        }

        // Команда СТОП
        val stop = json.optJSONArray("stop")
        if (stop != null && stop.length() > 0) {
            sound.stopAll()
            currentActionId = ""
        }
    }

    private suspend fun sendAck(actionId: String) {
        val j = JSONObject().put("driver_id", driverId).put("action_id", actionId)
        ApiClient.post("api/api_ack.php", j)
    }

    private fun startGps() {
        try {
            lm?.removeUpdates(listener)
            if (serverGpsInterval > 0) {
                val mt = serverGpsInterval * 1000L
                if (lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true)
                    lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, mt, 0f, listener, Looper.getMainLooper())
                if (lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true)
                    lm?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, mt, 0f, listener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) { AppLog.e("gps", e.message ?: "") }
    }

    private fun fresh(loc: Location?): Location? =
        if (loc != null && System.currentTimeMillis() - loc.time <= 120000) loc else null

    private fun saveLast(loc: Location) {
        getSharedPreferences("TaxiPrefs", MODE_PRIVATE).edit()
            .putFloat("last_lat", loc.latitude.toFloat())
            .putFloat("last_lng", loc.longitude.toFloat())
            .apply()
    }

    private fun notif() = NotificationCompat.Builder(this, CHANNEL)
        .setContentTitle("Такси Шаран")
        .setContentText(if (serverGpsInterval > 0) "🟢 GPS: ${serverGpsInterval}с" else "🟡 Ожидание...")
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setOngoing(true)
        .build()

    private fun startForegroundCompat() {
        ServiceCompat.startForeground(this, NOTIF_ID, notif(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
    }

    private fun updateNotif() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif())
    }

    override fun onDestroy() {
        scope.cancel()
        lm?.removeUpdates(listener)
        sound.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
