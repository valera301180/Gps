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
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * GpsTrackingService — «СОБАЧКА НА ПОВОДКЕ». Редакция 5.
 *
 * ЧТО ИСПРАВЛЕНО ПРОТИВ РЕД. 3/4:
 * 1. ПАМЯТЬ action_id: recentAids хранит последние 8 команд.
 *    Ред. 3 после СТОПА сбрасывала currentActionId="" и старая
 *    не съеденная команда игралась заново — это был дубль.
 * 2. ВСЕ ЗВУКИ МАССИВА: sounds:[3,4] играются оба через очередь
 *    SoundPlayer ред. 2. Ред. 3 играла только sounds[0] — звук 4 терялся.
 * 3. ГОРЯЧИЙ ЦИКЛ: пропуск известной команды не ставит acted=true,
 *    клиент уходит в delay(gapMs), а не долбит хостинг.
 * 4. TTL ЧИТАЕТСЯ С СЕРВЕРА: заявка повторяется, пока жив заказ.
 * 5. ACK в ОТДЕЛЬНОМ scope: onDestroy основного scope не убивает
 *    подтверждение, сервер не переотправляет команду зря.
 * 6. mode ШЛЁТСЯ ВСЕГДА: сервер не видит mode="" при выключенном GPS.
 */
class GpsTrackingService : Service() {
    companion object {
        const val ACTION_START = "START"
        @Volatile var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL = "TaxiTrackerChannel"
        private const val HEARTBEAT_MS = 30 * 60 * 1000L
        private const val FAIL_DELAY_MS = 5000L
        private const val DEFAULT_GAP_MS = 1000L
        private const val AID_MEMORY = 8
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    private lateinit var sound: SoundPlayer
    private lateinit var buffer: GpsBuffer
    private var lm: LocationManager? = null
    private var driverId = ""
    private var token = ""

    private var serverGpsInterval = 0
    private var gapMs = DEFAULT_GAP_MS
    private var repeatSec = 5

    private var lastLocation: Location? = null
    private var lastSentAt = 0L
    private var lastHeartbeatAt = 0L
    private var currentActionId = ""
    private val recentAids = ArrayDeque<String>(AID_MEMORY)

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

        if (loopJob?.isActive == true) {
            AppLog.i("loop", "already running — второй цикл НЕ запускаем")
        } else {
            loopJob = scope.launch { dogLoop() }
            AppLog.i("loop", "started")
        }

        return START_STICKY
    }

    private suspend fun dogLoop() {
        while (scope.isActive) {
            val now = System.currentTimeMillis()

            val req = JSONObject().apply {
                put("driver_id", driverId)
                put("token", token)
                put("last_action_id", currentActionId)
                put("mode", if (serverGpsInterval > 0) "online" else "offline_no_gps")

                val f = fresh(lastLocation)
                if (f != null && serverGpsInterval > 0 && (now - lastSentAt >= serverGpsInterval * 1000L)) {
                    put("lat", f.latitude)
                    put("lng", f.longitude)
                    put("accuracy", f.accuracy.toDouble())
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

                    if (acted) continue          // новая команда — сразу новый виток
                    delay(gapMs)                 // пусто или известная — пауза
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

    /** true = реально новая команда; пропуск известного aid возвращает false. */
    private fun handleServerResponse(json: JSONObject): Boolean {
        var acted = false

        val newGps = json.optInt("gps_interval", 0)
        if (newGps != serverGpsInterval) {
            serverGpsInterval = newGps
            startGps()
            updateNotif()
        }

        gapMs = json.optInt("poll_gap_ms", DEFAULT_GAP_MS.toInt()).toLong().coerceIn(300L, 5000L)
        val cfg = json.optJSONObject("config")
        if (cfg != null) repeatSec = cfg.optInt("sound_repeat_sec", 5).coerceIn(1, 60)

        // СТОП: гасим плеер и очередь. Память aid НЕ сбрасываем — дубль не пройдёт.
        val stop = json.optJSONArray("stop")
        if (stop != null && stop.length() > 0) {
            sound.stopAll()
            currentActionId = ""
            acted = true
        }

        // Звук: пакетная дедупликация по aid + очередь всех элементов массива.
        val sounds = json.optJSONArray("sounds")
        val aid = json.optString("action_id", "")
        if (sounds != null && sounds.length() > 0 && aid.isNotEmpty()) {
            if (aid == currentActionId || recentAids.contains(aid)) {
                AppLog.i("sound", "skip known aid=$aid")
            } else {
                rememberAid(aid)
                currentActionId = aid
                val ttl = json.optInt("ttl", 0)
                var queued = 0
                for (i in 0 until sounds.length()) {
                    val id = sounds.optInt(i, 0)
                    if (id in 1..5) {
                        sound.enqueue(id, ttl, repeatSec)
                        queued++
                    }
                }
                AppLog.i("sound", "queued=$queued ttl=$ttl aid=$aid")
                ackScope.launch { sendAck(aid) }
                acted = true
            }
        }

        if (json.optInt("order_id", 0) > 0) acted = true

        return acted
    }

    private fun rememberAid(aid: String) {
        recentAids.addLast(aid)
        while (recentAids.size > AID_MEMORY) recentAids.removeFirst()
    }

    private suspend fun sendAck(actionId: String) {
        val j = JSONObject()
            .put("driver_id", driverId)
            .put("token", token)
            .put("action_id", actionId)
        val r = ApiClient.post("api/api_ack.php", j)
        if (r.code != 200) AppLog.e("ack", "Fail: ${r.err ?: r.code}")
        else AppLog.i("ack", "ok aid=$actionId")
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
        // ackScope НЕ отменяем: подтверждение должно долететь
        lm?.removeUpdates(listener)
        sound.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
