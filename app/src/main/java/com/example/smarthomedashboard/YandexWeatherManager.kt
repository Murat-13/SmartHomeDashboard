package com.example.smarthomedashboard

import android.content.Context
import okhttp3.*
import org.json.JSONObject
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class YandexWeatherManager(private val context: Context) {
    // Один клиент на процесс: пул соединений и потоки не плодятся при каждом пересоздании экрана.
    private val client = sharedClient
    private val prefs = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)
    private var weatherKeys: WeatherKeyAccess? = null
    private fun keys() = weatherKeys ?: WeatherKeyAccess.create(context).also { weatherKeys = it }
    @Volatile private var requestGeneration = 0
    private var pendingRead: Job? = null
    private var activeCall: Call? = null

    fun cancelPendingRequests() {
        requestGeneration++
        pendingRead?.cancel()
        pendingRead = null
        activeCall?.cancel()
        activeCall = null
    }

    private fun matches(result: WeatherKeyAccess.Result): Boolean {
        val configuration = result.configuration ?: return false
        if (!WeatherKeyAccess.isCurrent(result)) return false
        return try {
            prefs.getBoolean("use_yandex_weather", false) == configuration.enabled &&
                prefs.getString("yandex_lat", null) == configuration.latitude &&
                prefs.getString("yandex_lon", null) == configuration.longitude
        } catch (_: ClassCastException) { false }
    }

    var currentTemp: String = "—"
    var currentState: String = "unknown"
    var humidity: String = "—"
    var pressure: String = "—"
    var windSpeed: String = "—"
    var windDir: String = "—"
    var lastUpdate: Long = 0
    var forecasts: List<ForecastDay> = emptyList()
    var hourlyForecasts: List<ForecastHour> = emptyList()

    data class ForecastDay(
        val date: String,
        val tempDay: String,
        val tempNight: String,
        val condition: String
    )

    data class ForecastHour(
        val hour: String,
        val temp: String,
        val condition: String
    )

    interface WeatherCallback {
        fun onWeatherUpdated()
        fun onError(error: String)
    }

    fun translateCondition(condition: String): String {
        return when (condition) {
            "clear" -> "Ясно"
            "partly-cloudy" -> "Малооблачно"
            "cloudy" -> "Облачно с прояснениями"
            "overcast" -> "Пасмурно"
            "drizzle" -> "Морось"
            "light-rain" -> "Небольшой дождь"
            "rain" -> "Дождь"
            "moderate-rain" -> "Умеренно сильный дождь"
            "heavy-rain" -> "Сильный дождь"
            "continuous-heavy-rain" -> "Длительный сильный дождь"
            "showers" -> "Ливень"
            "wet-snow" -> "Дождь со снегом"
            "light-snow" -> "Небольшой снег"
            "snow" -> "Снег"
            "snow-showers" -> "Снегопад"
            "hail" -> "Град"
            "thunderstorm" -> "Гроза"
            "thunderstorm-with-rain" -> "Дождь с грозой"
            "thunderstorm-with-hail" -> "Гроза с градом"
            else -> condition
        }
    }

    fun translateWindDir(dir: String): String {
        return when (dir) {
            "nw" -> "СЗ"
            "n" -> "С"
            "ne" -> "СВ"
            "e" -> "В"
            "se" -> "ЮВ"
            "s" -> "Ю"
            "sw" -> "ЮЗ"
            "w" -> "З"
            "c" -> "Штиль"
            else -> dir
        }
    }

    fun getWeatherIcon(condition: String): String {
        return when (condition) {
            "clear" -> "☀️"
            "partly-cloudy" -> "⛅"
            "cloudy", "overcast" -> "☁️"
            "drizzle", "light-rain" -> "🌦️"
            "rain", "moderate-rain", "heavy-rain", "continuous-heavy-rain" -> "🌧️"
            "showers" -> "🚿"
            "wet-snow", "light-snow" -> "🌨️"
            "snow", "snow-showers" -> "❄️"
            "hail" -> "☄️"
            "thunderstorm", "thunderstorm-with-rain", "thunderstorm-with-hail" -> "⛈️"
            else -> "⛅"
        }
    }

    internal var climateData = YandexClimateWeather()
        private set

    private fun reportError(callback: WeatherCallback?, message: String) {
        climateData = climateData.copy(cached = climateData.updatedAt > 0, error = message)
        callback?.onError(message)
    }

    fun fetchWeather(scope: CoroutineScope, callback: WeatherCallback? = null, requiredByTile: Boolean = false) {
        cancelPendingRequests()
        if (discardOtherLocation()) callback?.onWeatherUpdated()
        val request = requestGeneration
        pendingRead = scope.launch {
            val result = withContext(Dispatchers.IO) { keys().read() }
            if (request != requestGeneration || !scope.isActive || !WeatherKeyAccess.isCurrent(result)) return@launch
            val configuration = result.configuration
            if (!result.usable || configuration == null) {
                reportError(callback, result.message)
                return@launch
            }
            fun active() = request == requestGeneration && scope.isActive && matches(result)
            if (!active() || (!configuration.enabled && !requiredByTile)) return@launch
            val apiKey = result.value.orEmpty()
            if (apiKey.isEmpty()) {
                reportError(callback, result.message)
                return@launch
            }
            val lat = configuration.latitude
            val lon = configuration.longitude

            val url = "https://api.weather.yandex.ru/v2/forecast?lat=$lat&lon=$lon&limit=7"

            val weatherRequest = try {
                Request.Builder().url(url).addHeader("X-Yandex-Weather-Key", apiKey).build()
            } catch (_: IllegalArgumentException) {
                // OkHttp включает недопустимое значение заголовка в exception.message.
                // Ключ оставляем в хранилище, но не передаём исключение в UI/логи.
                if (active()) reportError(callback, "Некорректные настройки запроса погоды Яндекса")
                return@launch
            }

            activeCall = client.newCall(weatherRequest)
            activeCall?.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    scope.launch {
                        if (active()) reportError(callback, "Не удалось загрузить погоду Яндекса")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!active()) return
                        // Только код ответа: ключ, URL и тело ответа не попадают в диагностику.
                        android.util.Log.d("YandexWeather", "HTTP ${response.code}")
                        if (!response.isSuccessful) {
                            val code = response.code
                            scope.launch { if (active()) reportError(callback, httpError(code)) }
                            return
                        }

                        try {
                            // Обрыв после HTTP 200 возможен и во время чтения тела.
                            val body = response.body?.string() ?: ""
                            val json = JSONObject(body)
                            val climate = YandexClimateWeather.parse(json)
                            val fact = json.getJSONObject("fact")
                            // Нет значения — прочерк, а не «0» или «NaN» (правила достоверности панели).
                            val currentTemp = whole(fact, "temp")
                            val currentState = fact.optString("condition", "unknown")
                            val humidity = whole(fact, "humidity")
                            val pressure = whole(fact, "pressure_mm")
                            val windSpeed = fact.optDouble("wind_speed").takeIf { it.isFinite() }?.toString() ?: "—"
                            val windDir = translateWindDir(fact.optString("wind_dir", "—"))

                            val forecastList = mutableListOf<ForecastDay>()
                            val forecastsArray = json.optJSONArray("forecasts")
                            if (forecastsArray != null) {
                                for (i in 0 until forecastsArray.length()) {
                                    val dayJson = forecastsArray.optJSONObject(i) ?: continue
                                    val parts = dayJson.optJSONObject("parts") ?: JSONObject()

                                    // Пробуем day_short, если нет - берем day или morning+evening
                                    val dayPart = parts.optJSONObject("day_short") ?: parts.optJSONObject("day")
                                    val nightPart = parts.optJSONObject("night_short") ?: parts.optJSONObject("night")

                                    if (dayPart != null && nightPart != null) {
                                        forecastList.add(ForecastDay(
                                            date = dayJson.optString("date"),
                                            tempDay = dayPart.optInt("temp", dayPart.optInt("temp_avg")).toString(),
                                            tempNight = nightPart.optInt("temp", nightPart.optInt("temp_avg")).toString(),
                                            condition = dayPart.optString("condition")
                                        ))
                                    }
                                }
                            }
                            val forecasts = forecastList

                            val hourlyList = mutableListOf<ForecastHour>()
                            if (forecastsArray != null && forecastsArray.length() > 0) {
                                val firstDay = forecastsArray.getJSONObject(0)
                                val hours = firstDay.optJSONArray("hours")
                                if (hours != null) {
                                    for (j in 0 until hours.length()) {
                                        val hourJson = hours.getJSONObject(j)
                                        hourlyList.add(ForecastHour(
                                            hour = hourJson.optString("hour"),
                                            temp = hourJson.optInt("temp").toString(),
                                            condition = hourJson.optString("condition")
                                        ))
                                    }
                                }
                            }
                            val hourlyForecasts = hourlyList

                            // Парсинг остаётся на сетевом worker. Применяем только актуальный результат
                            // в scope экрана: отменённый запрос не меняет кеш и открытые Views.
                            scope.launch publish@{
                                if (!active()) return@publish
                                this@YandexWeatherManager.currentTemp = currentTemp
                                this@YandexWeatherManager.currentState = currentState
                                this@YandexWeatherManager.humidity = humidity
                                this@YandexWeatherManager.pressure = pressure
                                this@YandexWeatherManager.windSpeed = windSpeed
                                this@YandexWeatherManager.windDir = windDir
                                this@YandexWeatherManager.forecasts = forecasts
                                this@YandexWeatherManager.hourlyForecasts = hourlyForecasts
                                lastUpdate = System.currentTimeMillis()
                                climateData = climate
                                loadedLocation = locationId(lat, lon)

                                // Сохраняем в кэш
                                prefs.edit().apply {
                                    putString(LOCATION_KEY, locationId(lat, lon))
                                    putString("yandex_last_temp", currentTemp)
                                    putString("yandex_last_state", currentState)
                                    putString("yandex_last_humidity", humidity)
                                    putString("yandex_last_pressure", pressure)
                                    putString("yandex_last_wind_speed", windSpeed)
                                    putString("yandex_last_wind_dir", windDir)

                                    val forecastJson = org.json.JSONArray()
                                    forecasts.forEach {
                                        val d = JSONObject()
                                        d.put("date", it.date)
                                        d.put("tempDay", it.tempDay)
                                        d.put("tempNight", it.tempNight)
                                        d.put("condition", it.condition)
                                        forecastJson.put(d)
                                    }
                                    putString("yandex_last_forecast", forecastJson.toString())

                                    val hourlyJson = org.json.JSONArray()
                                    hourlyForecasts.forEach {
                                        val h = JSONObject()
                                        h.put("hour", it.hour)
                                        h.put("temp", it.temp)
                                        h.put("condition", it.condition)
                                        hourlyJson.put(h)
                                    }
                                    putString("yandex_last_hourly", hourlyJson.toString())

                                    putString("yandex_climate_cache", climateData.toJson())
                                    putLong("yandex_last_update", lastUpdate)
                                    apply()
                                }

                                android.util.Log.d("YandexWeather", "Forecast updated")
                                callback?.onWeatherUpdated()
                            }
                        } catch (_: Exception) {
                            scope.launch { if (active()) reportError(callback, "Не удалось прочитать прогноз Яндекса") }
                        }
                    }
                }
            })
        }
    }

    private fun locationId(lat: String, lon: String) = java.util.UUID.nameUUIDFromBytes("$lat|$lon".toByteArray()).toString()

    /** Кэш старой версии без метки по-прежнему читается, пока координаты не менялись в этой сессии. */
    private var loadedLocation: String? = null

    private fun discardOtherLocation(): Boolean {
        val current = locationId(loadLat(), loadLon())
        val previous = loadedLocation ?: prefs.getString(LOCATION_KEY, null)
        loadedLocation = current
        if (previous == null || previous == current) return false
        currentTemp = "—"
        currentState = "unknown"
        humidity = "—"
        pressure = "—"
        windSpeed = "—"
        windDir = "—"
        lastUpdate = 0L
        forecasts = emptyList()
        hourlyForecasts = emptyList()
        climateData = YandexClimateWeather()
        return true
    }

    fun loadFromCache() {
        discardOtherLocation()
        val cached = prefs.getString(LOCATION_KEY, null)
        if (cached != null && cached != loadedLocation) return
        currentTemp = prefs.getString("yandex_last_temp", "—") ?: "—"
        currentState = prefs.getString("yandex_last_state", "unknown") ?: "unknown"
        humidity = prefs.getString("yandex_last_humidity", "—") ?: "—"
        pressure = prefs.getString("yandex_last_pressure", "—") ?: "—"
        windSpeed = prefs.getString("yandex_last_wind_speed", "—") ?: "—"
        windDir = prefs.getString("yandex_last_wind_dir", "—") ?: "—"
        
        val forecastStr = prefs.getString("yandex_last_forecast", null)
        if (forecastStr != null) {
            try {
                val arr = org.json.JSONArray(forecastStr)
                val list = mutableListOf<ForecastDay>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(ForecastDay(
                        obj.getString("date"),
                        obj.getString("tempDay"),
                        obj.getString("tempNight"),
                        obj.getString("condition")
                    ))
                }
                forecasts = list
            } catch (e: Exception) {}
        }

        val hourlyStr = prefs.getString("yandex_last_hourly", null)
        if (hourlyStr != null) {
            try {
                val arr = org.json.JSONArray(hourlyStr)
                val list = mutableListOf<ForecastHour>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(ForecastHour(
                        obj.getString("hour"),
                        obj.getString("temp"),
                        obj.getString("condition")
                    ))
                }
                hourlyForecasts = list
            } catch (e: Exception) {}
        }

        lastUpdate = prefs.getLong("yandex_last_update", 0)
        climateData = YandexClimateWeather.fromCache(prefs.getString("yandex_climate_cache", null))
            ?: YandexClimateWeather.legacy(currentTemp, currentState, humidity, pressure, windSpeed, windDir, lastUpdate)
    }

    fun loadLat() = prefs.getString("yandex_lat", "").orEmpty()
    fun loadLon() = prefs.getString("yandex_lon", "").orEmpty()

    internal companion object {
        private const val LOCATION_KEY = "yandex_cache_location"
        private val sharedClient by lazy { OkHttpClient.Builder().followRedirects(false).build() }

        /** Целое значение поля или «—», если его нет или оно не число. */
        fun whole(json: JSONObject, key: String): String =
            json.opt(key)?.let { (it as? Number)?.toDouble() ?: (it as? String)?.toDoubleOrNull() }
                ?.takeIf { it.isFinite() }?.let { Math.round(it).toString() } ?: "—"

        /** Отказ сервера по-русски: показывается на плитке климата рядом с «показан кэш». */
        fun httpError(code: Int): String = when (code) {
            401, 403 -> "Яндекс Погода отклонила ключ (HTTP $code)"
            429 -> "Яндекс Погода: превышен лимит запросов (HTTP 429)"
            in 500..599 -> "Сервер Яндекс Погоды недоступен (HTTP $code)"
            else -> "Яндекс Погода не ответила данными (HTTP $code)"
        }
    }
}
