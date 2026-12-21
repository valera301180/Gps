package ru.taxisharan.driver

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class UpdateActivity : AppCompatActivity() {

    private var downloadId: Long = -1
    private lateinit var tv: TextView
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var receiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tv = TextView(this).apply { textSize = 18f; setPadding(40, 60, 40, 0); text = "⏳ Проверяем обновление…" }
        setContentView(tv)

        if (!canInstall()) {
            Toast.makeText(this, "Разрешите установку из неизвестных источников", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            finish(); return
        }

        ui.launch {
            val url = intent.getStringExtra("apk_url")
                ?: ApiClient.checkVersion().getOrNull()?.apkUrl
                ?: (ApiClient.BASE + "taxi.apk")
            downloadAndInstall(url)
        }
    }

    private fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    private fun downloadAndInstall(url: String) {
        tv.text = "⏳ Скачиваем обновление…"
        // старый файл мешал бы DownloadManager — убираем
        try { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "taxi-tracker.apk").delete() }
        catch (e: Exception) { AppLog.e("update", "del old: ${e.message}") }

        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) ?: -1
                if (id != downloadId) return
                if (isSuccess(id)) installApk()
                else { tv.text = "❌ Ошибка загрузки"; Toast.makeText(ctx, "Не удалось скачать", Toast.LENGTH_LONG).show() }
                try { ctx?.unregisterReceiver(this) } catch (e: Exception) { AppLog.e("update", "unreg: ${e.message}") }
            }
        }
        // приёмник ДО enqueue (грабли 12.9)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))

        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("Такси Трекер").setDescription("Загрузка обновления...")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "taxi-tracker.apk")
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            downloadId = dm.enqueue(request)
        } catch (e: Exception) {
            AppLog.e("update", "enqueue: ${e.message}")
            tv.text = "❌ Не удалось начать загрузку: ${e.message}"
        }
    }

    private fun isSuccess(id: Long): Boolean {
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val c = dm.query(DownloadManager.Query().setFilterById(id))
        return c.use { q ->
            if (q.moveToFirst()) q.getInt(q.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
            else false
        }
    }

    private fun installApk() {
        val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "taxi-tracker.apk")
        if (!f.exists()) { tv.text = "❌ Файл не найден"; return }
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            FileProvider.getUriForFile(this, packageName + ".fileprovider", f) else Uri.fromFile(f)
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            finish()
        } catch (e: Exception) {
            AppLog.e("update", "install: ${e.message}")
            tv.text = "❌ Не удалось установить: ${e.message}"
        }
    }

    override fun onDestroy() {
        ui.cancel()
        try { receiver?.let { unregisterReceiver(it) } } catch (e: Exception) { AppLog.e("update", "unreg destroy: ${e.message}") }
        super.onDestroy()
    }
}
