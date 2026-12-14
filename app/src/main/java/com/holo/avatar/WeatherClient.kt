package com.holo.avatar

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Only the configured city or its coordinates leave the device.
class WeatherClient {
    private val worker = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder().callTimeout(9, TimeUnit.SECONDS).build()
    private var lastCity = ""
    private var coords = 0.0 to 0.0

    private fun get(url: String): JSONObject =
        http.newCall(Request.Builder().url(url).build()).execute().use {
            check(it.isSuccessful)
            JSONObject(requireNotNull(it.body).string())
        }

    private fun locate(city: String): Pair<Double, Double> {
        if (city == lastCity) return coords
        val name = city.removeSuffix("市")
        coords = if (name == "济南") 36.6512 to 117.1201 else {
            val url = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl()
                .newBuilder().addQueryParameter("name", name)
                .addQueryParameter("countryCode", "CN")
                .addQueryParameter("language", "zh").build()
            val rows = get(url.toString()).getJSONArray("results")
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
            val result = JSONObject().put("type","weather").put("city",city)
            try {
                val (lat, lon) = locate(city)
                val data = get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,weather_code&timeformat=unixtime").getJSONObject("current")
                result.put("temperature", data.getDouble("temperature_2m"))
                    .put("code", data.getInt("weather_code")).put("time", data.getLong("time"))
            } catch (_: Exception) {
                result.put("failed", true)
            }
            deliver(result)
        }
    }

    @Synchronized fun close() {
        worker.shutdownNow()
        http.dispatcher.cancelAll()
    }
}
