package ru.taxisharan.driver

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var layoutRegistration: LinearLayout
    private lateinit var layoutTracking: LinearLayout
    private lateinit var layoutSetup: LinearLayout
    private lateinit var etPhone: EditText
    private lateinit var btnRegister: Button
    private lateinit var tvRegisterStatus: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDriverId: TextView
    private lateinit var tvPoints: TextView
    private lateinit var tvLastGps: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnSos: Button

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private val BASE_URL = GpsTrackingService.BASE_URL
    private var pendingPerms = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        layoutRegistration = findViewById(R.id.layoutRegistration)
        layoutTracking = findViewById(R.id.layoutTracking)
        layoutSetup = findViewById(R.id.layoutSetup)
        etPhone = findViewById(R.id.etPhone)
        btnRegister = findViewById(R.id.btnRegister)
        tvRegisterStatus = findViewById(R.id.tvRegisterStatus)
        tvStatus = findViewById(R.id.tvStatus)
        tvDriverId = findViewById(R.id.tvDriverId)
        tvPoints = findViewById(R.id.tvPoints)
        tvLastGps = findViewById(R.id.tvLastGps)
        tvLog = findViewById(R.id.tvLog)

        btnSos = Button(this).apply { text = "🚨 SOS"; setOnClickListener { sos() } }
        layoutSetup.addView(btnSos)

        findViewById<Button>(R.id.btnLocation).setOnClickListener { requestLocationPerms() }
        findViewById<Button>(R.id.btnNotifications).setOnClickListener { requestNotif() }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { requestBattery() }
        findViewById<Button>(R.id.btnAllSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        val driverId = prefs.getString("driver_id", null)
        if (driverId.isNullOrBlank()) showRegistration() else showMainScreen(driverId)
        btnRegister.setOnClickListener {
            val phone = etPhone.text.toString().trim()
            if (phone.length < 10) { tvRegisterStatus.text = "❌ Введите корректный номер"; return@setOnClickListener }
            registerDriver(phone)
        }
    }

    override fun onResume() {
        super.onResume()
        val id = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("driver_id", null)
        if (!id.isNullOrBlank()) showMainScreen(id)
    }

    private fun showRegistration() {
        layoutRegistration.visibility = View.VISIBLE
        layoutTracking.visibility = View.GONE
        layoutSetup.visibility = View.GONE
    }

    private fun showMainScreen(driverId: String) {
        layoutRegistration.visibility = View.GONE
        layoutTracking.visibility = View.VISIBLE
        layoutSetup.visibility = View.VISIBLE
        tvDriverId.text = "ID: $driverId"
        updateUI()
        if (allPermissionsGranted()) {
            if (!GpsTrackingService.isRunning) startService(driverId)
        } else {
            addLog("⚠️ Не все разрешения выданы")
            requestLocationPerms()
        }
    }

    private fun startService(driverId: String) {
        val token = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("token", "") ?: ""
        val intent = Intent(this, GpsTrackingService::class.java).apply {
            action = GpsTrackingService.ACTION_START
            putExtra("driver_id", driverId); putExtra("token", token)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        addLog("✅ Сервис запущен")
    }

    private fun sos() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        val id = prefs.getString("driver_id", "") ?: ""
        val json = JSONObject().put("driver_id", id)
        val req = Request.Builder().url(BASE_URL + "api_sos.php")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        client.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(c: okhttp3.Call, e: java.io.IOException) { runOnUiThread { Toast.makeText(this@MainActivity, "SOS не отправлен: сеть", Toast.LENGTH_LONG).show() } }
            override fun onResponse(c: okhttp3.Call, r: okhttp3.Response) { runOnUiThread { Toast.makeText(this@MainActivity, "🚨 SOS отправлен админу", Toast.LENGTH_LONG).show() } }
        })
    }

    private fun updateUI() {
        val prefs = getSharedPreferences("TaxiPrefs", MODE_PRIVATE)
        tvPoints.text = "📡 Отправлено точек: ${prefs.getInt("points_sent", 0)}"
        val la = prefs.getFloat("last_lat", 0f); val ln = prefs.getFloat("last_lng", 0f)
        tvLastGps.text = if (la != 0f && ln != 0f) "📍 %.5f, %.5f".format(la, ln) else "📍 Координаты: ожидаем..."
        tvStatus.text = if (GpsTrackingService.isRunning) "🟢 Сервис работает" else "🔴 Сервис остановлен"
    }

    private fun allPermissionsGranted(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bg = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        val notif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return fine && bg && notif
    }

    private fun requestLocationPerms() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) perms.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
    }

    private fun requestNotif() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
    }

    private fun requestBattery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun registerDriver(phone: String) {
        tvRegisterStatus.text = "⏳ Регистрация..."
        btnRegister.isEnabled = false
        val json = JSONObject().put("phone", phone).toString()
        val req = Request.Builder().url(BASE_URL + "register_driver.php")
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        client.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(c: okhttp3.Call, e: java.io.IOException) {
                runOnUiThread { tvRegisterStatus.text = "❌ Ошибка сети"; btnRegister.isEnabled = true }
            }
            override fun onResponse(c: okhttp3.Call, r: okhttp3.Response) {
                val s = r.body?.string()
                runOnUiThread {
                    try {
                        val j = JSONObject(s ?: "")
                        if (j.optString("status") == "ok") {
                            getSharedPreferences("TaxiPrefs", MODE_PRIVATE).edit()
                                .putString("driver_id", j.optString("driver_id"))
                                .putString("token", j.optString("token"))
                                .putBoolean("is_active", true).apply()
                            showMainScreen(j.optString("driver_id"))
                        } else { tvRegisterStatus.text = "❌ " + j.optString("message"); btnRegister.isEnabled = true }
                    } catch (e: Exception) { tvRegisterStatus.text = "❌ Ошибка ответа"; btnRegister.isEnabled = true }
                }
            }
        })
    }

    private fun addLog(m: String) {
        runOnUiThread {
            val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            tvLog.text = "[$t] $m\n" + tvLog.text.toString().take(500)
        }
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        updateUI()
        val id = getSharedPreferences("TaxiPrefs", MODE_PRIVATE).getString("driver_id", null)
        if (allPermissionsGranted() && !id.isNullOrBlank() && !GpsTrackingService.isRunning) startService(id)
    }
}
