package com.example.smarthomedashboard

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Применение файла настроек (состав — [ConfigBackup]): одинаково в Настройках и на первом экране мастера. Вся проверка —
 * до первой записи; неверный формат — [JSONException] или [IllegalArgumentException], ничего не записано. Секреты и адрес
 * Home Assistant не применяются никогда: адрес возвращается для проверки подключением.
 */
internal object ConfigImport {
    /** [skipped] — в файле были неподдерживаемые поля; [local]/[remote] — адрес HA, если он другой, иначе null. */
    class Outcome(val skipped: Boolean, val local: String?, val remote: String?)

    /** Пределы файла настроек (второй аудит 25.11.2026, AUD-20): сверх них панель после импорта не открылась бы или гасла бы сразу. */
    const val MAX_PAGES = 50
    const val MAX_TILES = 2_000
    const val MAX_TIMEOUT_MINUTES = 1_440
    const val MAX_CHARS = 8 * 1024 * 1024

    /** Прочитать не больше [MAX_CHARS]: файл в сотни мегабайт закрыл бы приложение по памяти. */
    fun readText(input: java.io.InputStream): String = input.bufferedReader(Charsets.UTF_8).use { reader ->
        val out = StringBuilder(); val buffer = CharArray(1 shl 16)
        while (true) {
            val n = reader.read(buffer)
            if (n < 0) break
            require(out.length + n <= MAX_CHARS)
            out.append(buffer, 0, n)
        }
        out.toString()
    }

    fun parse(text: String): JSONObject {
        require(text.length <= MAX_CHARS)
        val tokener = JSONTokener(text)
        val json = tokener.nextValue() as? JSONObject ?: throw JSONException("Ожидался объект настроек")
        require(tokener.nextClean().code == 0)
        return json
    }

    /** Ошибка записи после проверки формата. [restored] показывает, подтверждён ли откат. */
    class WriteFailure(restored: Boolean) : IllegalArgumentException() {
        val userMessage = if (restored) "Не удалось записать копию. Прежние настройки восстановлены."
            else "Не удалось записать копию и подтвердить восстановление. Проверьте плитки и общие настройки."
    }

    /** Запись с ответом; подменяется в тестах. */
    @android.annotation.SuppressLint("ApplySharedPref") // нужен ответ: при отказе вторая запись не делается
    internal var writer: (android.content.SharedPreferences.Editor) -> Boolean = { it.commit() }

    private fun int(value: Any?): Int {
        require(value is Int || value is Long && value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
        return (value as Number).toInt()
    }

    private fun validateTiles(text: String) {
        val tokener = JSONTokener(text)
        val array = tokener.nextValue() as? JSONArray ?: throw JSONException("Ожидался список плиток")
        require(tokener.nextClean().code == 0)
        require(array.length() <= MAX_TILES)
        for (i in 0 until array.length()) {
            val tile = array.getJSONObject(i)
            // Проверяем типы данных, но не пересобираем JSON: порядок и дополнительные поля сохраняются.
            for (key in listOf("id", "type", "container", "title")) require(tile.opt(key) is String)
            for (key in listOf("x", "y", "width", "height")) int(tile.opt(key))
            for (key in listOf("appearance", "conditions", "config", "collapsedSensorIds", "colorRules", "icon", "sourceType")) {
                if (tile.has(key)) require(tile.opt(key) is String)
            }
            if (tile.has("fontSize")) int(tile.opt("fontSize"))
            if (tile.has("enabled")) require(tile.opt("enabled") is Boolean)
            if (tile.has("page")) require(int(tile.opt("page")) in 0 until MAX_PAGES)
        }
    }

    @Synchronized
    fun apply(context: Context, json: JSONObject): Outcome {
        val strings = linkedMapOf<String, String>()
        val integers = linkedMapOf<String, Int>()
        val booleans = linkedMapOf<String, Boolean>()
        ConfigBackup.STRING_DEFAULTS.keys.forEach { key ->
            if (json.has(key)) strings[key] = json.get(key) as? String ?: throw JSONException("Неверный тип настройки")
        }
        ConfigBackup.INT_DEFAULTS.keys.forEach { key ->
            if (json.has(key)) integers[key] = int(json.get(key))
        }
        ConfigBackup.BOOLEAN_DEFAULTS.keys.forEach { key ->
            if (json.has(key)) booleans[key] = json.get(key) as? Boolean ?: throw JSONException("Неверный тип настройки")
        }
        integers[DashboardPanelController.PREF_PAGE_COUNT]?.let { require(it in 1..MAX_PAGES) }
        // Настройки принимают любое время от минуты — своя же копия обязана читаться: больше суток обрезается, а не отклоняется.
        integers["screen_timeout_minutes"]?.let { require(it >= 1); integers["screen_timeout_minutes"] = it.coerceAtMost(MAX_TIMEOUT_MINUTES) }
        val address = ConfigBackup.ADDRESS_KEYS.associateWith { key ->
            if (json.has(key)) (json.get(key) as? String ?: throw JSONException("Неверный тип настройки")).trim() else null
        }
        val tiles = if (json.has("tiles_json")) {
            (json.get("tiles_json") as? String ?: throw JSONException("Неверный тип списка плиток"))
                .also { validateTiles(it) }
                // «Энергоцентр»: автоматика из копии или с другого планшета сама не включается (docs/energy-center.md, «Перенос»).
                .let(EnergyConfig::disarmTiles)
                .let { ConfigBackup.portableTileSounds(it, keepLegacy = true) }
        } else null
        val skipped = json.keys().asSequence().any { it !in ConfigBackup.ALLOWED_KEYS }

        strings[GateStore.KEY]?.let { strings[GateStore.KEY] = GateStore.portable(it) }
        val prefs = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)
        val tilePrefs = context.getSharedPreferences("tiles_prefs", Context.MODE_PRIVATE)
        val previousTiles = if (tiles == null) emptyList() else com.example.smarthomedashboard.data.TileManager(context).loadTiles()
        val changedKeys = strings.keys + integers.keys + booleans.keys
        val beforeSettings = prefs.all.filterKeys { it in changedKeys }
        val beforeTiles = if (tiles != null) tilePrefs.all.filterKeys { it == "tiles" } else emptyMap()
        fun rollbackTiles() = tiles == null || restore(tilePrefs, setOf("tiles"), beforeTiles)

        // SharedPreferences обновляет память даже при false из commit(). Отказ любой записи требует отката.
        if (tiles != null && !writer(tilePrefs.edit().putString("tiles", tiles))) {
            throw WriteFailure(rollbackTiles())
        }
        if (changedKeys.isNotEmpty()) {
            val editor = prefs.edit()
            strings.forEach { (key, value) -> editor.putString(key, value) }
            integers.forEach { (key, value) -> editor.putInt(key, value) }
            booleans.forEach { (key, value) -> editor.putBoolean(key, value) }
            if (!writer(editor)) {
                val settingsRestored = restore(prefs, changedKeys, beforeSettings)
                val tilesRestored = rollbackTiles()
                throw WriteFailure(settingsRestored && tilesRestored)
            }
        }
        if (previousTiles.isNotEmpty()) PanelSoundProfiles.migrate(context, previousTiles)
        if (GateStore.KEY in strings) GateHub.invalidate()
        val local = address[ConfigBackup.HA_LOCAL]
        val remote = address[ConfigBackup.HA_REMOTE]
        val currentLocal = prefs.getString(ConfigBackup.HA_LOCAL, "").orEmpty().trim()
        val currentRemote = prefs.getString(ConfigBackup.HA_REMOTE, "").orEmpty().trim()
        val differs = (local != null && local != currentLocal) || (remote != null && remote != currentRemote)
        return if (differs && (!local.isNullOrEmpty() || !remote.isNullOrEmpty()))
            Outcome(skipped, local ?: currentLocal, remote ?: currentRemote) else Outcome(skipped, null, null)
    }

    private fun restore(prefs: SharedPreferences, keys: Set<String>, before: Map<String, *>): Boolean {
        if (prefs.all.filterKeys { it in keys } == before) return true
        val editor = prefs.edit()
        for (key in keys) {
            when (val value = before[key]) {
                null -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        return writer(editor)
    }
}
