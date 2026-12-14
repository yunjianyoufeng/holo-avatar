package com.holo.avatar

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.net.UnknownHostException
import java.io.InterruptedIOException
import javax.net.ssl.SSLException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Only the configured city or its coordinates leave the device.
class WeatherClient {
    private val worker = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder().callTimeout(9, TimeUnit.SECONDS).build()
    private var lastCity = ""
    private var coords = 0.0 to 0.0

    private var station: String? = null
    private class Failure(val reason: String) : Exception(reason)

    private fun fetch(url: String): Pair<String, Long> =
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw Failure("HTTP " + response.code)
            val now = response.headers.getDate("Date")?.time ?: System.currentTimeMillis()
            requireNotNull(response.body).string() to now / 1000L
        }

    private fun reading(temp: Double, time: Long, now: Long): JSONObject {
        require(temp in -90.0..65.0)
        if (now - time !in -900L..7199L) throw Failure("时间异常")
        return JSONObject().put("temperature",temp).put("time",time).put("serverTime",now)
    }

    private fun meteo(city: String): JSONObject {
        val (lat, lon) = locate(city)
        val (body, now) = fetch("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,weather_code&timeformat=unixtime")
        val data = JSONObject(body).getJSONObject("current")
        return reading(data.getDouble("temperature_2m"), data.getLong("time"), now)
            .put("code", data.optInt("weather_code", -1)).put("source", "Open-Meteo")
    }

    private fun jinan(): JSONObject {
        val base = "https://www.nmc.cn/rest/"
        val id = station ?: run {
            val rows = JSONArray(fetch(base + "province/ASD").first)
            val row = (0 until rows.length()).map { rows.getJSONObject(it) }
                .first { it.optString("city").removeSuffix("市") == "济南" }
            row.getString("code").also { station = it }
        }
        val url = (base + "weather").toHttpUrl().newBuilder().addQueryParameter("stationid", id).build()
        val (body, now) = fetch(url.toString())
        val real = JSONObject(body).getJSONObject("data").getJSONObject("real")
        require(real.getJSONObject("station").getString("city").removeSuffix("市") == "济南")
        val weather = real.getJSONObject("weather")
        val time = LocalDateTime.parse(real.getString("publish_time").take(16),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", java.util.Locale.ROOT))
            .toEpochSecond(ZoneOffset.ofHours(8))
        val info = weather.optString("info").takeIf { it.matches(Regex("[一-龥]{1,10}")) } ?: "实况"
        return reading(weather.getDouble("temperature"), time, now)
            .put("summary", info).put("source","中央气象台")
    }

    private fun reason(e: Exception): String = when (e) {
        is Failure -> e.reason
        is UnknownHostException -> "域名解析失败"
        is InterruptedIOException -> "请求超时"
        is SSLException -> "证书或时间异常"
        is java.io.IOException -> "连接失败"
        is NoSuchElementException -> "城市未找到"
        else -> "数据异常"
    }

    private fun locate(city: String): Pair<Double, Double> {
        if (city == lastCity) return coords
        val name = city.removeSuffix("市")
        coords = if (name == "济南") 36.6512 to 117.1201 else {
            val url = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl()
                .newBuilder().addQueryParameter("name", name)
                .addQueryParameter("countryCode", "CN")
                .addQueryParameter("language", "zh").build()
            val rows = JSONObject(fetch(url.toString()).first).getJSONArray("results")
            val row = (0 until rows.length()).map { rows.getJSONObject(it) }
                .first { it.getString("name").removeSuffix("市") == name }
            row.getDouble("latitude") to row.getDouble("longitude")
        }
        lastCity = city
        return coords
    }

    @Synchronized fun refresh(city: String, deliver: (JSONObject) -> Unit) {
        if (worker.isShutdown) return
        worker.execute {
            val result = try {
                meteo(city)
            } catch (first: Exception) {
                val error = JSONObject().put("failed",true).put("reason",reason(first))
                if (city.removeSuffix("市") != "济南" || worker.isShutdown) error else try {
                    jinan()
                } catch (second: Exception) {
                    station = null
                    error.put("backupReason",reason(second))
                }
            }
            if (!worker.isShutdown) deliver(result.put("type","weather").put("city",city))
        }
    }

    @Synchronized fun close() {
        worker.shutdownNow()
        http.dispatcher.cancelAll()
    }
}
