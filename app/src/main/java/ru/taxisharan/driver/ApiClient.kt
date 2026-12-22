package ru.taxisharan.driver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object ApiClient {
    const val BASE = "http://xn----7sbyhcf3beb0k.xn--p1ai/"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    data class Res(val code: Int, val body: String?, val err: String?)

    suspend fun post(path: String, json: JSONObject): Res = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(BASE + path)
                .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { r -> Res(r.code, r.body?.string(), null) }
        } catch (e: Exception) { Res(0, null, e.javaClass.simpleName + ": " + (e.message ?: "")) }
    }

    suspend fun get(path: String): Res = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(BASE + path).get().build()
            client.newCall(req).execute().use { r -> Res(r.code, r.body?.string(), null) }
        } catch (e: Exception) { Res(0, null, e.javaClass.simpleName + ": " + (e.message ?: "")) }
    }
}
