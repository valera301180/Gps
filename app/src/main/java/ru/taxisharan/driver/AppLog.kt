package ru.taxisharan.driver

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {
    private const val MAX = 50
    private val buf = ArrayDeque<String>()
    private fun ts() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
    private fun trim() { while (buf.size > MAX) buf.removeFirst() }

    @Synchronized fun e(tag: String, msg: String) {
        Log.e("TaxiSharan", "$tag: $msg"); buf.addLast("[${ts()}] ❌ $tag: $msg"); trim()
    }
    @Synchronized fun i(tag: String, msg: String) {
        Log.i("TaxiSharan", "$tag: $msg"); buf.addLast("[${ts()}] ✅ $tag: $msg"); trim()
    }
    @Synchronized fun peek(): List<String> = buf.toList()
    @Synchronized fun clear() { buf.clear() }

    suspend fun flush(driverId: String, token: String) {
        val lines = peek(); if (lines.isEmpty()) return
        val j = JSONObject().put("driver_id", driverId).put("token", token).put("lines", JSONArray(lines))
        val r = ApiClient.post("app_log.php", j)
        if (r.code == 200) clear()
    }
}
