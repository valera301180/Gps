package ru.taxisharan.driver

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class GpsBuffer(ctx: Context) {
    private val f = File(ctx.filesDir, "gps_buffer.json")

    @Synchronized fun read(): JSONArray =
        try { if (f.exists()) JSONArray(f.readText()) else JSONArray() } catch (e: Exception) { JSONArray() }

    @Synchronized fun add(p: JSONObject) {
        val a = read(); a.put(p); while (a.length() > 500) a.remove(0); write(a)
    }
    @Synchronized fun clear() { try { f.delete() } catch (e: Exception) { AppLog.e("buffer", e.message ?: "") } }
    @Synchronized fun size(): Int = read().length()
    private fun write(a: JSONArray) { try { f.writeText(a.toString()) } catch (e: Exception) { AppLog.e("buffer", e.message ?: "") } }
}
