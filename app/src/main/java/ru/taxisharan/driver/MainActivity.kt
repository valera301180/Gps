package ru.taxisharan.driver

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var layoutRegistration: LinearLayout
    private lateinit var layoutTracking: LinearLayout
    private lateinit var layoutSetup: LinearLayout
    private lateinit var layoutTest: LinearLayout
    private lateinit var etPhone: EditText
    private lateinit var btnRegister: Button
    private lateinit var tvRegisterStatus: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDriverId: TextView
    private lateinit var tvPoints: TextView
    private lateinit var tvLastGps: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvTestResult: TextView
    private lateinit var btnSos: Button
    private lateinit var btnLocation: Button
    private lateinit var btnNotifications: Button
    private lateinit var btnBattery: Button
    private lateinit var btnUpdate: Button

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val uiHandler = Handler(Looper.getMainLooper())
    private var testPlayer: SoundPlayer? = null
    private var lastLog = ""
    private var bgAsked = false
    private var fineAsked = false
    private var lastUpdateCheck = 0L
    private var updateLaunching = false

    private val uiTick = object : Runnable {
        override fun run() {
            updateUI()
            maybeCheckUpdate()
            uiHandler.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        layoutRegistration = findViewById(R.id.layoutRegistration)
        layoutTracking = findViewById(R.id.layoutTracking)
        layoutSetup = findViewById(R.id.layoutSetup)
        layoutTest = findViewById(R.id.layoutTest)
        etPhone = findViewById(R.id.etPhone)
        btnRegister = findViewById(R.id.btnRegister)
        tvRegisterStatus = findViewById(R.id.tvRegisterStatus)
        tvStatus = findViewById(R.id.tvStatus)
        tvDriverId = findViewById(R.id.tvDriverId)
        tvPoints = findViewById(R.id.tvPoints)
        tvLastGps = findViewById(R.id.tvLastGps)
        tvLog = findViewById(R.id.tvLog)
        tvTestResult = findViewById(R.id.tvTestResult)
        btnSos = findViewById(R.id.btnSos)
        btnLocation = findViewById(R.id.btnLocation)
        btnNotifications = findViewById(R.id.btnNotifications)
        btnBattery = findViewById(R.id.btnBattery)
        btnUpdate = findViewById(R.id.btnUpdate)

        btnRegister.setOnClickListener {
            val phone = etPhone.text.toString().trim()
            if (phone.length < 10) { tvRegisterStatus.text = "❌ Введите корректный номер"; return@setOnClickListener }
            registerDriver(phone)
        }
        btnSos.setOnClickListener { sos(false) }
        btnLocation.setOnClickListener { askFine() }
        btnNotifications.setOnClickListener { askNotif() }
        btnBattery.setOnClickListener { askBattery() }
        btnUpdate.setOnClickListener { lastUpdateCheck = 0; maybeCheckUpdate() }
        findViewById<Button>(R.id.btnAllSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        // Тест-экран: долгий тап по ID
        tvDriverId.setOnLongClickListener {
            layoutTest.visibility = if (layoutTest.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            true
        }
        findViewById<Button>(R.id.btnTest1).setOnClickListener { testSound(1) }
        findViewById<Button>(R.id.btnTest2).setOnClickListener { testSound(2) }
        findViewById<Button>(R.id.btnTest3).setOnClickListener { testSound(3) }
        findViewById<Button>(R.id.btnTest4).setOnClickListener { testSound(4) }
        findViewById<Button>(R.id.btnTest5).setOnClickListener { testSound(5) }
        findViewById<Button>(R.id.btnTestStop).setOnClickListener { testPlayer?.stopAll(); testResult("⏹ звук остановлен") }
        findViewById<Button>(R.id.btnTestGps).setOnClickListener { testGps() }
        findViewById<Button>(R.id.btnTestPoint).setOnClickListener { testPoint() }
        findViewById<Button>(R.id.btnTestSos).setOnClickListener { sos(true) }

        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        if (prefs.getString("driver_id", null).isNullOrBlank()) showRegistration() else showMainScreen()
    }

    override fun onResume() {
        super.onResume()
        val id = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("driver_id", null)
        if (!id.isNullOrBlank()) showMainScreen()
        refreshPermButtons()
        uiHandler.post(uiTick)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(uiTick)
        super.onPause()
    }

    override fun onDestroy() {
        ui.cancel()
        testPlayer?.release()
        super.onDestroy()
    }

    private fun showRegistration() {
        layoutRegistration.visibility = View.VISIBLE
        layoutTracking.visibility = View.GONE
        layoutSetup.visibility = View.GONE
        layoutTest.visibility = View.GONE
    }

    private fun showMainScreen() {
        layoutRegistration.visibility = View.GONE
        layoutTracking.visibility = View.VISIBLE
        layoutSetup.visibility = View.VISIBLE
        updateUI()
        if (fineGranted()) {
            if (!GpsTrackingService.isRunning) startTrackingService()
        } else {
            addLogOnce("Нажми «Включить геолокацию» и разреши доступ")
        }
    }

    private fun startTrackingService() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        val intent = Intent(this, GpsTrackingService::class.java).apply {
            action = GpsTrackingService.ACTION_START
            putExtra("driver_id", prefs.getString("driver_id", "") ?: "")
            putExtra("token", prefs.getString("token", "") ?: "")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        addLogOnce("✅ Сервис запущен")
    }

    private fun registerDriver(phone: String) {
        tvRegisterStatus.text = "⏳ Регистрация..."
        btnRegister.isEnabled = false
        ui.launch {
            val res = ApiClient.register(phone)
            if (res.isSuccess) {
                val reg = res.getOrThrow()
                getSharedPreferences("TaxiPrefs", MODE_PRIVATE).edit()
                    .putString("driver_id", reg.driverId)
                    .putString("token", reg.token)
                    .putBoolean("is_active", true).apply()
                addLogOnce("🌐Registered: ${reg.driverId}")
                showMainScreen()
            } else {
                tvRegisterStatus.text = "❌ " + (res.exceptionOrNull()?.message ?: "ошибка")
            }
            btnRegister.isEnabled = true
        }
    }

    private fun sos(zeros: Boolean) {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        val id = prefs.getString("driver_id", "") ?: ""
        val token = prefs.getString("token", "") ?: ""
        val lat = if (zeros) 0.0 else prefs.getFloat("last_lat", 0f).toDouble()
        val lng = if (zeros) 0.0 else prefs.getFloat("last_lng", 0f).toDouble()
        ui.launch {
            val res = ApiClient.sos(id, token, lat, lng)
            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "🚨 SOS отправлен админу", Toast.LENGTH_LONG).show()
                if (zeros) testResult("🚨 SOS(0,0) отправлен")
            } else {
                Toast.makeText(this@MainActivity, "❌ SOS не отправлен: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                if (zeros) testResult("❌ SOS: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    private fun maybeCheckUpdate() {
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheck < 3_600_000 || updateLaunching) return
        lastUpdateCheck = now
        updateLaunching = true
        ui.launch {
            val v = ApiClient.checkVersion().getOrNull()
            if (v != null && v.code > BuildConfig.VERSION_CODE) {
                addLogOnce("🔄 Доступно обновление ${v.name}")
                startActivity(Intent(this@MainActivity, UpdateActivity::class.java)
                    .putExtra("apk_url", v.apkUrl).putExtra("notes", v.notes))
            }
            updateLaunching = false
        }
    }

    private fun updateUI() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        tvPoints.text = "📡 Отправлено точек: ${prefs.getInt("points_sent", 0)}"
        val la = prefs.getFloat("last_lat", 0f); val ln = prefs.getFloat("last_lng", 0f)
        tvLastGps.text = if (la != 0f && ln != 0f) "📍 %.5f, %.5f".format(la, ln) else "📍 Координаты: ожидаем..."
        tvStatus.text = if (GpsTrackingService.isRunning) "🟢 Сервис работает" else "🔴 Сервис остановлен"
        tvDriverId.text = "ID: ${prefs.getString("driver_id", "—")}\n🌐 ${ApiClient.BASE}"
        val log = AppLog.lines().takeLast(20).joinToString("\n")
        if (log.isNotEmpty()) tvLog.text = log
    }

    private fun addLogOnce(m: String) {
        if (m == lastLog) return
        lastLog = m
        val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        tvLog.text = "[$t] $m\n" + tvLog.text.toString().take(500)
    }

    /* ── Разрешения ── */
    private fun fineGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun bgGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun notifGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun askFine() {
        if (fineGranted()) { maybeAskBackground(); return }
        if (fineAsked) { openAppSettings(); return }
        fineAsked = true
        ActivityCompat.requestPermissions(this,
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 100)
    }

    private fun maybeAskBackground() {
        if (bgGranted() || bgAsked) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            bgAsked = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 102)
        }
    }

    private fun askNotif() {
        if (notifGranted()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
    }

    private fun askBattery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                AppLog.e("battery", e.message ?: "err")
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun refreshPermButtons() {
        btnLocation.text = if (fineGranted() && bgGranted()) "✅ Геолокация (всегда)"
            else if (fineGranted()) "✅ Геолокация (при открытии) — нажми для «Всегда»"
            else "❌ Включить геолокацию"
        btnNotifications.text = if (notifGranted()) "✅ Уведомления" else "❌ Включить уведомления"
        btnBattery.text = "⚙️ Батарея (не ограничивать)"
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        refreshPermButtons()
        updateUI()
        if (rc == 100) {
            if (fineGranted()) {
                addLogOnce("✅ Геолокация разрешена")
                if (!GpsTrackingService.isRunning) startTrackingService()
                maybeAskBackground()
            } else addLogOnce("❌ Геолокация отклонена — открой настройки")
        }
        if (rc == 102) {
            if (bgGranted()) addLogOnce("✅ Фоновая геолокация разрешена")
            else addLogOnce("⚠️ Фоновая: выбери «Разрешить всегда» в настройках")
        }
    }

    /* ── Тесты ── */
    private fun testResult(s: String) { tvTestResult.text = s + "\n" + tvTestResult.text.toString().take(400) }

    private fun testSound(id: Int) {
        if (testPlayer == null) testPlayer = SoundPlayer(this)
        val ttl = if (id == 1) 10 else 0
        testPlayer?.play(ApiClient.Command("test$id-${System.currentTimeMillis()}", id, ttl, if (id == 3) 2 else 1), 5)
        testResult("🔊 звук $id")
    }

    private fun testGps() {
        if (!fineGranted()) { testResult("❌ нет разрешения на геолокацию"); return }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val sb = StringBuilder()
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                val loc = lm.getLastKnownLocation(p)
                if (loc == null) sb.append("$p: нет точки\n")
                else sb.append("$p: %.5f, %.5f, возраст %d с\n".format(loc.latitude, loc.longitude, (System.currentTimeMillis() - loc.time) / 1000))
            } catch (e: SecurityException) {
                sb.append("$p: нет доступа\n")
            }
        }
        testResult(sb.toString())
    }

    private fun testPoint() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        val la = prefs.getFloat("last_lat", 0f).toDouble()
        val ln = prefs.getFloat("last_lng", 0f).toDouble()
        if (la == 0.0 && ln == 0.0) { testResult("❌ ещё нет координат"); return }
        ui.launch {
            val point = JSONObject().put("lat", la).put("lng", ln).put("accuracy", 5.0).put("mode", "online")
                .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).format(Date()))
            val res = ApiClient.sendPoint(prefs.getString("driver_id", "") ?: "", prefs.getString("token", "") ?: "", point)
            testResult(if (res.isSuccess) "📡 точка отправлена" else "❌ ${res.exceptionOrNull()?.message}")
        }
    }
}
