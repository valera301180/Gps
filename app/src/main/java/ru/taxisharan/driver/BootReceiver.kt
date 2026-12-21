package ru.taxisharan.driver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ok = intent.action == Intent.ACTION_BOOT_COMPLETED ||
                intent.action == "android.intent.action.QUICKBOOT_POWERON" ||
                intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!ok) return
        try {
            val prefs = context.getSharedPreferences("TaxiPrefs", Context.MODE_PRIVATE)
            val wasActive = prefs.getBoolean("is_active", false)
            val driverId = prefs.getString("driver_id", "")
            if (!wasActive || driverId.isNullOrBlank()) return
            if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
            val si = Intent(context, GpsTrackingService::class.java).apply {
                action = GpsTrackingService.ACTION_START
                putExtra("driver_id", driverId)
                putExtra("token", prefs.getString("token", "") ?: "")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(si) else context.startService(si)
        } catch (e: Exception) {
            // Android 12+ может запретить старт из фона — сервис поднимется при открытии приложения
            AppLog.e("boot", "start: ${e.message}")
        }
    }
}
