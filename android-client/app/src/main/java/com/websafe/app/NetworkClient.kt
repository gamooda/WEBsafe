package com.websafe.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ServerCommand(
    val ready: Boolean,
    val desiredRecording: Boolean,
    val quality: String,
    val segmentMinutes: Int
)

class NetworkClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val previewClient = client.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    @Volatile
    var baseUrl: String = ""

    @Volatile
    var token: String = ""

    fun pair(ip: String, port: Int, accessToken: String, deviceName: String): Boolean {
        baseUrl = "http://$ip:$port"
        token = accessToken
        val payload = JSONObject().put("token", token).put("device_name", deviceName).toString()
        val request = Request.Builder().url("$baseUrl/api/pair")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    fun heartbeat(battery: Int, temperature: Float, freeBytes: Long, quality: String, recording: Boolean): ServerCommand? {
        val payload = JSONObject().put("token", token).put("battery", battery).put("temperature", temperature)
            .put("free_bytes", freeBytes).put("quality", quality).put("recording", recording).toString()
        val request = Request.Builder().url("$baseUrl/api/heartbeat")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string().orEmpty())
                ServerCommand(json.optBoolean("ready"), json.optBoolean("desired_recording"),
                    json.optString("quality", "480p"), json.optInt("segment_minutes", 5))
            }
        }.getOrNull()
    }

    fun setRecording(enabled: Boolean): Boolean {
        val payload = JSONObject().put("token", token).put("recording", enabled).toString()
        val request = Request.Builder().url("$baseUrl/api/recording")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    fun setQuality(quality: String): Boolean {
        val payload = JSONObject().put("token", token).put("quality", quality).toString()
        val request = Request.Builder().url("$baseUrl/api/quality")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    fun sendPreview(jpeg: ByteArray): Boolean {
        if (baseUrl.isBlank() || token.isBlank() || jpeg.isEmpty()) return false
        val request = Request.Builder()
            .url("$baseUrl/api/preview?token=$token")
            .post(jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        return runCatching { previewClient.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    fun upload(file: File): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val sha = file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        val name = URLEncoder.encode(file.name, "UTF-8")
        val url = "$baseUrl/api/upload?token=$token&name=$name&sha256=$sha&size=" + file.length()
        val request = Request.Builder().url(url).post(file.asRequestBody("video/mp4".toMediaType())).build()
        return runCatching { client.newCall(request).execute().use { it.code == 200 } }.getOrDefault(false)
    }
}
