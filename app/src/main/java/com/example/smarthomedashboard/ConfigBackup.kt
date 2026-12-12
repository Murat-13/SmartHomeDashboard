package com.example.smarthomedashboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Состав открытого файла настроек — один для ручного экспорта и автокопий. Только явно перечисленные
 * несекретные поля: токен HA, ключ Яндекса и PIN не входят никогда, новые prefs не попадают сами.
 */
internal object ConfigBackup {
    const val HA_LOCAL = "ha_local_host"
    const val HA_REMOTE = "ha_remote_host"

    val STRING_DEFAULTS = linkedMapOf(
        "motion_sensor_id" to "", "app_theme" to "system", "temp_unit" to "C",
        "yandex_lat" to "", "yandex_lon" to "",
        // Калитки и ворота (docs/gate-tz.md): список проходов и «PIN для открытия». Пустой список — как до 0.9.49.
        GateStore.KEY to "", GateStore.KEY_PIN to GatePin.OFF.key,
    )
    val INT_DEFAULTS = linkedMapOf(
        "pin_session_minutes" to 60, "screen_timeout_minutes" to 5,
        DashboardPanelController.PREF_PAGE_COUNT to 1, MainActivity.PREF_HOME_SECONDS to 60,
    )
    val BOOLEAN_DEFAULTS = linkedMapOf(
        "kiosk_mode" to false, ModernHaptics.PREF to true, MainActivity.PREF_MOTION_ENABLED to true,
        "use_yandex_weather" to false,
    )
    /** Адрес HA при импорте применяется только после согласия и успешной проверки подключения. */
    val ADDRESS_KEYS = listOf(HA_LOCAL, HA_REMOTE)
    val ALLOWED_KEYS: Set<String> = STRING_DEFAULTS.keys + INT_DEFAULTS.keys + BOOLEAN_DEFAULTS.keys + ADDRESS_KEYS + "tiles_json"

    fun build(context: Context): JSONObject {
        val main = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)
        val tiles = context.getSharedPreferences("tiles_prefs", Context.MODE_PRIVATE)
        return JSONObject().apply {
            STRING_DEFAULTS.forEach { (key, default) ->
                val value = main.getString(key, default).orEmpty()
                put(key, if (key == GateStore.KEY) GateStore.portable(value) else value)
            }
            INT_DEFAULTS.forEach { (key, default) -> put(key, main.getInt(key, default)) }
            BOOLEAN_DEFAULTS.forEach { (key, default) -> put(key, main.getBoolean(key, default)) }
            ADDRESS_KEYS.forEach { key -> put(key, main.getString(key, "").orEmpty()) }
            put("tiles_json", portableTileSounds(tiles.getString("tiles", "[]").orEmpty()))
        }
    }

    /** Remove tablet-local sound values from new copies and stale file URIs from earlier copies. */
    fun portableTileSounds(raw: String, keepLegacy: Boolean = false): String {
        val tiles = try { JSONArray(raw) } catch (_: JSONException) { return raw }
        var changed = false
        for (i in 0 until tiles.length()) {
            val tile = tiles.optJSONObject(i) ?: continue
            val config = try { JSONObject(tile.optString("config")) } catch (_: JSONException) { continue }
            var edited = false
            fun remove(obj: JSONObject?, key: String) {
                if (obj?.remove(key) != null) edited = true
            }
            val doorbell = config.optJSONObject(DoorbellConfig.KEY)
            if (!keepLegacy || !doorbell?.optString("ring_tone").isNullOrBlank()) remove(doorbell, "ring_tone")
            if (!keepLegacy) {
                listOf("ring_volume", "ring_voice", "quiet_percent", "offline_sound").forEach { remove(doorbell, it) }
                remove(config.optJSONObject(RecordingConfig.KEY), "voice_problems")
                val events = config.optJSONObject(EnergyConfig.KEY)?.optJSONObject("alerts")?.optJSONObject("events")
                if (events != null) for (key in events.keys()) {
                    val event = events.optJSONObject(key) ?: continue
                    // Freeze the old phone rule before removing the bits shared with sound in old versions.
                    if (!event.has("phone_enabled") && event.has("enabled")) {
                        event.put("phone_enabled", event.optBoolean("enabled") && event.optBoolean("push"))
                        edited = true
                    }
                    if (!event.has("phone_at_night") && event.has("night")) {
                        event.put("phone_at_night", event.optBoolean("night"))
                        edited = true
                    }
                    listOf("enabled", "sound", "voice", "night").forEach { remove(event, it) }
                }
            }
            if (edited) { tile.put("config", config.toString()); changed = true }
        }
        return if (changed) tiles.toString() else raw
    }

    private val ADDRESS_SECRET = Regex("""://[^/\s"?#:@]*:[^/\s"?#]+@|(?<![a-z])(?:pass(?:word|wd)?|pwd|psw|token|api_?key|secret)=[^&\s"]""", RegexOption.IGNORE_CASE)

    /**
     * В адресах плиток или проходов есть пароль (`http://логин:пароль@…`, `?password=…`): в файле он открытым текстом, перед
     * экспортом об этом надо сказать (аудит 25.11.2026, SEC-02). Косые черты JSON экранирует, вложенный — несколько раз, а Gson
     * (плитки) ещё и «=», «&».
     */
    fun hasAddressSecrets(config: JSONObject): Boolean =
        ADDRESS_SECRET.containsMatchIn(config.toString().replace("\\", "").replace("u003d", "=").replace("u0026", "&"))

    /** Отпечаток значимого содержимого: статус связи, кеш погоды и сущностей в файл не входят вовсе. */
    fun fingerprint(json: String): String =
        MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
