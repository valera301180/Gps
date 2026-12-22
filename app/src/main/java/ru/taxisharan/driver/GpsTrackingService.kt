package ru.taxisharan.driver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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
import java.util.Date
import java.util.Locale

class GpsTrackingService : Service() {
    companion object {
        const val ACTION_START = "START"
        var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL = "TaxiTrackerChannel"
        private const val FRESH_MS = 120000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sound: SoundPlayer
    private lateinit var buffer: GpsBuffer
    private var lm: LocationManager? = null
    private var driverId = ""
    private var token = ""
    private var pollSec = 5
    private var gpsSec = 15
    private var repeatSec = 5
    private var mode = "online"
    private var lastSentAt = 0L
    private var lastLocation: Location? = null
    private val played = LinkedHashSet<String>()
    private var lastActionId = ""
    private var pollJob: Job? = null
    private var flushJob: Job? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            lastLocation = loc
            saveLast(loc)
            maybeSend(loc)
        }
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
        startGps()
        if (pollJob == null) pollJob = scope.launch { pollLoop() }
        if (flushJob == null) flushJob = scope.launch { flushLoop() }
        return START_STICKY
    }

    private fun notif() = NotificationCompat.Builder(this, CHANNEL)
        .setContentTitle("Такси Шаран")
        .setContentText(if (mode == "online") "🔵 Онлайн" else "🟡 Офлайн")
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setOngoing(true)
        .build()

    private fun startForegroundCompat() {
        ServiceCompat.startForeground(
            this, NOTIF_ID, notif(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        )
    }

    private fun updateNotif() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif())
    }

    private fun startGps() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            lm?.removeUpdates(listener)
            if (gpsSec > 0) {
                val mt = gpsSec * 1000L
                if (lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true)
                    lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, mt, 0f, listener, Looper.getMainLooper())
                if (lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true)
                    lm?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, mt, 0f, listener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) {
            AppLog.e("gps", e.message ?: "")
        }
    }

    private fun saveLast(loc: Location) {
        getSharedPreferences("TaxiPrefs", MODE_PRIVATE).edit()
            .putFloat("last_lat", loc.latitude.toFloat())
            .putFloat("last_lng", loc.longitude.toFloat())
            .apply()
    }

    private fun fresh(loc: Location?): Location? =
        if (loc != null && System.currentTimeMillis() - loc.time <= FRESH_MS) loc else null

    private fun pointJson(loc: Location) = JSONObject()
        .put("driver_id", driverId)
        .put("token", token)
        .put("lat", loc.latitude)
        .put("lng", loc.longitude)
        .put("accuracy", loc.accuracy.toDouble())
        .put("mode", mode)
        .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))

    private fun incPoints() {
        val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        p.edit().putInt("points_sent", p.getInt("points_sent", 0) + 1).apply()
    }

    private fun maybeSend(loc: Location) {
        if (System.currentTimeMillis() - loc.time > FRESH_MS) return
        if (System.currentTimeMillis() - lastSentAt < 10000) return
        scope.launch {
            val j = pointJson(loc)
            val r = ApiClient.post("update_gps.php", j)
            if (r.code == 200) {
                lastSentAt = System.currentTimeMillis()
                incPoints()
            } else {
                buffer.add(j)
                AppLog.e("gps", "send fail " + (r.err ?: ("HTTP " + r.code)))
            }
        }
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val j = JSONObject()
                .put("driver_id", driverId)
                .put("token", token)
                .put("last_action_id", lastActionId)
                .put("played", JSONArray(played.toList()))
            val f = fresh(lastLocation)
            if (f != null) {
                j.put("lat", f.latitude)
                j.put("lng", f.longitude)
            }
            val r = ApiClient.post("get_commands.php", j)
            if (r.code == 200 && r.body != null) {
                handle(r.body)
                AppLog.flush(driverId, token)
            } else {
                AppLog.e("cmd", r.err ?: ("HTTP " + r.code))
            }
            delay(pollSec * 1000L)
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

    private fun handle(body: String) {
        try {
            val o = JSONObject(body)
            mode = o.optString("mode", mode)
            o.optJSONObject("config")?.let { repeatSec = it.optInt("sound_repeat_sec", repeatSec) }
            o.optJSONObject("plan")?.let {
                val ng = it.optInt("gps_sec", gpsSec)
                val changed = ng != gpsSec
                pollSec = it.optInt("poll_sec", pollSec).coerceAtLeast(2)
                gpsSec = ng
                if (changed) startGps()
            }
            updateNotif()
            val stop = o.optJSONArray("stop")
            if (stop != null && stop.length() > 0) sound.stopAll()
            val cmds = o.optJSONArray("commands")
            if (cmds != null) {
                for (i in 0 until cmds.length()) {
                    val c = cmds.getJSONObject(i)
                    val aid = c.optString("action_id")
                    val s = c.optInt("sound")
                    val ttl = c.optInt("ttl", 0)
                    val rc = c.optInt("repeat_count", 1)
                    if (aid.isNotEmpty()) {
                        played.add(aid)
                        lastActionId = aid
                    }
                    sound.play(s, rc, ttl, repeatSec)
                }
            } else {
                o.optJSONArray("sounds")?.let {
                    for (i in 0 until it.length()) sound.play(it.optInt(i), 1, 0, repeatSec)
                }
            }
        } catch (e: Exception) {
            AppLog.e("parse", e.message ?: "")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        try {
            lm?.removeUpdates(listener)
        } catch (e: Exception) {
            AppLog.e("gps", e.message ?: "")
        }
        sound.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
