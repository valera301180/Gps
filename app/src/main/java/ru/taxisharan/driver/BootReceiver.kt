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
            val p = context.getSharedPreferences("TaxiPrefs", Context.MODE_PRIVATE)
            if (!p.getBoolean("is_active", false)) return
            val id = p.getString("driver_id", "") ?: ""
            if (id.isBlank()) return
            if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
            val si = Intent(context, GpsTrackingService::class.java).apply {
                action = GpsTrackingService.ACTION_START
                putExtra("driver_id", id); putExtra("token", p.getString("token", "") ?: "")
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(si) else context.startService(si)
            AppLog.i("boot", "service restarted")
        } catch (e: Exception) { AppLog.e("boot", e.message ?: "") }
    }
}
