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
import android.os.Bundle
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
        
        // Таймаут свежести точки (2 минуты)
        private const val FRESH_MS = 120_000L
        
        // Интервал heartbeat (30 минут)
        private const val HEARTBEAT_INTERVAL_MS = 30 * 60 * 1000L
        
        // Дефолтный интервал опроса (5 секунд)
        private const val DEFAULT_POLL_SEC = 5
        
        // Интервал проверки связи при обрыве (5 секунд)
        private const val RECOVERY_POLL_SEC = 5
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    
    private lateinit var soundPlayer: SoundPlayer
    private lateinit var gpsBuffer: GpsBuffer
    private var locationManager: LocationManager? = null
    
    private var driverId = ""
    private var token = ""
    
    // Текущие настройки интервалов (управляются сервером)
    private var pollIntervalSec = DEFAULT_POLL_SEC
    private var gpsIntervalSec = 15 // Дефолт, пока сервер не скажет иначе
    
    // Последняя известная локация
    private var lastLocation: Location? = null
    
    // Счётчики времени
    private var lastGpsSentAt = 0L
    private var lastHeartbeatAt = 0L
    private var consecutiveErrors = 0
    
    // Флаг активности (сервер переключает)
    private var mode = "online"
    
    private var pollJob: Job? = null

    // Слушатель GPS (просто обновляет lastLocation, не отправляет сам)
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            lastLocation = loc
            saveLastLocation(loc)
        }
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        
        // Создаём канал уведомлений
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Такси Трекер", NotificationManager.IMPORTANCE_LOW)
            )
        }
        
        soundPlayer = SoundPlayer(this)
        gpsBuffer = GpsBuffer(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        driverId = intent?.getStringExtra("driver_id") ?: prefs.getString("driver_id", "") ?: ""
        token = intent?.getStringExtra("token") ?: prefs.getString("token", "") ?: ""
        
        startForegroundCompat()
        startGpsUpdates()
        
        // Запускаем единый цикл опроса
        if (pollJob == null || !pollJob!!.isActive) {
            pollJob = scope.launch { pollLoop() }
        }
        
        return START_STICKY
    }

    /**
     * Единый цикл опроса сервера.
     * Делает три вещи в одном запросе:
     * 1. Heartbeat (раз в 30 мин)
     * 2. GPS точка (если пришла пора или есть буфер)
     * 3. Получение команд (звук, стоп, смена интервала)
     */
    private suspend fun pollLoop() {
        while (scope.isActive) {
            val now = System.currentTimeMillis()
            
            // Собираем тело запроса
            val body = JSONObject().apply {
                put("driver_id", driverId)
                put("token", token)
                
                // Heartbeat флаг
                val needHeartbeat = (now - lastHeartbeatAt) >= HEARTBEAT_INTERVAL_MS
                if (needHeartbeat) {
                    put("heartbeat", true)
                }
                
                // GPS точка (если свежая и пора слать)
                val freshLoc = freshLocation(lastLocation)
                val needGps = freshLoc != null && 
                              (now - lastGpsSentAt) >= (gpsIntervalSec * 1000L)
                
                if (needGps) {
                    put("lat", freshLoc.latitude)
                    put("lng", freshLoc.longitude)
                    put("accuracy", freshLoc.accuracy.toDouble())
                    put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date(freshLoc.time)))
                }
                
                // Буфер точек (если есть офлайн-данные)
                val bufferedPoints = gpsBuffer.read()
                if (bufferedPoints.length() > 0) {
                    put("points", bufferedPoints)
                }
                
                put("mode", mode)
            }
            
            // Отправляем запрос
            val res = ApiClient.post("get_commands.php", body)
            
            if (res.code == 200 && res.body != null) {
                // Успех: сбрасываем счётчик ошибок
                consecutiveErrors = 0
                
                try {
                    handleServerResponse(res.body, needHeartbeatCheck = (now - lastHeartbeatAt) >= HEARTBEAT_INTERVAL_MS)
                    
                    // Обновляем метки времени
                    if ((now - lastHeartbeatAt) >= HEARTBEAT_INTERVAL_MS) {
                        lastHeartbeatAt = now
                    }
                    
                    // Если отправили GPS точку — обновляем метку
                    val freshLoc = freshLocation(lastLocation)
                    if (freshLoc != null && (now - lastGpsSentAt) >= (gpsIntervalSec * 1000L)) {
                        lastGpsSentAt = now
                        incPointsCounter()
                    }
                    
                    // Если был буфер и сервер принял — очищаем
                    if (gpsBuffer.size() > 0) {
                        gpsBuffer.clear()
                        AppLog.i("buffer", "flushed via poll")
                    }
                    
                    // Flush логов приложения
                    AppLog.flush(driverId, token)
                    
                } catch (e: Exception) {
                    AppLog.e("parse", e.message ?: "unknown parse error")
                }
                
                // Ждём интервал, который указал сервер (или дефолтный)
                delay(pollIntervalSec * 1000L)
                
            } else {
                // Ошибка сети или сервера
                consecutiveErrors++
                AppLog.e("poll", "code=${res.code} err=${res.err}")
                
                // Если точка была в теле запроса, но не ушла — сохраняем в буфер
                val freshLoc = freshLocation(lastLocation)
                if (freshLoc != null) {
                    val point = JSONObject().apply {
                        put("driver_id", driverId)
                        put("token", token)
                        put("lat", freshLoc.latitude)
                        put("lng", freshLoc.longitude)
                        put("accuracy", freshLoc.accuracy.toDouble())
                        put("mode", mode)
                        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date(freshLoc.time)))
                    }
                    gpsBuffer.add(point)
                }
                
                // При ошибке переключаемся на режим восстановления (5 сек)
                val recoveryDelay = if (consecutiveErrors >= 3) RECOVERY_POLL_SEC else pollIntervalSec
                delay(recoveryDelay * 1000L)
            }
        }
    }

    /**
     * Обработка ответа сервера. Моментальное выполнение команд.
     */
    private fun handleServerResponse(jsonStr: String, needHeartbeatCheck: Boolean) {
        val json = JSONObject(jsonStr)
        
        // 1. Обновляем режим
        mode = json.optString("mode", mode)
        updateNotification()
        
        // 2. Обновляем интервалы (сервер управляет)
        val serverPoll = json.optInt("command_interval", DEFAULT_POLL_SEC)
        if (serverPoll > 0) {
            pollIntervalSec = serverPoll.coerceAtLeast(2) // Минимум 2 секунды
        }
        
        val serverGps = json.optInt("gps_interval", gpsIntervalSec)
        if (serverGps >= 0) {
            gpsIntervalSec = serverGps
        }
        
        // 3. Команда STOP (моментально гасим звук)
        val stopCmd = json.optJSONArray("stop")
        if (stopCmd != null && stopCmd.length() > 0) {
            soundPlayer.stopAll()
            AppLog.i("cmd", "STOP received")
        }
        
        // 4. Команды звуков (моментально играем)
        val commands = json.optJSONArray("commands")
        if (commands != null && commands.length() > 0) {
            for (i in 0 until commands.length()) {
                val cmd = commands.getJSONObject(i)
                val actionId = cmd.optString("action_id", "")
                val soundNum = cmd.optInt("sound", 0)
                val repeatCount = cmd.optInt("repeat_count", 1)
                val repeatSec = cmd.optInt("repeat_sec", 5)
                val ttl = cmd.optInt("ttl", 0)
                
                if (soundNum > 0) {
                    // Играем звук
                    soundPlayer.play(soundNum, repeatCount, ttl, repeatSec)
                    AppLog.i("sound", "play #$soundNum action=$actionId repeat=$repeatCount")
                    
                    // ACK: подтверждаем серверу, что звук получен
                    if (actionId.isNotEmpty()) {
                        sendAck(actionId)
                    }
                }
            }
        } else {
            // Старый формат sounds[] (для совместимости)
            val sounds = json.optJSONArray("sounds")
            if (sounds != null && sounds.length() > 0) {
                val actionId = json.optString("action_id", "")
                val repeatSec = json.optJSONObject("config")?.optInt("sound_repeat_sec", 5) ?: 5
                
                for (i in 0 until sounds.length()) {
                    val soundNum = sounds.optInt(i, 0)
                    if (soundNum > 0) {
                        soundPlayer.play(soundNum, 1, 0, repeatSec)
                        AppLog.i("sound", "play legacy #$soundNum")
                        
                        if (actionId.isNotEmpty() && i == 0) {
                            sendAck(actionId)
                        }
                    }
                }
            }
        }
    }

    /**
     * Отправка ACK звука на сервер (асинхронно, не блокирует цикл)
     */
    private fun sendAck(actionId: String) {
        scope.launch {
            try {
                val body = JSONObject().apply {
                    put("driver_id", driverId)
                    put("token", token)
                    put("action_id", actionId)
                    put("kind", "sound")
                }
                ApiClient.post("api/api_ack.php", body)
            } catch (e: Exception) {
                AppLog.e("ack", e.message ?: "failed")
            }
        }
    }

    /**
     * Проверка свежести локации
     */
    private fun freshLocation(loc: Location?): Location? {
        if (loc == null) return null
        if (System.currentTimeMillis() - loc.time > FRESH_MS) return null
        return loc
    }

    /**
     * Запуск GPS-подписки (только обновление lastLocation, отправка в pollLoop)
     */
    private fun startGpsUpdates() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) 
            != PackageManager.PERMISSION_GRANTED) {
            AppLog.e("gps", "no permission")
            return
        }
        
        try {
            locationManager?.removeUpdates(locationListener)
            
            // Подписываемся на оба провайдера с минимальным интервалом
            // Реальная частота отправки контролируется в pollLoop через gpsIntervalSec
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 
                    5000L, // Минимальный интервал обновления от системы (5 сек)
                    0f, 
                    locationListener, 
                    Looper.getMainLooper()
                )
            }
            
            if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 
                    5000L, 
                    0f, 
                    locationListener, 
                    Looper.getMainLooper()
                )
            }
            
            AppLog.i("gps", "updates started")
        } catch (e: SecurityException) {
            AppLog.e("gps", e.message ?: "security exception")
        }
    }

    private fun saveLastLocation(loc: Location) {
        getSharedPreferences("TaxiPrefs", MODE_PRIVATE).edit()
            .putFloat("last_lat", loc.latitude.toFloat())
            .putFloat("last_lng", loc.longitude.toFloat())
            .apply()
    }

    private fun incPointsCounter() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        prefs.edit()
            .putInt("points_sent", prefs.getInt("points_sent", 0) + 1)
            .apply()
    }

    private fun startForegroundCompat() {
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        )
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): NotificationCompat.Builder {
        val statusText = when (mode) {
            "online" -> "🟢 Онлайн | Опрос: ${pollIntervalSec}с"
            "offline" -> "🟡 Офлайн"
            else -> "🔵 $mode"
        }
        
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Такси Шаран")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setSilent(true)
    }

    override fun onDestroy() {
        scope.cancel()
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {}
        soundPlayer.stopAll()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
