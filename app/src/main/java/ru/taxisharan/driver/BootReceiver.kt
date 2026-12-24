package ru.taxisharan.driver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * BootReceiver — Редакция 2 (2026-12-24).
 *
 * НОВОЕ: действие WATCHDOG от системного будильника AlarmManager.
 *   Каждые 5 минут будильник будит приёмник даже при полностью мёртвом
 *   приложении; приёмник переставляет будильник на следующие 5 минут
 *   (цепочка) и поднимает сервис, если isRunning == false.
 *   Если Android 12+ запретил старт фоновой службы — ловим исключение
 *   и ставим повторную попытку через 60 секунд.
 *
 * Манифест не меняем: intent явный (компонент объявлен), фильтры не нужны.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        val isWatchdog = action == GpsTrackingService.WATCHDOG_ACTION
        if (!isBoot && !isWatchdog) return

        // Цепочка будильника: после ребута следующий через минуту,
        // в штатном режиме — через 5 минут.
        GpsTrackingService.scheduleWatchdog(context, if (isWatchdog) 5 * 60 * 1000L else 60 * 1000L)

        try {
            val p = context.getSharedPreferences("TaxiPrefs", Context.MODE_PRIVATE)
            if (!p.getBoolean("is_active", false)) return
            val id = p.getString("driver_id", "") ?: ""
            if (id.isBlank()) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
            if (isWatchdog && GpsTrackingService.isRunning) return // жив — не трогаем

            val si = Intent(context, GpsTrackingService::class.java).apply {
                action = GpsTrackingService.ACTION_START
                putExtra("driver_id", id)
                putExtra("token", p.getString("token", "") ?: "")
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(si) else context.startService(si)
            AppLog.i(if (isWatchdog) "watchdog" else "boot", "service (re)started")
        } catch (e: Exception) {
            AppLog.e("boot", e.message ?: "")
            // Android 12+ может запретить старт FGS из фона: повтор через 60 сек
            GpsTrackingService.scheduleWatchdog(context, 60 * 1000L)
        }
    }
}
