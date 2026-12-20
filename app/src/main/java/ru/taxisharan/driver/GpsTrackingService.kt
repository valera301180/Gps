package ru.taxisharan.driver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.common.GoogleApiAvailability
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class GpsTrackingService : Service() {

    companion object {
        const val ACTION_START = "START"
        var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL_ID = "TaxiTrackerChannel"
        private const val UPDATE_CHANNEL_ID = "update_channel"
        private const val UPDATE_NOTIF_ID = 102
        var BASE_URL = "https://xn----7sbyhcf3beb0k.xn--p1ai/api/"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var driverId = ""
    private var token = ""
    private var commandIntervalMs = 1000L
    private var gpsIntervalMs = 15000L
    private var currentMode = "offline"
    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var updateChecked = false
    private var ttlLeft = 0
    private var lastActionId = ""
    private var locationManager: LocationManager? = null
    private var useGms = true
    private var fused: com.google.android.gms.location.FusedLocationProviderClient? = null
    private val logBuffer = StringBuilder()

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { sendLocation(loc) }
        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        isRunning = true
        mediaPlayer = MediaPlayer()
        useGms = GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(this) == com.google.android.gms.common.ConnectionResult.SUCCESS
        if (useGms) fused = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            driverId = intent.getStringExtra("driver_id") ?: "UNKNOWN"
            token = intent.getStringExtra("token") ?: ""
            val saved = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("base_url", "") ?: ""
            if (saved.isNotEmpty()) BASE_URL = saved
            startForeground(NOTIF_ID, createNotification("🟡 Запуск..."))
            startLoops()
        }
        return START_STICKY
    }

    private fun startLoops() {
        handler.post(object : Runnable {
            override fun run() {
                try { fetchCommands() } catch (e: Exception) { log("warn", "cmd", e.message ?: "") }
                handler.postDelayed(this, commandIntervalMs)
            }
        })
        handler.post(object : Runnable {
            override fun run() {
                try { requestLocation() } catch (e: Exception) { log("warn", "gps", e.message ?: "") }
                handler.postDelayed(this, gpsIntervalMs)
            }
        })
        handler.post(object : Runnable {
            override fun run() {
                try { heartbeat() } catch (e: Exception) { log("warn", "hb", e.message ?: "") }
                handler.postDelayed(this, 60000)
            }
        })
        handler.post(object : Runnable {
            override fun run() {
                if (ttlLeft > 0) { ttlLeft -= 5; playSound(1) }
                handler.postDelayed(this, 5000)
            }
        })
    }

    private fun body(json: JSONObject): RequestBody =
        json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun post(url: String, json: JSONObject): String? {
        json.put("driver_id", driverId)
        if (token.isNotEmpty()) json.put("token", token)
        val req = Request.Builder().url(BASE_URL + url).post(body(json)).build()
        return try {
            client.newCall(req).execute().use { r ->
                val s = r.body?.string()
                if (!r.isSuccessful) log("warn", "http", "$url -> ${r.code}")
                flushLogs()
                s
            }
        } catch (e: Exception) { log("error", "http", "$url ${e.message}"); null }
    }

    private fun fetchCommands() {
        val resp = post("get_commands.php", JSONObject()) ?: return
        val r = JSONObject(resp)
        if (r.optString("status") != "ok") return
        val newMode = r.optString("mode", "offline")
        if (newMode != currentMode) {
            currentMode = newMode
            notify(NOTIF_ID, createNotification(if (currentMode == "online") "🔵 Онлайн" else "🟡 Офлайн"))
        }
        commandIntervalMs = (r.optInt("command_interval", 1) * 1000L).coerceAtLeast(500L)
        gpsIntervalMs = r.optInt("gps_interval", 15) * 1000L
        ttlLeft = r.optInt("ttl", 0)
        lastActionId = r.optString("action_id", "")
        val cfg = r.optJSONObject("config")
        val sounds = r.optJSONArray("sounds")
        if (sounds != null && sounds.length() > 0) {
            for (i in 0 until sounds.length()) {
                val id = sounds.optInt(i)
                cfg?.optJSONObject("sounds")?.optJSONObject(id.toString())?.let { cacheSound(id, it) }
                playSound(id)
                ack(lastActionId, "sound")
            }
        }
        if (r.optInt("order_id", 0) > 0 && lastActionId.isNotEmpty()) ack(lastActionId, "seen")
        checkForUpdate()
    }

    private fun ack(actionId: String, kind: String) {
        if (actionId.isEmpty()) return
        post("api_ack.php", JSONObject().put("action_id", actionId).put("kind", kind))
    }

    private fun heartbeat() { post("api_heartbeat.php", JSONObject().put("shift", "")) }

    private fun cacheSound(id: Int, obj: JSONObject) {
        try {
            val url = obj.optString("url"); val hash = obj.optString("hash")
            if (url.isEmpty()) return
            val dir = File(filesDir, "sounds"); if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "sound_$id.wav")
            val mf = File(dir, "sound_$id.hash")
            if (f.exists() && mf.exists() && mf.readText() == hash) return
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) { f.writeBytes(r.body!!.bytes()); mf.writeText(hash) }
            }
        } catch (e: Exception) { log("warn", "sound_dl", e.message ?: "") }
    }

    private fun playSound(id: Int) {
        try {
            val cached = File(filesDir, "sounds/sound_$id.wav")
            mediaPlayer?.stop(); mediaPlayer?.reset()
            if (cached.exists()) mediaPlayer?.setDataSource(cached.absolutePath)
            else {
                val resId = if (id == 1) R.raw.sound1 else R.raw.sound2
                mediaPlayer?.setDataSource(this, android.net.Uri.parse("android.resource://$packageName/$resId"))
            }
            mediaPlayer?.prepare(); mediaPlayer?.start()
        } catch (e: Exception) { log("error", "play", e.message ?: "") }
    }

    private fun lastKnown(): Location? {
        val lm = locationManager ?: return null
        return try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (e: SecurityException) { null }
    }

    private fun requestLocation() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        if (useGms && fused != null) {
            fused!!.getCurrentLocation(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { loc -> sendLocation(loc ?: lastKnown() ?: return@addOnSuccessListener) }
                .addOnFailureListener { lastKnown()?.let { sendLocation(it) } }
        } else {
            val lm = locationManager ?: return
            val prov = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
                       else LocationManager.NETWORK_PROVIDER
            try {
                lm.removeUpdates(locationListener)
                lm.requestLocationUpdates(prov, gpsIntervalMs, 0f, locationListener)
            } catch (e: SecurityException) { log("warn", "gps_perm", e.message ?: "") }
            lastKnown()?.let { sendLocation(it) }
        }
    }

    private fun sendLocation(loc: Location) {
        val json = JSONObject()
            .put("lat", loc.latitude).put("lng", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble()).put("mode", currentMode)
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
        val ok = post("update_gps.php", json) != null
        if (ok) {
            // ★ РЕД. 4: обновляем счётчик и координаты для экрана
            val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
            p.edit()
                .putInt("points_sent", p.getInt("points_sent", 0) + 1)
                .putFloat("last_lat", loc.latitude.toFloat())
                .putFloat("last_lng", loc.longitude.toFloat())
                .apply()
            flushBuffer()
        } else bufferPoint(loc)
    }

    private fun bufferPoint(loc: Location) {
        try {
            val f = File(filesDir, "gps_buffer.json")
            val lines = if (f.exists()) f.readLines().toMutableList() else mutableListOf()
            lines.add(JSONObject().put("lat", loc.latitude).put("lng", loc.longitude)
                .put("accuracy", loc.accuracy.toDouble()).put("ts", System.currentTimeMillis()).toString())
            while (lines.size > 500) lines.removeAt(0)
            f.writeText(lines.joinToString("\n"))
        } catch (e: Exception) { log("error", "buf", e.message ?: "") }
    }

    private fun flushBuffer() {
        try {
            val f = File(filesDir, "gps_buffer.json")
            if (!f.exists() || f.length() == 0L) return
            val arr = org.json.JSONArray()
            f.readLines().filter { it.isNotBlank() }.forEach { arr.put(JSONObject(it)) }
            post("update_gps.php", JSONObject().put("points", arr))
            f.delete()
        } catch (e: Exception) { log("warn", "buf_flush", e.message ?: "") }
    }

    private fun log(level: String, tag: String, msg: String) {
        Log.e("TaxiSharan", "$level/$tag: $msg")
        synchronized(logBuffer) { logBuffer.append(level).append('|').append(tag).append('|').append(msg).append('\n') }
    }

    private fun flushLogs() {
        synchronized(logBuffer) {
            if (logBuffer.isEmpty()) return
            val text = logBuffer.toString(); logBuffer.setLength(0)
            try { post("api_log.php", JSONObject().put("level", "warn").put("tag", "buffer").put("message", text.take(2000))) }
            catch (e: Exception) { logBuffer.append(text) }
        }
    }

    private fun checkForUpdate() {
        if (updateChecked) return
        updateChecked = true
        try {
            val req = Request.Builder().url(BASE_URL + "version.json").build()
            client.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(c: okhttp3.Call, e: java.io.IOException) { log("warn", "upd", e.message ?: "") }
                override fun onResponse(c: okhttp3.Call, r: okhttp3.Response) {
                    if (!r.isSuccessful) return
                    try {
                        val j = JSONObject(r.body?.string() ?: return)
                        val server = j.optInt("version_code", 0)
                        val cur = packageManager.getPackageInfo(packageName, 0).versionCode
                        if (server > cur) showUpdateNotification()
                    } catch (e: Exception) { log("warn", "upd_parse", e.message ?: "") }
                }
            })
        } catch (e: Exception) { log("warn", "upd", e.message ?: "") }
    }

    private fun showUpdateNotification() {
        val intent = Intent(this, UpdateActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notify(UPDATE_NOTIF_ID, NotificationCompat.Builder(this, UPDATE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("🔄 Вышло обновление!").setContentText("Нажмите, чтобы скачать")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).setAutoCancel(true).build())
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Такси Трекер", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(UPDATE_CHANNEL_ID, "Обновления", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    private fun notify(id: Int, n: android.app.Notification) =
        getSystemService(NotificationManager::class.java)?.notify(id, n)

    private fun createNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Такси Шаран").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).build()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { locationManager?.removeUpdates(locationListener) } catch (e: Exception) {}
        mediaPlayer?.release()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
