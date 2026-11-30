package com.example.smarthomedashboard

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.Writer

/**
 * Локальная история «Энергоцентра» (docs/energy-center.md, «История»): отдельная база `energy_center.db`, прежняя
 * `power_history.db` не затрагивается. Ряды типизированы (мощность, заряд, напряжение, частота); энергия за сутки —
 * отдельными итогами; журнал событий и служебные значения (обученная ёмкость АКБ, состояние оповещений) — здесь же.
 *
 * [system] во всех таблицах — «ключ сервера HA|имя энергосистемы»: истории разных домов не смешиваются, а локальный и
 * внешний адрес одного дома дают одну историю. Все обращения — с одного фонового потока ([EnergyHub.io]).
 */
internal class EnergyStore(context: Context, name: String? = DB_NAME) : SQLiteOpenHelper(context.applicationContext, name, null, VERSION) {
    data class Sample(val series: String, val ts: Long, val value: Double, val restored: Boolean = false)
    data class Bucket(val series: String, val start: Long, val min: Double, val max: Double, val avg: Double, val covered: Long, val count: Int)
    data class Point(val ts: Long, val min: Double, val max: Double, val avg: Double, val covered: Long)
    data class Event(val id: Long, val ts: Long, val type: String, val severity: Int, val title: String, val detail: String,
                     val episode: String, val endTs: Long?)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sample (sys TEXT NOT NULL, series TEXT NOT NULL, ts INTEGER NOT NULL, v REAL NOT NULL, q INTEGER NOT NULL, " +
            "PRIMARY KEY(sys, series, ts)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE bucket (sys TEXT NOT NULL, series TEXT NOT NULL, res INTEGER NOT NULL, ts INTEGER NOT NULL, mn REAL NOT NULL, " +
            "mx REAL NOT NULL, av REAL NOT NULL, covered INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(sys, series, res, ts)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE energy (sys TEXT NOT NULL, day INTEGER NOT NULL, k TEXT NOT NULL, kwh REAL NOT NULL, covered INTEGER NOT NULL, " +
            "PRIMARY KEY(sys, day, k)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE event (id INTEGER PRIMARY KEY AUTOINCREMENT, sys TEXT NOT NULL, ts INTEGER NOT NULL, type TEXT NOT NULL, " +
            "severity INTEGER NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, episode TEXT NOT NULL, end_ts INTEGER)")
        db.execSQL("CREATE INDEX event_sys_ts ON event (sys, ts)")
        db.execSQL("CREATE TABLE kv (sys TEXT NOT NULL, k TEXT NOT NULL, v TEXT NOT NULL, PRIMARY KEY(sys, k)) WITHOUT ROWID")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Точки, минутные агрегаты и прибавка энергии — одной транзакцией. Повтор той же точки не создаёт дубль. */
    fun write(system: String, samples: List<Sample>, minutes: List<Bucket>, energy: Map<Pair<Long, String>, Pair<Double, Long>>) {
        if (samples.isEmpty() && minutes.isEmpty() && energy.isEmpty()) return
        val db = writableDatabase
        db.transaction {
            samples.forEach { s ->
                db.insertWithOnConflict("sample", null, ContentValues().apply {
                    put("sys", system); put("series", s.series); put("ts", s.ts); put("v", s.value); put("q", if (s.restored) 2 else 1)
                }, if (s.restored) SQLiteDatabase.CONFLICT_IGNORE else SQLiteDatabase.CONFLICT_REPLACE)  // восстановленное из HA не затирает своё
            }
            minutes.forEach { b -> putBucket(db, system, b, MINUTE_MS) }
            // Прибавка к суткам: обновить строку, а если её нет — вставить. Без «ON CONFLICT … DO UPDATE»: SQLite в Android 7–9 его не знает.
            if (energy.isNotEmpty()) {
                val update = db.compileStatement("UPDATE energy SET kwh = kwh + ?, covered = covered + ? WHERE sys = ? AND day = ? AND k = ?")
                energy.forEach { (key, add) ->
                    update.clearBindings()
                    update.bindDouble(1, add.first); update.bindLong(2, add.second); update.bindString(3, system); update.bindLong(4, key.first); update.bindString(5, key.second)
                    if (update.executeUpdateDelete() == 0) db.insert("energy", null, ContentValues().apply {
                        put("sys", system); put("day", key.first); put("k", key.second); put("kwh", add.first); put("covered", add.second)
                    })
                }
                update.close()
            }
        }
    }

    private fun putBucket(db: SQLiteDatabase, system: String, b: Bucket, res: Long) {
        db.insertWithOnConflict("bucket", null, ContentValues().apply {
            put("sys", system); put("series", b.series); put("res", res); put("ts", b.start); put("mn", b.min); put("mx", b.max)
            put("av", b.avg); put("covered", b.covered); put("n", b.count)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Часовые агрегаты из минутных — для завершённых часов в [from]..[to]; среднее взвешено по покрытому времени. */
    fun rollHours(system: String, from: Long, to: Long) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO bucket (sys, series, res, ts, mn, mx, av, covered, n) " +
            "SELECT sys, series, $HOUR_MS, (ts / $HOUR_MS) * $HOUR_MS, MIN(mn), MAX(mx), SUM(av * covered) / SUM(covered), SUM(covered), SUM(n) " +
            "FROM bucket WHERE sys = ? AND res = $MINUTE_MS AND ts >= ? AND ts < ? AND covered > 0 GROUP BY series, ts / $HOUR_MS",
            arrayOf<Any>(system, from, to))
    }

    /** Время последней точки ряда; null — ряда ещё нет. */
    fun lastSample(system: String, series: String): Long? =
        readableDatabase.rawQuery("SELECT MAX(ts) FROM sample WHERE sys = ? AND series = ?", arrayOf(system, series)).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }

    /**
     * Ряд для графика: до [maxPoints] точек, каждая — минимум, максимум и среднее своего отрезка. Источник по давности:
     * точки (до недели), минутные (до 35 дней), часовые. Весь период в память не читается: агрегирует SQLite.
     */
    fun series(system: String, series: String, from: Long, to: Long, maxPoints: Int): List<Point> {
        val span = (to - from).coerceAtLeast(1)
        val step = (span / maxPoints.coerceAtLeast(10)).coerceAtLeast(1_000L)
        val out = ArrayList<Point>()
        val db = readableDatabase
        if (span <= 6 * HOUR_MS) {
            db.rawQuery("SELECT (ts / $step) * $step, MIN(v), MAX(v), AVG(v), COUNT(*) FROM sample WHERE sys = ? AND series = ? AND ts >= ? AND ts <= ? " +
                "GROUP BY ts / $step ORDER BY 1", arrayOf(system, series, from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) out += Point(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), step)
            }
            if (out.isNotEmpty()) return out
        }
        val res = if (span <= 3 * DAY_MS) MINUTE_MS else HOUR_MS
        val group = step.coerceAtLeast(res)
        db.rawQuery("SELECT (ts / $group) * $group, MIN(mn), MAX(mx), SUM(av * covered) / SUM(covered), SUM(covered) FROM bucket " +
            "WHERE sys = ? AND series = ? AND res = $res AND ts >= ? AND ts <= ? AND covered > 0 GROUP BY ts / $group ORDER BY 1",
            arrayOf(system, series, from.toString(), to.toString())).use { c ->
            while (c.moveToNext()) out += Point(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), c.getLong(4))
        }
        return out
    }

    /** Средняя мощность по часам суток за [days] последних дней: профиль для прогноза. Ключ — час 0–23 по смещению [zoneOffsetMs]. */
    fun hourlyProfile(system: String, series: String, since: Long, zoneOffsetMs: Long): Map<Int, Pair<Double, Int>> {
        val out = HashMap<Int, Pair<Double, Int>>()
        readableDatabase.rawQuery("SELECT ((ts + $zoneOffsetMs) / $HOUR_MS) % 24, AVG(av), COUNT(*) FROM bucket WHERE sys = ? AND series = ? " +
            "AND res = $HOUR_MS AND ts >= ? AND covered >= ${HOUR_MS / 2} GROUP BY 1", arrayOf(system, series, since.toString())).use { c ->
            while (c.moveToNext()) out[c.getInt(0)] = c.getDouble(1) to c.getInt(2)
        }
        return out
    }

    /** Энергия по ключам (pv, house, import, export, charge, discharge) за дни [fromDay]..[toDay]: кВт·ч и покрытое время. */
    fun energy(system: String, fromDay: Long, toDay: Long): Map<String, Pair<Double, Long>> {
        val out = LinkedHashMap<String, Pair<Double, Long>>()
        readableDatabase.rawQuery("SELECT k, SUM(kwh), SUM(covered) FROM energy WHERE sys = ? AND day >= ? AND day <= ? GROUP BY k",
            arrayOf(system, fromDay.toString(), toDay.toString())).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getDouble(1) to c.getLong(2)
        }
        return out
    }

    fun earliest(system: String): Long? = readableDatabase.rawQuery(
        "SELECT MIN(t) FROM (SELECT MIN(ts) AS t FROM sample WHERE sys = ?1 UNION ALL SELECT MIN(ts) FROM bucket WHERE sys = ?1)", arrayOf(system)).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    // ---- Журнал событий ----

    fun addEvent(system: String, ts: Long, type: String, severity: Int, title: String, detail: String, episode: String = ""): Long =
        writableDatabase.insert("event", null, ContentValues().apply {
            put("sys", system); put("ts", ts); put("type", type); put("severity", severity); put("title", title); put("detail", detail.take(400))
            put("episode", episode)
        })

    /** Закрыть эпизод (отключение сети → возврат): время конца ставится началу эпизода. */
    fun closeEpisode(system: String, episode: String, endTs: Long) {
        if (episode.isEmpty()) return
        writableDatabase.execSQL("UPDATE event SET end_ts = ? WHERE sys = ? AND episode = ? AND end_ts IS NULL", arrayOf<Any>(endTs, system, episode))
    }

    /** Незакрытый эпизод типа [type]: начало отключения переживает перезапуск приложения. */
    fun openEpisode(system: String, type: String): Event? = readableDatabase.rawQuery(
        "SELECT id, ts, type, severity, title, detail, episode, end_ts FROM event WHERE sys = ? AND type = ? AND episode != '' AND end_ts IS NULL ORDER BY ts DESC LIMIT 1",
        arrayOf(system, type)).use { if (it.moveToFirst()) event(it) else null }

    fun events(system: String, minSeverity: Int, before: Long, limit: Int): List<Event> = readableDatabase.rawQuery(
        "SELECT id, ts, type, severity, title, detail, episode, end_ts FROM event WHERE sys = ? AND severity >= ? AND ts < ? ORDER BY ts DESC, id DESC LIMIT ?",
        arrayOf(system, minSeverity.toString(), before.toString(), limit.toString())).use { c ->
        ArrayList<Event>().also { while (c.moveToNext()) it += event(c) }
    }

    private fun event(c: android.database.Cursor) = Event(c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3), c.getString(4), c.getString(5),
        c.getString(6), if (c.isNull(7)) null else c.getLong(7))

    // ---- Служебные значения ----

    fun get(system: String, key: String): String? = readableDatabase.rawQuery("SELECT v FROM kv WHERE sys = ? AND k = ?", arrayOf(system, key)).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    fun put(system: String, key: String, value: String?) {
        if (value == null) writableDatabase.delete("kv", "sys = ? AND k = ?", arrayOf(system, key))
        else writableDatabase.insertWithOnConflict("kv", null, ContentValues().apply { put("sys", system); put("k", key); put("v", value) },
            SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- Сроки хранения и выгрузка ----

    /** Удаление старого по срокам из настроек. Видео и другие файлы приложения не трогаются. */
    fun retain(system: String, now: Long, keep: EnergyConfig.Retention) {
        val db = writableDatabase
        db.delete("sample", "sys = ? AND ts < ?", arrayOf(system, (now - keep.rawDays * DAY_MS).toString()))
        db.delete("bucket", "sys = ? AND res = $MINUTE_MS AND ts < ?", arrayOf(system, (now - keep.minuteDays * DAY_MS).toString()))
        db.delete("bucket", "sys = ? AND res = $HOUR_MS AND ts < ?", arrayOf(system, (now - keep.hourDays * DAY_MS).toString()))
        db.delete("energy", "sys = ? AND day < ?", arrayOf(system, (now - keep.dayYears * 366L * DAY_MS).toString()))
        db.delete("event", "sys = ? AND ts < ?", arrayOf(system, (now - keep.eventDays * DAY_MS).toString()))
    }

    /** Вся история одной энергосистемы (ряды, энергия, события, обученная ёмкость) — по явной команде владельца. */
    fun clear(system: String) {
        val db = writableDatabase
        listOf("sample", "bucket", "energy", "event", "kv").forEach { db.delete(it, "sys = ?", arrayOf(system)) }
    }

    fun sizeBytes(): Long {
        fun pragma(name: String) = readableDatabase.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return pragma("page_count") * pragma("page_size")
    }

    /**
     * CSV за период, потоком (строка за строкой, без загрузки периода в память). UTF-8, разделитель «;», время ISO 8601 UTC.
     * Значения, которые таблица могла бы принять за формулу (=, +, -, @ в начале текста), экранируются апострофом.
     */
    fun exportCsv(system: String, from: Long, to: Long, out: Writer, label: (String) -> Pair<String, String>): Int {
        var rows = 0
        out.write("timestamp;series;name;value;min;max;unit;source;coverage_s;aggregation\n")
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        fun number(v: Double) = java.math.BigDecimal.valueOf(v).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        val span = to - from
        val db = readableDatabase
        if (span <= 2 * DAY_MS) {
            db.rawQuery("SELECT ts, series, v, q FROM sample WHERE sys = ? AND ts >= ? AND ts <= ? ORDER BY ts, series", arrayOf(system, from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) {
                    val (name, unit) = label(c.getString(1))
                    out.write("${iso.format(java.util.Date(c.getLong(0)))};${c.getString(1)};${safe(name)};${number(c.getDouble(2))};;;$unit;" +
                        "${if (c.getInt(3) == 2) "home_assistant" else "panel"};;raw\n")
                    rows++
                }
            }
        } else {
            val res = if (span <= 40 * DAY_MS) MINUTE_MS else HOUR_MS
            db.rawQuery("SELECT ts, series, av, mn, mx, covered FROM bucket WHERE sys = ? AND res = $res AND ts >= ? AND ts <= ? ORDER BY ts, series",
                arrayOf(system, from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) {
                    val (name, unit) = label(c.getString(1))
                    out.write("${iso.format(java.util.Date(c.getLong(0)))};${c.getString(1)};${safe(name)};${number(c.getDouble(2))};${number(c.getDouble(3))};" +
                        "${number(c.getDouble(4))};$unit;panel;${c.getLong(5) / 1000};${if (res == MINUTE_MS) "minute" else "hour"}\n")
                    rows++
                }
            }
        }
        out.flush()
        return rows
    }

    companion object {
        const val DB_NAME = "energy_center.db"
        const val VERSION = 1
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000L

        fun system(instance: String, systemId: String) = "$instance|$systemId"

        /** Защита от формул в таблицах и от разделителя внутри текста. */
        fun safe(text: String): String {
            val clean = text.replace(';', ',').replace('\n', ' ').replace('\r', ' ')
            return if (clean.isNotEmpty() && clean[0] in "=+-@\t") "'$clean" else clean
        }
    }
}

/**
 * Запись рядов одной энергосистемы: точки при изменении, минутные агрегаты (среднее по времени) и энергия за сутки
 * (интеграл мощности). Чистая логика с часами снаружи — проверяется тестами; в базу отдаёт готовыми пачками.
 *
 * Правила (docs/energy-center.md): событие HA приходит при изменении, поэтому значение действует до следующего показания;
 * через разрыв (нет связи, перезапуск, показания не было дольше [MAX_HOLD_MS]) ничего не достраивается — в истории пробел.
 * Мощность со знаком (сеть, АКБ) копится раздельно: взято / отдано, заряд / разряд.
 */
internal class EnergyRecorder(private val zoneOffset: (Long) -> Long = { java.util.TimeZone.getDefault().getOffset(it).toLong() },
                              /** Сколько значение действует без нового показания (для восстановления из истории HA — весь отрезок). */
                              private val maxHoldMs: Long = MAX_HOLD_MS) {
    class Batch(val samples: List<EnergyStore.Sample>, val minutes: List<EnergyStore.Bucket>, val energy: Map<Pair<Long, String>, Pair<Double, Long>>)

    private class Track {
        var value = 0.0
        var at = 0L
        var known = false
        var writtenValue = Double.NaN
        var writtenAt = 0L
        // Минутный агрегат.
        var minute = Long.MIN_VALUE
        var min = 0.0; var max = 0.0; var weighted = 0.0; var covered = 0L; var count = 0
    }

    private val tracks = HashMap<String, Track>()
    private val samples = ArrayList<EnergyStore.Sample>()
    private val minutes = ArrayList<EnergyStore.Bucket>()
    private val energy = HashMap<Pair<Long, String>, Pair<Double, Long>>()
    /** Энергия за текущие сутки, кВт·ч: то, что уже в базе, плюс накопленное в памяти. */
    private val today = HashMap<String, Double>()
    private var todayDay = Long.MIN_VALUE

    /** Начало локальных суток (мс UTC), которым принадлежит момент [ts]. */
    fun dayOf(ts: Long): Long {
        val offset = zoneOffset(ts)
        val local = Math.floorDiv(ts + offset, EnergyStore.DAY_MS) * EnergyStore.DAY_MS
        // В сутки перевода часов смещение в полночь другое, чем сейчас: полночь считается по своему смещению.
        val start = local - offset
        val atStart = zoneOffset(start)
        return if (atStart == offset) start else local - atStart
    }

    fun loadToday(day: Long, totals: Map<String, Double>) {
        if (todayDay != day) { todayDay = day; today.clear() }
        totals.forEach { (k, v) -> today[k] = (today[k] ?: 0.0) + v }
    }

    fun today(key: String): Double? = today[key]
    val todayStart get() = todayDay

    /** Новые показания на момент [ts] (часы UTC, мс). null — показания нет: ряд рвётся. */
    fun record(values: Map<String, Double?>, ts: Long, only: String? = null) {
        SERIES.forEach { series ->
            if (only != null && series.key != only) return@forEach
            val track = tracks.getOrPut(series.key) { Track() }
            val value = values[series.key]?.takeIf { it.isFinite() }
            advance(series, track, ts)
            if (value == null) { track.known = false; return@forEach }
            if (!track.known || track.minute == Long.MIN_VALUE) {
                // После пробела: недописанная минута закрывается своим временем, новая начинается с этого показания.
                if (track.covered > 0 && track.minute != minuteOf(ts)) closeMinute(series, track)
                if (track.minute != minuteOf(ts)) { track.count = 0 }
                track.minute = minuteOf(ts)
            }
            track.value = value
            track.at = ts
            if (!track.known) { track.known = true; track.writtenValue = Double.NaN }   // первая точка после пробела пишется сразу
            if (track.count == 0) { track.min = value; track.max = value } else { if (value < track.min) track.min = value; if (value > track.max) track.max = value }
            track.count++
            val changed = track.writtenValue.isNaN() || kotlin.math.abs(value - track.writtenValue) > series.epsilon
            if (track.writtenValue.isNaN() || (changed && ts - track.writtenAt >= MIN_WRITE_MS) || ts - track.writtenAt >= HEARTBEAT_MS) {
                samples += EnergyStore.Sample(series.key, ts, value)
                track.writtenValue = value
                track.writtenAt = ts
            }
        }
    }

    /** Время идёт без нового показания (раз в несколько секунд): закрывает минуты и копит энергию. */
    fun tick(ts: Long) = SERIES.forEach { series -> tracks[series.key]?.let { advance(series, it, ts) } }

    /** Всё с начала (другой сервер или другие датчики): недописанное уже сброшено в базу вызывающим. */
    fun reset() { tracks.clear(); samples.clear(); minutes.clear(); energy.clear(); today.clear(); todayDay = Long.MIN_VALUE }

    /** Связь потеряна: значения больше не действуют, пока не придут новые. */
    fun breakAll(ts: Long) {
        tick(ts)
        tracks.values.forEach { it.known = false }
    }

    /** Прежнее значение действует от [Track.at] до [ts] — не дольше [MAX_HOLD_MS]; минуты закрываются по границам. */
    private fun advance(series: Series, track: Track, ts: Long) {
        if (!track.known || ts <= track.at) return
        var from = track.at
        val until = minOf(ts, track.at + maxHoldMs)
        while (from < until) {
            val minute = minuteOf(from)
            if (track.minute != minute) { closeMinute(series, track); track.minute = minute; track.min = track.value; track.max = track.value; track.count = 1 }
            val end = minOf(until, minute + EnergyStore.MINUTE_MS)
            val dt = end - from
            track.weighted += track.value * dt
            track.covered += dt
            integrate(series, track.value, from, dt)
            from = end
            if (end == minute + EnergyStore.MINUTE_MS) { closeMinute(series, track); track.minute = end; track.min = track.value; track.max = track.value; track.count = 1 }
        }
        track.at = until
        if (ts > until) { closeMinute(series, track); track.known = false }  // показания не было слишком долго — пробел
    }

    private fun closeMinute(series: Series, track: Track) {
        if (track.covered > 0) minutes += EnergyStore.Bucket(series.key, track.minute, track.min, track.max, track.weighted / track.covered, track.covered, track.count)
        track.weighted = 0.0; track.covered = 0L; track.count = 0
    }

    private fun integrate(series: Series, watts: Double, from: Long, dt: Long) {
        val key = (if (watts >= 0) series.positive else series.negative) ?: return
        val kwh = kotlin.math.abs(watts) * dt / 3_600_000.0 / 1_000.0
        val day = dayOf(from)
        val slot = day to key
        val had = energy[slot]
        energy[slot] = ((had?.first ?: 0.0) + kwh) to ((had?.second ?: 0L) + dt)
        if (day != todayDay) { todayDay = day; today.clear() }
        today[key] = (today[key] ?: 0.0) + kwh
    }

    /** Закрыть начатые минуты (конец восстановленного отрезка): недописанное тоже попадает в базу. */
    fun flushOpenMinutes() = SERIES.forEach { series -> tracks[series.key]?.let { closeMinute(series, it) } }

    /** Готовое к записи; после вызова очередь пуста. */
    fun drain(): Batch {
        val batch = Batch(ArrayList(samples), ArrayList(minutes), HashMap(energy))
        samples.clear(); minutes.clear(); energy.clear()
        return batch
    }

    val pending get() = samples.size + minutes.size + energy.size

    class Series(val key: String, val title: String, val unit: String, val epsilon: Double, val positive: String? = null, val negative: String? = null)

    companion object {
        const val MIN_WRITE_MS = 5_000L
        const val HEARTBEAT_MS = 60_000L
        /** Дольше показание не «держится»: дальше в истории пробел, а не выдуманная прямая. */
        const val MAX_HOLD_MS = 150_000L

        const val PV = "pv"; const val GRID = "grid"; const val HOUSE = "house"; const val BATTERY = "battery"; const val SOC = "soc"
        const val GRID_V = "grid_v"; const val HOUSE_V = "house_v"; const val GRID_HZ = "grid_hz"; const val BAT_V = "bat_v"
        const val E_PV = "pv"; const val E_HOUSE = "house"; const val E_IMPORT = "import"; const val E_EXPORT = "export"
        const val E_CHARGE = "charge"; const val E_DISCHARGE = "discharge"

        val SERIES = listOf(
            Series(PV, "Солнце", "Вт", 10.0, positive = E_PV),
            Series(GRID, "Сеть", "Вт", 10.0, positive = E_IMPORT, negative = E_EXPORT),
            Series(HOUSE, "Дом", "Вт", 10.0, positive = E_HOUSE),
            Series(BATTERY, "АКБ", "Вт", 10.0, positive = E_CHARGE, negative = E_DISCHARGE),
            Series(SOC, "Заряд АКБ", "%", 0.4),
            Series(GRID_V, "Напряжение сети", "В", 0.9),
            Series(HOUSE_V, "Напряжение дома", "В", 0.9),
            Series(GRID_HZ, "Частота сети", "Гц", 0.04),
            Series(BAT_V, "Напряжение АКБ", "В", 0.09)
        )
        val ENERGY = linkedMapOf(E_PV to "Солнце", E_HOUSE to "Дом", E_IMPORT to "Взято из сети", E_EXPORT to "Отдано в сеть",
            E_CHARGE to "Заряд АКБ", E_DISCHARGE to "Разряд АКБ")

        fun minuteOf(ts: Long) = Math.floorDiv(ts, EnergyStore.MINUTE_MS) * EnergyStore.MINUTE_MS

        /** Показания для записи из состояния плитки: только живые числа (устаревшее и ручное в историю не идёт). */
        fun values(state: EnergyState): Map<String, Double?> = mapOf(
            PV to state.pv.power.takeIf { it.quality == EnergyQuality.VALID }?.value,
            GRID to state.grid.power.live,
            HOUSE to state.house.power.live,
            BATTERY to state.battery.power.live,
            SOC to state.battery.soc.live,
            GRID_V to state.grid.voltage.live,
            HOUSE_V to state.house.voltage.live,
            GRID_HZ to state.grid.frequency.live,
            BAT_V to state.battery.voltage.live
        )
    }
}
