package ru.taxisharan.driver

import android.Manifest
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
import androidx.lifecycle.lifecycleScope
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
    private var testPlayer: SoundPlayer? = null
    private var bgAsked = false; private var fineAsked = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiTick = object : Runnable { override fun run() { updateUI(); uiHandler.postDelayed(this, 5000) } }

    private fun prefs() = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
    private fun fineGranted() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun bgGranted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun notifGranted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        layoutRegistration = findViewById(R.id.layoutRegistration)
        layoutTracking = findViewById(R.id.layoutTracking)
        layoutSetup = findViewById(R.id.layoutSetup)
        layoutTest = findViewById(R.id.layoutTest)
        etPhone = findViewById(R.id.etPhone); btnRegister = findViewById(R.id.btnRegister)
        tvRegisterStatus = findViewById(R.id.tvRegisterStatus)
        tvStatus = findViewById(R.id.tvStatus); tvDriverId = findViewById(R.id.tvDriverId)
        tvPoints = findViewById(R.id.tvPoints); tvLastGps = findViewById(R.id.tvLastGps)
        tvLog = findViewById(R.id.tvLog); tvTestResult = findViewById(R.id.tvTestResult)
        btnLocation = findViewById(R.id.btnLocation); btnNotifications = findViewById(R.id.btnNotifications)
        btnBattery = findViewById(R.id.btnBattery); btnUpdate = findViewById(R.id.btnUpdate)
        btnSos = findViewById(R.id.btnSos)
        btnSos.setOnClickListener { sos(false) }
        btnLocation.setOnClickListener { askFine() }
        btnNotifications.setOnClickListener { askNotif() }
        btnBattery.setOnClickListener { askBattery() }
        btnUpdate.setOnClickListener { checkUpdate(true) }
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        tvDriverId.setOnLongClickListener {
            layoutTest.visibility = if (layoutTest.visibility == View.VISIBLE) View.GONE else View.VISIBLE; true
        }
        findViewById<Button>(R.id.btnTest1).setOnClickListener { testSound(1) }
        findViewById<Button>(R.id.btnTest2).setOnClickListener { testSound(2) }
        findViewById<Button>(R.id.btnTest3).setOnClickListener { testSound(3) }
        findViewById<Button>(R.id.btnTest4).setOnClickListener { testSound(4) }
        findViewById<Button>(R.id.btnTest5).setOnClickListener { testSound(5) }
        findViewById<Button>(R.id.btnTestStop).setOnClickListener { testPlayer?.stopAll(); testResult("⏹ остановлено") }
        findViewById<Button>(R.id.btnTestGps).setOnClickListener { testGps() }
        findViewById<Button>(R.id.btnTestPoint).setOnClickListener { testPoint() }
        findViewById<Button>(R.id.btnTestSos).setOnClickListener { sos(true) }
        btnRegister.setOnClickListener {
            val phone = etPhone.text.toString().trim()
            if (phone.length < 10) { tvRegisterStatus.text = "❌ Введите корректный номер"; return@setOnClickListener }
            register(phone)
        }
        if (prefs().getString("driver_id", null).isNullOrBlank()) showRegistration() else showMain()
    }

    override fun onResume() {
        super.onResume()
        if (!prefs().getString("driver_id", null).isNullOrBlank()) showMain()
        refreshPermButtons(); uiHandler.post(uiTick); checkUpdate(false)
    }
    override fun onPause() { uiHandler.removeCallbacks(uiTick); super.onPause() }

    private fun showRegistration() {
        layoutRegistration.visibility = View.VISIBLE; layoutTracking.visibility = View.GONE
        layoutSetup.visibility = View.GONE; layoutTest.visibility = View.GONE
    }
    private fun showMain() {
        layoutRegistration.visibility = View.GONE; layoutTracking.visibility = View.VISIBLE
        layoutSetup.visibility = View.VISIBLE; updateUI()
        if (fineGranted()) { if (!GpsTrackingService.isRunning) startService() }
        else AppLog.i("ui", "Нажми «Включить геолокацию»")
    }

    private fun startService() {
        val p = prefs()
        val i = Intent(this, GpsTrackingService::class.java).apply {
            action = GpsTrackingService.ACTION_START
            putExtra("driver_id", p.getString("driver_id", "") ?: "")
            putExtra("token", p.getString("token", "") ?: "")
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        AppLog.i("ui", "Сервис запущен")
    }

    private fun register(phone: String) {
        tvRegisterStatus.text = "⏳ Регистрация..."; btnRegister.isEnabled = false
        lifecycleScope.launch {
            val r = ApiClient.post("register_driver.php", JSONObject().put("phone", phone).put("device", Build.MODEL))
            if (r.code == 200 && r.body != null) {
                try {
                    val j = JSONObject(r.body)
                    if (j.optString("status") == "ok") {
                        prefs().edit().putString("driver_id", j.optString("driver_id"))
                            .putString("token", j.optString("token")).putBoolean("is_active", true).apply()
                        AppLog.i("reg", "Registered: " + j.optString("driver_id"))
                        showMain()
                    } else { tvRegisterStatus.text = "❌ " + j.optString("message"); btnRegister.isEnabled = true }
                } catch (e: Exception) { tvRegisterStatus.text = "❌ не JSON"; btnRegister.isEnabled = true }
            } else { tvRegisterStatus.text = "❌ Сеть: " + (r.err ?: ("HTTP " + r.code)); btnRegister.isEnabled = true }
        }
    }

    private fun sos(zeros: Boolean) {
        val p = prefs()
        val la = if (zeros) 0.0 else p.getFloat("last_lat", 0f).toDouble()
        val ln = if (zeros) 0.0 else p.getFloat("last_lng", 0f).toDouble()
        lifecycleScope.launch {
            val j = JSONObject().put("driver_id", p.getString("driver_id", "") ?: "")
                .put("token", p.getString("token", "") ?: "").put("lat", la).put("lng", ln)
            val r = ApiClient.post("sos.php", j)
            Toast.makeText(this@MainActivity, if (r.code == 200) "🚨 SOS отправлен" else "SOS не отправлен: " + (r.err ?: ("HTTP " + r.code)), Toast.LENGTH_LONG).show()
        }
    }

    private fun checkUpdate(loud: Boolean) {
        lifecycleScope.launch {
            val r = ApiClient.get("version.json")
            if (r.code == 200 && r.body != null) {
                try {
                    val j = JSONObject(r.body)
                    if (j.optInt("version_code") > BuildConfig.VERSION_CODE) {
                        startActivity(Intent(this@MainActivity, UpdateActivity::class.java))
                    } else if (loud) Toast.makeText(this@MainActivity, "Обновлений нет", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { AppLog.e("ota", e.message ?: "") }
            } else if (loud) Toast.makeText(this@MainActivity, "version.json недоступен", Toast.LENGTH_SHORT).show()
        }
    }

    private fun askFine() {
        if (fineGranted()) { maybeAskBackground(); return }
        if (fineAsked) { openSettings(); return }
        fineAsked = true
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 100)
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
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            catch (e: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }
    private fun openSettings() { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }

    private fun refreshPermButtons() {
        btnLocation.text = if (fineGranted() && bgGranted()) "✅ Геолокация (всегда)" else if (fineGranted()) "✅ Геолокация — нажми для «Всегда»" else "❌ Включить геолокацию"
        btnNotifications.text = if (notifGranted()) "✅ Уведомления" else "❌ Включить уведомления"
    }

    private fun updateUI() {
        val p = prefs()
        tvPoints.text = "📡 Отправлено точек: ${p.getInt("points_sent", 0)}"
        val la = p.getFloat("last_lat", 0f); val ln = p.getFloat("last_lng", 0f)
        tvLastGps.text = if (la != 0f && ln != 0f) "📍 %.5f, %.5f".format(la, ln) else "📍 Координаты: ожидаем..."
        tvStatus.text = if (GpsTrackingService.isRunning) "🟢 Сервис работает" else "🔴 Сервис остановлен"
        tvDriverId.text = "ID: ${p.getString("driver_id", "—")}\n🌐 ${ApiClient.BASE}"
        tvLog.text = AppLog.peek().take(20).joinToString("\n")
    }

    private fun testSound(n: Int) {
        if (testPlayer == null) testPlayer = SoundPlayer(this)
        testPlayer?.play(n, if (n == 3) 2 else 1, if (n == 1) 20 else 0, 5)
        testResult("▶ звук $n")
    }
    private fun testGps() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val sb = StringBuilder()
        for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(prov)
                sb.append(prov).append(": ")
                if (l == null) sb.append("нет точки\n")
                else sb.append("%.5f, %.5f возраст %d с\n".format(l.latitude, l.longitude, (System.currentTimeMillis() - l.time) / 1000))
            } catch (e: SecurityException) { sb.append(prov).append(": нет доступа\n") }
        }
        testResult(sb.toString())
    }
    private fun testPoint() {
        val p = prefs()
        val la = p.getFloat("last_lat", 0f).toDouble(); val ln = p.getFloat("last_lng", 0f).toDouble()
        if (la == 0.0 && ln == 0.0) { testResult("❌ ещё нет координат"); return }
        lifecycleScope.launch {
            val j = JSONObject().put("driver_id", p.getString("driver_id", "") ?: "").put("token", p.getString("token", "") ?: "")
                .put("lat", la).put("lng", ln).put("accuracy", 5.0).put("mode", "online")
            val r = ApiClient.post("update_gps.php", j)
            testResult(if (r.code == 200) "✅ точка отправлена" else "❌ " + (r.err ?: ("HTTP " + r.code)))
        }
    }
    private fun testResult(s: String) { tvTestResult.text = s }

        super.onRequestPermissionsResult(rc, perms, res)
        refreshPermButtons(); updateUI()
        if (rc == 100 && fineGranted()) { if (!GpsTrackingService.isRunning) startService(); maybeAskBackground() }
    }
}
