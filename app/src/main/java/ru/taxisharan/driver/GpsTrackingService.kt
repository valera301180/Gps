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

/**
 * GpsTrackingService — «СОБАЧКА НА ПОВОДКЕ». Редакция 3.
 *
 * ЧТО ИСПРАВЛЕНО ПРОТИВ РЕД. 2:
 * 1. ОДИН цикл вместо двух: loopJob защищает от повторного запуска
 * (MainActivity + BootReceiver + START_STICKY звали onStartCommand
 * несколько раз, и каждый раз рождался новый dogLoop).
 * 2. Появилась короткая пауза после ПУСТОГО ответа (poll_gap_ms,默认 1 сек).
 * Она освобождает PHP-процесс на хостинге, чтобы нажатие кнопки в MAX
 * не стояло в очереди 10-35 секунд. Если пришла команда — паузы нет.
 * 3. GPS отправляется по интервалу, который прислал сервер, а не по
 * жёстким 10 секундам. Сервер (get_commands.php ред.7) теперь эти
 * координаты принимает и сохраняет.
 * 4. СТОП гасит звук сразу; ACK уходит с токеном.
 */
class GpsTrackingService : Service() {
    companion object {
        const val ACTION_START = "START"
        @Volatile var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL = "TaxiTrackerChannel"
        private const val HEARTBEAT_MS = 30 * 60 * 1000L // 30 минут жёстко
        private const val FAIL_DELAY_MS = 5000L // 5 сек только при ошибке связи
        private const val DEFAULT_GAP_MS = 1000L // пауза после пустого ответа
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    private lateinit var sound: SoundPlayer
    private lateinit var buffer: GpsBuffer
    private var lm: LocationManager? = null
    private var driverId = ""
    private var token = ""

    // Параметры, которыми командует сервер
    private var serverGpsInterval = 0 // 0 = GPS выключен
    private var gapMs = DEFAULT_GAP_MS
    private var repeatSec = 5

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

        // ★ ОДИН ЦИКЛ. Повторные вызовы только обновляют driver_id/token.
        if (loopJob?.isActive == true) {
            AppLog.i("loop", "already running — второй цикл НЕ запускаем")
        } else {
            loopJob = scope.launch { dogLoop() }
            AppLog.i("loop", "started")
        }

        return START_STICKY
    }

    /**
     * ГЛАВНЫЙ ЦИКЛ.
     * Команда пришла — реагируем сразу и сразу переподключаемся.
     * Ответ пустой — короткая пауза, чтобы хостинг успел обслужить MAX.
     * Ошибка связи — 5 секунд.
     */
    private suspend fun dogLoop() {
        while (scope.isActive) {
            val now = System.currentTimeMillis()

            val req = JSONObject().apply {
                put("driver_id", driverId)
                put("token", token)
                put("last_action_id", currentActionId)

                // Свежая точка — по интервалу сервера
                val f = fresh(lastLocation)
                if (f != null && serverGpsInterval > 0 && (now - lastSentAt >= serverGpsInterval * 1000L)) {
                    put("lat", f.latitude)
                    put("lng", f.longitude)
                    put("accuracy", f.accuracy.toDouble())
                    put("mode", "online")
                    put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
                    lastSentAt = now
                }

                if (now - lastHeartbeatAt > HEARTBEAT_MS) {
                    put("heartbeat", true)
                    lastHeartbeatAt = now
                }
            }

            val r = ApiClient.post("get_commands.php", req)

            if (r.code == 200 && r.body != null) {
                try {
                    val json = JSONObject(r.body)
                    val acted = handleServerResponse(json)
                    AppLog.flush(driverId, token)

                    if (acted) {
                        // Команда была — мгновенно новый виток, без паузы.
                        continue
                    }
                    // Пустой ответ — освобождаем процесс на хостинге.
                    delay(gapMs)
                } catch (e: Exception) {
                    AppLog.e("parse", e.message ?: "")
                    delay(FAIL_DELAY_MS)
                }
            } else {
                AppLog.e("net", "Fail: ${r.err ?: r.code}")
                delay(FAIL_DELAY_MS)
            }
        }
    }

    /** Возвращает true, если сервер прислал команду (звук/стоп/новый заказ). */
    private fun handleServerResponse(json: JSONObject): Boolean {
        var acted = false

        // Интервал GPS командует сервер
        val newGps = json.optInt("gps_interval", 0)
        if (newGps != serverGpsInterval) {
            serverGpsInterval = newGps
            startGps()
            updateNotif()
        }

        // Пауза между опросами и ритм повтора звука — тоже от сервера
        gapMs = json.optInt("poll_gap_ms", DEFAULT_GAP_MS.toInt()).toLong().coerceIn(300L, 5000L)
        val cfg = json.optJSONObject("config")
        if (cfg != null) repeatSec = cfg.optInt("sound_repeat_sec", 5).coerceIn(1, 60)

        // СТОП имеет приоритет: гасим всё
        val stop = json.optJSONArray("stop")
        if (stop != null && stop.length() > 0) {
            sound.stopAll()
            currentActionId = ""
            acted = true
        }

        // Звук
        val sounds = json.optJSONArray("sounds")
        val aid = json.optString("action_id", "")
        if (sounds != null && sounds.length() > 0 && aid.isNotEmpty() && aid != currentActionId) {
            currentActionId = aid
            val soundId = sounds.optInt(0, 1)
            if (soundId in 1..5) {
                sound.play(soundId, 10, 0, repeatSec)
                AppLog.i("sound", "play $soundId action=$aid")
            }
            scope.launch { sendAck(aid) }
            acted = true
        }

        // Новый заказ — сразу переподключаемся, чтобы не потерять следующий сигнал
        if (json.optInt("order_id", 0) > 0) acted = true

        return acted
    }

    private suspend fun sendAck(actionId: String) {
        val j = JSONObject()
            .put("driver_id", driverId)
            .put("token", token)
            .put("action_id", actionId)
        val r = ApiClient.post("api/api_ack.php", j)
        if (r.code != 200) AppLog.e("ack", "Fail: ${r.err ?: r.code}")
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
        loopJob?.cancel()
        loopJob = null
        scope.cancel()
        lm?.removeUpdates(listener)
        sound.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
