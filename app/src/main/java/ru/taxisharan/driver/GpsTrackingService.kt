package ru.taxisharan.driver

import android.app.Notification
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
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/* ═══════════════ ЖУРНАЛ (кольцевой буфер 50) ═══════════════ */
object AppLog {
    private const val MAX = 50
    private val buf = ArrayDeque<String>()

    @Synchronized
    fun e(tag: String, msg: String) {
        Log.e("TaxiSharan", "$tag: $msg")
        buf.addLast("${System.currentTimeMillis()} $tag: $msg")
        while (buf.size > MAX) buf.removeFirst()
    }

    @Synchronized
    fun lines(): List<String> = buf.toList()

    @Synchronized
    fun drain(): List<String> {
        val out = buf.toList()
        buf.clear()
        return out
    }

    @Synchronized
    fun addAll(lines: List<String>) {
        lines.forEach { buf.addLast(it) }
        while (buf.size > MAX) buf.removeFirst()
    }
}

/* ═══════════════ СЕТЬ (единственный клиент) ═══════════════ */
object ApiClient {
    const val BASE = "http://xn----7sbyhcf3beb0k.xn--p1ai/"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS) // больше long-poll hold 25 с
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    data class Reg(val driverId: String, val token: String)
    data class Command(val actionId: String, val sound: Int, val ttl: Int, val repeatCount: Int)
    data class Plan(val pollSec: Int, val gpsSec: Int)
    data class Commands(
        val mode: String,
        val commands: List<Command>,
        val stop: List<String>,
        val plan: Plan,
        val repeatSec: Int
    )
    data class Version(val code: Int, val name: String, val apkUrl: String, val notes: String)

    private suspend fun post(path: String, json: JSONObject): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(BASE + path)
                    .post(json.toString().toRequestBody(JSON_TYPE)).build()
                client.newCall(req).execute().use { r ->
                    val body = r.body?.string() ?: ""
                    if (!r.isSuccessful) {
                        AppLog.e("http", "$path HTTP ${r.code}")
                        Result.failure(IllegalStateException("HTTP ${r.code}"))
                    } else {
                        Result.success(JSONObject(body))
                    }
                }
            } catch (e: Exception) {
                AppLog.e("http", "$path: ${e.javaClass.simpleName}: ${e.message}")
                Result.failure(e)
            }
        }

    suspend fun register(phone: String): Result<Reg> =
        post("register_driver.php", JSONObject().put("phone", phone)).mapCatching { j ->
            if (j.optString("status") != "ok") error(j.optString("message", "ошибка регистрации"))
            Reg(j.getString("driver_id"), j.optString("token"))
        }

    suspend fun getCommands(
        driverId: String, token: String, lastActionId: String,
        played: List<String>, lat: Double, lng: Double
    ): Result<Commands> {
        val json = JSONObject()
            .put("driver_id", driverId).put("token", token)
            .put("last_action_id", lastActionId)
            .put("played", JSONArray(played))
        if (lat != 0.0 && lng != 0.0) json.put("lat", lat).put("lng", lng)
        return post("get_commands.php", json).mapCatching { parseCommands(it) }
    }

    /** Понимает новый формат (commands/stop/plan) и старый (sounds[] + ttl сверху). */
    private fun parseCommands(j: JSONObject): Commands {
        val cmds = mutableListOf<Command>()
        val newArr = j.optJSONArray("commands")
        if (newArr != null) {
            for (i in 0 until newArr.length()) {
                val o = newArr.optJSONObject(i) ?: continue
                cmds.add(Command(
                    actionId = o.optString("action_id", "cmd$i"),
                    sound = o.optInt("sound", o.optInt("id", 0)),
                    ttl = o.optInt("ttl", 0),
                    repeatCount = o.optInt("repeat_count", 1)
                ))
            }
        } else {
            val s = j.optJSONArray("sounds")
            val topTtl = j.optInt("ttl", 0)
            val topAction = j.optString("action_id", "")
            if (s != null) for (i in 0 until s.length()) {
                val el = s.opt(i)
                val snd: Int; val ttl: Int; val rc: Int; val aid: String
                if (el is JSONObject) {
                    snd = el.optInt("sound", el.optInt("id", 0))
                    ttl = el.optInt("ttl", if (snd == 1) (if (topTtl > 0) topTtl else 30) else 0)
                    rc = el.optInt("repeat_count", 1)
                    aid = el.optString("action_id", if (i == 0 && topAction.isNotEmpty()) topAction else "cmd$i")
                } else {
                    snd = (el as? Number)?.toInt() ?: 0
                    ttl = if (snd == 1) (if (topTtl > 0) topTtl else 30) else 0
                    rc = 1
                    aid = if (i == 0 && topAction.isNotEmpty()) topAction else "cmd$i"
                }
                if (snd > 0) cmds.add(Command(aid, snd, ttl, rc))
            }
        }
        val stop = mutableListOf<String>()
        j.optJSONArray("stop")?.let { for (i in 0 until it.length()) stop.add(it.optString(i)) }

        val planObj = j.optJSONObject("plan")
        val poll = (planObj?.optInt("poll_sec") ?: j.optInt("command_interval", 30)).coerceIn(5, 120)
        val gps = (planObj?.optInt("gps_sec") ?: j.optInt("gps_interval", 0)).coerceIn(0, 120)
        val repeat = j.optJSONObject("config")?.optInt("sound_repeat_sec", 5) ?: 5
        return Commands(j.optString("mode", "offline"), cmds, stop, Plan(poll, gps), repeat)
    }

    suspend fun sendPoint(driverId: String, token: String, point: JSONObject): Result<Int> =
        post("update_gps.php", point.put("driver_id", driverId).put("token", token))
            .mapCatching { j ->
                if (j.optString("status") != "ok") error(j.optString("message", "gps error"))
                j.optInt("saved", 1)
            }

    suspend fun sendPoints(driverId: String, token: String, points: JSONArray): Result<Int> =
        post("update_gps.php", JSONObject().put("driver_id", driverId).put("token", token).put("points", points))
            .mapCatching { j ->
                if (j.optString("status") != "ok") error(j.optString("message", "gps batch error"))
                j.optInt("saved", points.length())
            }

    suspend fun sos(driverId: String, token: String, lat: Double, lng: Double): Result<Unit> =
        post("api/api_sos.php", JSONObject().put("driver_id", driverId).put("token", token).put("lat", lat).put("lng", lng))
            .mapCatching { j -> if (j.optString("status") != "ok") error(j.optString("message", "sos error")) }

    suspend fun sendLogs(driverId: String, token: String, lines: List<String>): Result<Unit> =
        post("api/api_log.php", JSONObject().put("driver_id", driverId).put("token", token).put("lines", JSONArray(lines)))
            .mapCatching { Unit }

    suspend fun checkVersion(): Result<Version> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(BASE + "version.json").get().build()
            client.newCall(req).execute().use { r ->
                val j = JSONObject(r.body?.string() ?: "")
                Result.success(Version(
                    code = j.optInt("version_code", 0),
                    name = j.optString("version_name", ""),
                    apkUrl = j.optString("apk_url", j.optString("url", BASE + "taxi.apk")),
                    notes = j.optString("notes", "")
                ))
            }
        } catch (e: Exception) {
            AppLog.e("version", e.message ?: "err")
            Result.failure(e)
        }
    }
}

/* ═══════════════ ОФЛАЙН-БУФЕР ТОЧЕК (≤500) ═══════════════ */
class GpsBuffer(context: Context) {
    private val file = File(context.filesDir, "gps_buffer.json")
    private val lock = Any()

    private fun read(): JSONArray = try {
        if (file.exists()) JSONArray(file.readText()) else JSONArray()
    } catch (e: Exception) {
        AppLog.e("buffer", "read: ${e.message}")
        JSONArray()
    }

    private fun write(arr: JSONArray) {
        try { file.writeText(arr.toString()) } catch (e: Exception) { AppLog.e("buffer", "write: ${e.message}") }
    }

    fun add(point: JSONObject) = synchronized(lock) {
        val arr = read()
        arr.put(point)
        while (arr.length() > 500) arr.remove(0)
        write(arr)
    }

    fun take(): JSONArray = synchronized(lock) { read() }
    fun clear() = synchronized(lock) { write(JSONArray()) }
    fun count(): Int = synchronized(lock) { read().length() }
}

/* ═══════════════ ЗВУК: 3 файла → 5 сигналов, поверх беззвучного ═══════════════ */
class SoundPlayer(private val ctx: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val loops = mutableMapOf<String, Runnable>()
    private val played = LinkedHashSet<String>()

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun play(cmd: ApiClient.Command, repeatSec: Int) {
        synchronized(played) {
            if (!played.add(cmd.actionId)) return
            if (played.size > 200) played.iterator().let { it.next(); it.remove() }
        }
        when (cmd.sound) {
            1 -> startLoop(cmd, repeatSec)
            2 -> double(150L)
            3 -> repeat(cmd.repeatCount.coerceIn(1, 3), 400L)
            4 -> single()
            5 -> double(600L)
            else -> single()
        }
    }

    fun stop(actionId: String) {
        loops.remove(actionId)?.let { handler.removeCallbacks(it) }
    }

    fun stopAll() {
        loops.values.forEach { handler.removeCallbacks(it) }
        loops.clear()
    }

    private fun startLoop(cmd: ApiClient.Command, repeatSec: Int) {
        val deadline = System.currentTimeMillis() + cmd.ttl * 1000L
        val r = object : Runnable {
            override fun run() {
                playRaw(R.raw.sound1)
                val next = System.currentTimeMillis() + repeatSec * 1000L
                if (next < deadline) handler.postDelayed(this, repeatSec * 1000L)
                else loops.remove(cmd.actionId)
            }
        }
        loops[cmd.actionId] = r
        handler.post(r)
    }

    private fun single() = playRaw(R.raw.sound2)

    private fun double(gapMs: Long) {
        playRaw(R.raw.sound2)
        handler.postDelayed({ playRaw(R.raw.sound2) }, gapMs)
    }

    private fun repeat(times: Int, gapMs: Long) {
        playRaw(R.raw.sound3)
        for (i in 1 until times) handler.postDelayed({ playRaw(R.raw.sound3) }, gapMs * i)
    }

    private fun playRaw(resId: Int) {
        try {
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val mp = MediaPlayer()
            mp.setAudioAttributes(attrs)
            mp.setDataSource(ctx, Uri.parse("android.resource://${ctx.packageName}/$resId"))
            mp.setOnCompletionListener { it.release() }
            mp.setOnErrorListener { p, _, _ -> p.release(); true }
            mp.prepare()
            mp.start()
        } catch (e: Exception) {
            AppLog.e("sound", "play $resId: ${e.message}")
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        loops.clear()
    }
}

/* ═══════════════ СЕРВИС-ИСПОЛНИТЕЛЬ ПЛАНА СЕРВЕРА ═══════════════ */
class GpsTrackingService : Service() {

    companion object {
        const val ACTION_START = "START"
        var isRunning = false
        private const val NOTIF_ID = 101
        private const val CHANNEL_ID = "TaxiTrackerChannel"
        private const val FRESH_MS = 120_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var sound: SoundPlayer
    private lateinit var buffer: GpsBuffer
    private lateinit var lm: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null

    private var driverId = ""
    private var token = ""
    private var plan = ApiClient.Plan(30, 0)
    private var repeatSec = 5
    private var lastActionId = ""
    private val playedIds = ArrayDeque<String>()
    private var lastSentAt = 0L
    private var lastFix: Location? = null
    private var backoffSec = 5
    private var loopStarted = false
    private var mode = "offline"

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { scope.launch { handleFix(loc) } }
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Такси Трекер", NotificationManager.IMPORTANCE_LOW))
        }
        sound = SoundPlayer(this)
        buffer = GpsBuffer(this)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TaxiSharan:gps").apply { setReferenceCounted(false); acquire() }
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        driverId = intent?.getStringExtra("driver_id") ?: prefs.getString("driver_id", "") ?: ""
        token = intent?.getStringExtra("token") ?: prefs.getString("token", "") ?: ""
        // startForeground ВСЕГДА, даже при рестарте с null-intent
        startForegroundCompat(buildNotification())
        if (!loopStarted && driverId.isNotEmpty()) {
            loopStarted = true
            scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
            val fix = lastFix
            val lat = if (fix != null && System.currentTimeMillis() - fix.time < FRESH_MS) fix.latitude
                      else prefs.getFloat("last_lat", 0f).toDouble()
            val lng = if (fix != null && System.currentTimeMillis() - fix.time < FRESH_MS) fix.longitude
                      else prefs.getFloat("last_lng", 0f).toDouble()
            val res = ApiClient.getCommands(driverId, token, lastActionId, playedIds.toList(), lat, lng)
            if (res.isSuccess) {
                backoffSec = 5
                applyResponse(res.getOrThrow())
                flushBuffer()
                drainLogs()
                delay(plan.pollSec * 1000L)
            } else {
                delay(backoffSec * 1000L)
                backoffSec = (backoffSec * 2).coerceAtMost(30)
            }
        }
    }

    private suspend fun applyResponse(r: ApiClient.Commands) = withContext(Dispatchers.Main) {
        mode = r.mode
        repeatSec = r.repeatSec
        r.stop.forEach { sound.stop(it); if (it == lastActionId) lastActionId = "" }
        r.commands.forEach { cmd ->
            sound.play(cmd, repeatSec)
            playedIds.addLast(cmd.actionId); while (playedIds.size > 30) playedIds.removeFirst()
            if (cmd.sound == 1 && cmd.ttl > 0) lastActionId = cmd.actionId
        }
        plan = r.plan
        applyGps()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    /** GPS-подписка ровно по плану сервера: 0 = выключено. */
    private fun applyGps() {
        handler.post {
            try {
                lm.removeUpdates(listener)
                if (plan.gpsSec <= 0) return@post
                if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return@post
                val minTime = plan.gpsSec * 1000L
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTime, 0f, listener)
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, minTime, 0f, listener)
            } catch (e: SecurityException) {
                AppLog.e("gps", "perm: ${e.message}")
            }
        }
    }

    private suspend fun handleFix(loc: Location) {
        if (System.currentTimeMillis() - loc.time > FRESH_MS) return
        if (System.currentTimeMillis() - lastSentAt < 10_000) return
        lastFix = loc
        val point = JSONObject()
            .put("lat", loc.latitude).put("lng", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble()).put("mode", mode)
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
        if (!hasNetwork()) { buffer.add(point); return }
        val res = ApiClient.sendPoint(driverId, token, point)
        if (res.isSuccess) {
            lastSentAt = System.currentTimeMillis()
            val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
            p.edit().putInt("points_sent", p.getInt("points_sent", 0) + 1)
                .putFloat("last_lat", loc.latitude.toFloat()).putFloat("last_lng", loc.longitude.toFloat()).apply()
        } else {
            buffer.add(point)
        }
    }

    private suspend fun flushBuffer() {
        if (buffer.count() == 0 || !hasNetwork()) return
        val points = buffer.take()
        val res = ApiClient.sendPoints(driverId, token, points)
        if (res.isSuccess) {
            buffer.clear()
            val p = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
            p.edit().putInt("points_sent", p.getInt("points_sent", 0) + points.length()).apply()
        }
    }

    private suspend fun drainLogs() {
        val lines = AppLog.drain()
        if (lines.isEmpty()) return
        val res = ApiClient.sendLogs(driverId, token, lines)
        if (res.isFailure) AppLog.addAll(lines)
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun buildNotification(): Notification {
        val text = if (mode == "online") "🟢 Онлайн" else "🟡 Офлайн"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Такси Шаран").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).build()
    }

    override fun onDestroy() {
        scope.cancel()
        sound.release()
        try { lm.removeUpdates(listener) } catch (e: Exception) { AppLog.e("gps", "remove: ${e.message}") }
        try { wakeLock?.release() } catch (e: Exception) { AppLog.e("wake", e.message ?: "err") }
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
