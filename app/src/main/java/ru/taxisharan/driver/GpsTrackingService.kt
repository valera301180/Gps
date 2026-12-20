package ru.taxisharan.driver

import android.app.NotificationChannel
import android.app.NotificationManager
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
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
        // корень по http — проверенный приёмник
        var BASE_URL = "http://xn----7sbyhcf3beb0k.xn--p1ai/"
        private const val FRESH_MS = 120000L // точка старше 2 мин = кэш, не шлём
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS).build()
    private var driverId = ""
    private var token = ""
    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var lastSentAt = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { maybeSend(loc) }
        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)!!
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Такси Трекер", NotificationManager.IMPORTANCE_LOW))
        }
        isRunning = true
        mediaPlayer = MediaPlayer()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            driverId = intent.getStringExtra("driver_id") ?: "UNKNOWN"
            token = intent.getStringExtra("token") ?: ""
            val saved = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("base_url", "") ?: ""
            if (saved.isNotEmpty()) BASE_URL = saved
            startForeground(NOTIF_ID, NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Такси Шаран").setContentText("🟢 на связи")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).build())
            startGps()
            handler.post(object : Runnable {
                override fun run() {
                    try { fetchCommands() } catch (e: Exception) { Log.e("TaxiSharan", "cmd: ${e.message}") }
                    handler.postDelayed(this, 5000)
                }
            })
        }
        return START_STICKY
    }

    /** Непрерывный GPS через LocationManager (без Google-сервисов). */
    private fun startGps() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = locationManager ?: return
        try {
            lm.removeUpdates(listener)
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 15000L, 0f, listener)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 15000L, 0f, listener)
        } catch (e: SecurityException) { Log.e("TaxiSharan", "gps perm: ${e.message}") }
    }

    /** Шлём только свежую точку; старый кэш игнорируем. */
    private fun maybeSend(loc: Location) {
        val age = System.currentTimeMillis() - loc.time
        if (age > FRESH_MS) return
        if (System.currentTimeMillis() - lastSentAt < 10000) return
        lastSentAt = System.currentTimeMillis()
        val json = JSONObject().put("lat", loc.latitude).put("lng", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble()).put("mode", "online")
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
        if (post("update_gps.php", json) != null) {
            val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
            p.edit().putInt("points_sent", p.getInt("points_sent", 0) + 1)
                .putFloat("last_lat", loc.latitude.toFloat()).putFloat("last_lng", loc.longitude.toFloat()).apply()
        }
    }

    private fun body(json: JSONObject): RequestBody =
        json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun post(path: String, json: JSONObject): String? {
        json.put("driver_id", driverId)
        if (token.isNotEmpty()) json.put("token", token)
        return try {
            client.newCall(Request.Builder().url(BASE_URL + path).post(body(json)).build()).execute().use { r -> r.body?.string() }
        } catch (e: Exception) { Log.e("TaxiSharan", "post $path: ${e.message}"); null }
    }

    private fun fetchCommands() {
        val resp = post("get_commands.php", JSONObject()) ?: return
        try {
            val r = JSONObject(resp)
            val sounds = r.optJSONArray("sounds")
            if (sounds != null) for (i in 0 until sounds.length()) playSound(sounds.optInt(i))
        } catch (e: Exception) { Log.e("TaxiSharan", "parse: ${e.message}") }
    }

    /** Звук ВСТРОЕННЫЙ в APK (res/raw). Сервер шлёт только номер. */
    private fun playSound(id: Int) {
        try {
            val resId = when (id) {
                1 -> R.raw.sound1
                2 -> R.raw.sound2
                3 -> R.raw.sound2
                4 -> R.raw.sound2
                else -> R.raw.sound1
            }
            mediaPlayer?.stop(); mediaPlayer?.reset()
            mediaPlayer?.setDataSource(this, android.net.Uri.parse("android.resource://$packageName/$resId"))
            mediaPlayer?.prepare(); mediaPlayer?.start()
        } catch (e: Exception) { Log.e("TaxiSharan", "play: ${e.message}") }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { locationManager?.removeUpdates(listener) } catch (e: Exception) {}
        mediaPlayer?.release(); isRunning = false; super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
