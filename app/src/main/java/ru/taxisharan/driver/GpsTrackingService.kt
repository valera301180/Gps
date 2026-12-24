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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * GpsTrackingService — «СОБАЧКА НА ПОВОДКЕ». Редакция 7 (2026-12-24).
 *
 * ГЛАВНОЕ ПРОТИВ РЕД. 6: АДАПТИВНЫЙ РИТМ ОПРОСА.
 *   Пока плеер занят (звук играет / очередь не пуста) ИЛИ пришла команда —
 *   опрос каждые 400 мс: СТОП и следующие команды прилетают за <=0.4 сек.
 *   В простое — poll_gap_ms с сервера (1 сек): хостинг и батарея отдыхают.
 *   Быстрый режим живёт только те секунды, пока звучит заявка (<=20 сек).
 *
 * ЗАМЕР ЗАДЕРЖКИ СТОПА: в ветке stop пишется AppLog.i("sound","stop"),
 *   на сервере в это же мгновение trace-метка sound_stop. Разница времён
 *   app_log и trace = фактическая задержка СТОПА на телефоне.
 *
 * ОСТАЛЬНОЕ КАК В РЕД. 6: контракты commands[]/sounds[]/plan, память
 * recentAids, played[] резервом, буфер GPS при обрыве, один цикл loopJob.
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
        private const val FAST_GAP_MS = 400L   // ★ адаптивный ритм: звук играет или была команда
        private const val AID_MEMORY = 8
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private var flushJob: Job? = null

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
        if (flushJob?.isActive != true) {
            flushJob = scope.launch { flushLoop() }
        }

        return START_STICKY
    }

    private suspend fun dogLoop() {
        while (scope.isActive) {
            val now = System.currentTimeMillis()
            var pointIncluded = false

            val req = JSONObject().apply {
                put("driver_id", driverId)
                put("token", token)
                put("last_action_id", currentActionId)
                put("played", JSONArray(recentAids.toList()))
                put("mode", if (serverGpsInterval > 0) "online" else "offline_no_gps")

                val f = fresh(lastLocation)
                if (f != null && serverGpsInterval > 0 && (now - lastSentAt >= serverGpsInterval * 1000L)) {
                    put("lat", f.latitude)
                    put("lng", f.longitude)
                    put("accuracy", f.accuracy.toDouble())
                    put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
                    lastSentAt = now
                    pointIncluded = true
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
                    gapMs = json.optInt("poll_gap_ms", DEFAULT_GAP_MS.toInt()).toLong().coerceIn(300L, 5000L)
                    val acted = handleServerResponse(json)
                    AppLog.flush(driverId, token)
                    // ★ АДАПТИВНЫЙ РИТМ: команда пришла или плеер занят — 400 мс, иначе пауза сервера
                    delay(if (acted || sound.isBusy()) FAST_GAP_MS else gapMs)
                } catch (e: Exception) {
                    AppLog.e("parse", e.message ?: "")
                    delay(FAIL_DELAY_MS)
                }
            } else {
                AppLog.e("net", "Fail: ${r.err ?: r.code}")
                if (pointIncluded) {
                    val f = fresh(lastLocation)
                    if (f != null) buffer.add(JSONObject()
                        .put("driver_id", driverId).put("token", token)
                        .put("lat", f.latitude).put("lng", f.longitude)
                        .put("accuracy", f.accuracy.toDouble()).put("mode", "online"))
                }
                delay(FAIL_DELAY_MS)
            }
        }
    }

    private suspend fun flushLoop() {
        while (scope.isActive) {
            delay(30000)
            val arr = buffer.read()
            if (arr.length() > 0) {
                val j = JSONObject()
                    .put("driver_id", driverId)
                    .put("token", token)
                    .put("points", arr)
                val r = ApiClient.post("update_gps.php", j)
                if (r.code == 200) {
                    buffer.clear()
                    AppLog.i("buffer", "flushed " + arr.length())
                }
            }
        }
    }

    /** true = реально новая команда; пропуск известного aid возвращает false. */
    private fun handleServerResponse(json: JSONObject): Boolean {
        var acted = false

        val plan = json.optJSONObject("plan")
        val gi = if (plan != null) plan.optInt("gps_sec", serverGpsInterval) else json.optInt("gps_interval", serverGpsInterval)
        if (gi != serverGpsInterval) {
            serverGpsInterval = gi
            startGps()
            updateNotif()
        }

        json.optJSONObject("config")?.let { repeatSec = it.optInt("sound_repeat_sec", repeatSec).coerceIn(1, 60) }

        // СТОП: гасим плеер и очередь, пишем метку для замера задержки
        val stop = json.optJSONArray("stop")
        if (stop != null && stop.length() > 0) {
            sound.stopAll()
            currentActionId = ""
            AppLog.i("sound", "stop")
            acted = true
        }

        val cmds = json.optJSONArray("commands")
        if (cmds != null) {
            for (i in 0 until cmds.length()) {
                val c = cmds.optJSONObject(i) ?: continue
                val aid = c.optString("action_id", "")
                val s = c.optInt("sound", 0)
                val ttl = c.optInt("ttl", 0)
                val rc = c.optInt("repeat_count", 1)
                if (aid.isNotEmpty() && (aid == currentActionId || recentAids.contains(aid))) {
                    AppLog.i("sound", "skip known aid=$aid")
                    continue
                }
                if (aid.isNotEmpty()) { rememberAid(aid); currentActionId = aid }
                if (s in 1..5) {
                    sound.play(s, rc, ttl, repeatSec)
                    AppLog.i("sound", "play $s ttl=$ttl aid=$aid")
                    acted = true
                }
            }
        } else {
            val sounds = json.optJSONArray("sounds")
            val aid = json.optString("action_id", "")
            val ttl = json.optInt("ttl", 0)
            if (sounds != null && sounds.length() > 0 && aid.isNotEmpty()
                && aid != currentActionId && !recentAids.contains(aid)) {
                rememberAid(aid)
                currentActionId = aid
                for (i in 0 until sounds.length()) {
                    val s = sounds.optInt(i, 0)
                    if (s in 1..5) sound.play(s, 1, ttl, repeatSec)
                }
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
        flushJob?.cancel()
        loopJob = null
        flushJob = null
        scope.cancel()
        lm?.removeUpdates(listener)
        sound.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
