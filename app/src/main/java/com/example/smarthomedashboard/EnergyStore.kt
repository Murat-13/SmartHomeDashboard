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
internal open class EnergyStore(context: Context, name: String? = DB_NAME) : SQLiteOpenHelper(context.applicationContext, name, null, VERSION) {
    data class Sample(val series: String, val ts: Long, val value: Double, val restored: Boolean = false)
    data class Bucket(val series: String, val start: Long, val min: Double, val max: Double, val avg: Double, val covered: Long, val count: Int)
    /** Точка графика; [layer] — откуда: точки, минуты или часы; [quality] — 1 панель, 2 история HA, 0 до версии 2 (неизвестно). */
    data class Point(val ts: Long, val min: Double, val max: Double, val avg: Double, val covered: Long, val layer: String = "", val quality: Int = 1)
    /**
     * Энергия одного ключа за одну минуту одного сегмента записи (EC-AUD-016): [kwh] и [covered] — нарастающим итогом,
     * повторная запись того же сегмента заменяет строку, а не прибавляет. [day]..[nextDay) — сутки по поясу HA.
     */
    data class EnergyMinute(val key: String, val ts: Long, val kwh: Double, val covered: Long, val day: Long, val nextDay: Long, val segment: String)
    data class Event(val id: Long, val ts: Long, val type: String, val severity: Int, val title: String, val detail: String,
                     val episode: String, val endTs: Long?)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sample (sys TEXT NOT NULL, series TEXT NOT NULL, ts INTEGER NOT NULL, v REAL NOT NULL, q INTEGER NOT NULL, " +
            "PRIMARY KEY(sys, series, ts)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE bucket (sys TEXT NOT NULL, series TEXT NOT NULL, res INTEGER NOT NULL, ts INTEGER NOT NULL, mn REAL NOT NULL, " +
            "mx REAL NOT NULL, av REAL NOT NULL, covered INTEGER NOT NULL, n INTEGER NOT NULL, q INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(sys, series, res, ts)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE energy (sys TEXT NOT NULL, day INTEGER NOT NULL, k TEXT NOT NULL, kwh REAL NOT NULL, covered INTEGER NOT NULL, " +
            "q INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(sys, day, k)) WITHOUT ROWID")
        createEnergyMinutes(db)
        db.execSQL("CREATE TABLE event (id INTEGER PRIMARY KEY AUTOINCREMENT, sys TEXT NOT NULL, ts INTEGER NOT NULL, type TEXT NOT NULL, " +
            "severity INTEGER NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, episode TEXT NOT NULL, end_ts INTEGER)")
        db.execSQL("CREATE INDEX event_sys_ts ON event (sys, ts)")
        db.execSQL("CREATE TABLE kv (sys TEXT NOT NULL, k TEXT NOT NULL, v TEXT NOT NULL, PRIMARY KEY(sys, k)) WITHOUT ROWID")
    }

    /**
     * Версия 2 (аудит, этап E): минутная энергия по сегментам записи вместо прибавки к суткам; происхождение агрегатов.
     * Ничего не удаляется: прежние суточные итоги переносятся строками с пометкой «до версии 2» (q = 0) — их точность
     * не доказана (прежняя запись могла удвоить повтор пачки), но они не теряются.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.transaction {
            db.execSQL("ALTER TABLE bucket ADD COLUMN q INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE energy ADD COLUMN q INTEGER NOT NULL DEFAULT 0")
            createEnergyMinutes(db)
            db.execSQL("INSERT OR IGNORE INTO energy_minute (sys, k, ts, seg, kwh, covered, q) SELECT sys, k, day, 'v1', kwh, covered, 0 FROM energy")
        }
    }

    private fun createEnergyMinutes(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS energy_minute (sys TEXT NOT NULL, k TEXT NOT NULL, ts INTEGER NOT NULL, seg TEXT NOT NULL, " +
            "kwh REAL NOT NULL, covered INTEGER NOT NULL, q INTEGER NOT NULL, PRIMARY KEY(sys, k, ts, seg)) WITHOUT ROWID")
    }

    /**
     * Точки, минутные агрегаты и энергия — одной транзакцией, идемпотентно (EC-AUD-016): повтор той же пачки ничего не
     * меняет. Своё ([restored] = false) главнее восстановленного из истории HA: восстановленное не затирает своё, своё
     * вытесняет восстановленное той же минуты. Сутки пересчитываются из минут, а не прибавляются.
     */
    open fun write(system: String, samples: List<Sample>, minutes: List<Bucket>, energy: List<EnergyMinute>, restored: Boolean = false) {
        if (samples.isEmpty() && minutes.isEmpty() && energy.isEmpty()) return
        val db = writableDatabase
        db.transaction {
            samples.forEach { s ->
                db.insertWithOnConflict("sample", null, ContentValues().apply {
                    put("sys", system); put("series", s.series); put("ts", s.ts); put("v", s.value); put("q", if (s.restored) 2 else 1)
                }, if (s.restored) SQLiteDatabase.CONFLICT_IGNORE else SQLiteDatabase.CONFLICT_REPLACE)  // восстановленное из HA не затирает своё
            }
            minutes.forEach { b -> putBucket(db, system, b, MINUTE_MS, restored) }
            val days = HashSet<Triple<String, Long, Long>>()
            energy.forEach { e ->
                if (restored) {
                    // Своя запись этой минуты есть — восстановленное не нужно.
                    val own = db.rawQuery("SELECT 1 FROM energy_minute WHERE sys = ? AND k = ? AND ts = ? AND q != 2 LIMIT 1", arrayOf(system, e.key, e.ts.toString())).use { it.moveToFirst() }
                    if (own) return@forEach
                } else db.delete("energy_minute", "sys = ? AND k = ? AND ts = ? AND q = 2", arrayOf(system, e.key, e.ts.toString()))
                db.insertWithOnConflict("energy_minute", null, ContentValues().apply {
                    put("sys", system); put("k", e.key); put("ts", e.ts); put("seg", if (restored) "ha" else e.segment)
                    put("kwh", e.kwh); put("covered", e.covered); put("q", if (restored) 2 else 1)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                days += Triple(e.key, e.day, e.nextDay)
            }
            days.forEach { (key, day, next) -> rollDay(db, system, key, day, next) }
        }
    }

    /** Сутки [day]..[next) ключа [key] — сумма минут (своих, восстановленных и перенесённых из версии 1). */
    private fun rollDay(db: SQLiteDatabase, system: String, key: String, day: Long, next: Long) {
        db.execSQL("INSERT OR REPLACE INTO energy (sys, day, k, kwh, covered, q) SELECT ?, ?, ?, COALESCE(SUM(kwh), 0), COALESCE(SUM(covered), 0), " +
            "COALESCE(MIN(q), 1) FROM energy_minute WHERE sys = ? AND k = ? AND ts >= ? AND ts < ?", arrayOf<Any>(system, day, key, system, key, day, next))
    }

    private fun putBucket(db: SQLiteDatabase, system: String, b: Bucket, res: Long, restored: Boolean = false) {
        db.insertWithOnConflict("bucket", null, ContentValues().apply {
            put("sys", system); put("series", b.series); put("res", res); put("ts", b.start); put("mn", b.min); put("mx", b.max)
            put("av", b.avg); put("covered", b.covered); put("n", b.count); put("q", if (restored) 2 else 1)
        }, if (restored) SQLiteDatabase.CONFLICT_IGNORE else SQLiteDatabase.CONFLICT_REPLACE)   // восстановленный отрезок не вытесняет свою минуту
    }

    /** Энергия ключей за полуоткрытый интервал [from, to) по минутам — без подмешивания соседних суток (EC-AUD-037). */
    fun energyBetween(system: String, from: Long, to: Long): Map<String, Pair<Double, Long>> {
        val out = LinkedHashMap<String, Pair<Double, Long>>()
        readableDatabase.rawQuery("SELECT k, SUM(kwh), SUM(covered) FROM energy_minute WHERE sys = ? AND ts >= ? AND ts < ? AND q != 0 GROUP BY k",
            arrayOf(system, from.toString(), to.toString())).use { c -> while (c.moveToNext()) out[c.getString(0)] = c.getDouble(1) to c.getLong(2) }
        return out
    }

    /**
     * Что делала система за [from, to) — для проверки заряда АКБ, который давно не менялся (EC-REV-001): на сколько
     * уходил нарастающий итог энергии АКБ (заряд − разряд) и сколько времени это покрыто показаниями её мощности; сколько сети не было
     * (минуты, когда напряжение сети ниже [absentBelowV], и записанные отключения); как менялось напряжение АКБ; и что
     * говорит баланс инвертора: дом берёт заметно больше, чем дают сеть и солнце, — разницу отдаёт АКБ; из сети приходит
     * заметно больше, чем уходит в дом, — АКБ заряжается (грубый датчик мощности АКБ этого может не видеть). Солнце без
     * датчика ([pvKnown] = false) могло кормить дом — тогда отдача АКБ по балансу не считается, заряд — считается.
     */
    fun socEvidence(system: String, from: Long, to: Long, absentBelowV: Double, pvKnown: Boolean = true): EnergySocEvidence {
        val args = arrayOf(system, from.toString(), to.toString())
        // Не сумма по модулю, а наибольший уход нарастающего итога «заряд − разряд» от начала: малые потоки в обе стороны
        // (днём слабое солнце +20–100 Вт, ночью разряд 20–40 Вт) взаимно гасятся; заряд меняется шагом 1 %, только если итог
        // ушёл на столько.
        var cum = 0.0; var lo = 0.0; var hi = 0.0
        readableDatabase.rawQuery("SELECT ts, SUM(CASE WHEN k = '${EnergyRecorder.E_CHARGE}' THEN kwh ELSE -kwh END) FROM energy_minute " +
            "WHERE sys = ? AND k IN ('${EnergyRecorder.E_CHARGE}', '${EnergyRecorder.E_DISCHARGE}') AND ts >= ? AND ts < ? AND q != 0 GROUP BY ts ORDER BY ts", args)
            .use { c -> while (c.moveToNext()) { cum += c.getDouble(1); if (cum < lo) lo = cum; if (cum > hi) hi = cum } }
        val kwh = hi - lo
        fun minutes(series: String, columns: String) = readableDatabase.rawQuery("SELECT $columns FROM bucket WHERE sys = ? AND series = '$series' " +
            "AND res = $MINUTE_MS AND ts >= ? AND ts < ?", args)
        val covered = minutes(EnergyRecorder.BATTERY, "SUM(covered)").use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        val absentByVoltage = readableDatabase.rawQuery("SELECT SUM(covered) FROM bucket WHERE sys = ? AND series = '${EnergyRecorder.GRID_V}' " +
            "AND res = $MINUTE_MS AND ts >= ? AND ts < ? AND mx < ?", arrayOf(system, from.toString(), to.toString(), absentBelowV.toString()))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        // Параметры rawQuery — строки: в выражениях без столбца SQLite сравнил бы число с текстом не как числа.
        val absentByEvents = readableDatabase.rawQuery("SELECT SUM(MIN(COALESCE(end_ts, $to), $to) - MAX(ts, $from)) FROM event WHERE sys = ? AND type = 'grid_lost' " +
            "AND ts < $to AND COALESCE(end_ts, $to) > $from", arrayOf(system))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        val (vMin, vMax) = minutes(EnergyRecorder.BAT_V, "MIN(mn), MAX(mx)").use {
            if (it.moveToFirst() && !it.isNull(0)) it.getDouble(0) to it.getDouble(1) else null to null
        }
        // Баланс по минутам, где известны и сеть, и дом: явная отдача — больше max(200 Вт, 15 % дома), явный заряд — больше
        // max(300 Вт, 15 % сети): потери самого инвертора и погрешность датчиков сюда не попадают.
        val net = "(g.av + COALESCE(p.av, 0) - h.av)"
        val span = "MIN(g.covered, h.covered)"
        // Логическое — числом: TRUE/FALSE SQLite знает только с 3.23 (Android 11), на Android 7–10 запрос падал бы.
        val (balanceKwh, balanceMs) = readableDatabase.rawQuery("SELECT " +
            "SUM(CASE WHEN ${if (pvKnown) 1 else 0} AND -$net > MAX(200, 0.15 * ABS(h.av)) THEN -$net * $span ELSE 0 END) + " +
            "SUM(CASE WHEN $net > MAX(300, 0.15 * ABS(g.av)) THEN $net * $span ELSE 0 END), SUM($span) " +
            "FROM bucket h JOIN bucket g ON g.sys = h.sys AND g.res = h.res AND g.ts = h.ts AND g.series = '${EnergyRecorder.GRID}' " +
            "LEFT JOIN bucket p ON p.sys = h.sys AND p.res = h.res AND p.ts = h.ts AND p.series = '${EnergyRecorder.PV}' " +
            "WHERE h.sys = ? AND h.series = '${EnergyRecorder.HOUSE}' AND h.res = $MINUTE_MS AND h.ts >= $from AND h.ts < $to", arrayOf(system))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getDouble(0) / 3_600_000.0 / 1_000.0 to it.getLong(1) else 0.0 to 0L }
        return EnergySocEvidence(from, to, kwh, covered, maxOf(absentByVoltage, absentByEvents), vMin, vMax, balanceKwh, balanceMs)
    }

    /** Самая ранняя минута энергии с известным происхождением; null — нет. */
    fun earliestEnergyMinute(system: String): Long? = readableDatabase.rawQuery("SELECT MIN(ts) FROM energy_minute WHERE sys = ? AND q != 0", arrayOf(system)).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    /** Часовые агрегаты из минутных — для завершённых часов в [from]..[to]; среднее взвешено по покрытому времени. */
    fun rollHours(system: String, from: Long, to: Long) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO bucket (sys, series, res, ts, mn, mx, av, covered, n, q) " +
            "SELECT sys, series, $HOUR_MS, (ts / $HOUR_MS) * $HOUR_MS, MIN(mn), MAX(mx), SUM(av * covered) / SUM(covered), SUM(covered), SUM(n), MIN(q) " +
            "FROM bucket WHERE sys = ? AND res = $MINUTE_MS AND ts >= ? AND ts < ? AND covered > 0 GROUP BY series, ts / $HOUR_MS",
            arrayOf<Any>(system, from, to))
    }

    /** Время последней точки ряда; null — ряда ещё нет. */
    fun lastSample(system: String, series: String): Long? =
        readableDatabase.rawQuery("SELECT MAX(ts) FROM sample WHERE sys = ? AND series = ?", arrayOf(system, series)).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }

    /** Конец уже покрытого ряда: последняя точка или последняя минута (агрегаты бывают позже точек — EC-AUD-016). */
    fun coveredUntil(system: String, series: String): Long? {
        val minute = readableDatabase.rawQuery("SELECT MAX(ts + covered) FROM bucket WHERE sys = ? AND series = ? AND res = $MINUTE_MS", arrayOf(system, series)).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }
        return listOfNotNull(lastSample(system, series), minute).maxOrNull()
    }

    /**
     * Ряд для графика: до [maxPoints] точек, каждая — минимум, максимум и среднее своего отрезка. Слой выбирается по тому,
     * что есть за этот период (EC-AUD-029): точки (свежая неделя), минуты (35 дней), часы; старый короткий период, где
     * точек уже нет, берётся из минут или часов с их настоящим разрешением. У точки — слой и происхождение.
     */
    fun series(system: String, series: String, from: Long, to: Long, maxPoints: Int): List<Point> {
        val span = (to - from).coerceAtLeast(1)
        val step = (span / maxPoints.coerceAtLeast(10)).coerceAtLeast(1_000L)
        val db = readableDatabase
        fun oldest(table: String, extra: String) = db.rawQuery("SELECT MIN(ts) FROM $table WHERE sys = ? AND series = ? $extra", arrayOf(system, series)).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }
        val out = ArrayList<Point>()
        // Сначала грубые слои для начала периода, где тонких уже нет; затем тонкие — без наложения отрезков.
        var cursor = from
        val rawFrom = if (span <= 6 * HOUR_MS) oldest("sample", "") else null
        val minuteFrom = if (span <= 3 * DAY_MS || rawFrom != null) oldest("bucket", "AND res = $MINUTE_MS") else null
        fun buckets(res: Long, a: Long, b: Long, layer: String) {
            if (a >= b) return
            val group = step.coerceAtLeast(res)
            db.rawQuery("SELECT (ts / $group) * $group, MIN(mn), MAX(mx), SUM(av * covered) / SUM(covered), SUM(covered), MIN(q) FROM bucket " +
                "WHERE sys = ? AND series = ? AND res = $res AND ts >= ? AND ts < ? AND covered > 0 GROUP BY ts / $group ORDER BY 1",
                arrayOf(system, series, a.toString(), b.toString())).use { c ->
                while (c.moveToNext()) out += Point(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), c.getLong(4), layer, c.getInt(5))
            }
        }
        val fineStart = (rawFrom ?: minuteFrom ?: Long.MAX_VALUE).coerceAtLeast(from)
        if (rawFrom == null && minuteFrom == null) { buckets(HOUR_MS, from, to + 1, "hour"); return out }
        // Часы — до начала минут (или точек), минуты — до начала точек.
        val minuteStart = minuteFrom?.coerceAtLeast(from) ?: fineStart
        buckets(HOUR_MS, cursor, minuteStart - minuteStart % HOUR_MS, "hour")
        cursor = maxOf(cursor, minuteStart - minuteStart % HOUR_MS)
        if (rawFrom != null) {
            val rawStart = rawFrom.coerceAtLeast(from)
            buckets(MINUTE_MS, cursor, rawStart - rawStart % MINUTE_MS, "minute")
            db.rawQuery("SELECT (ts / $step) * $step, MIN(v), MAX(v), AVG(v), COUNT(*), MIN(q) FROM sample WHERE sys = ? AND series = ? AND ts >= ? AND ts <= ? " +
                "GROUP BY ts / $step ORDER BY 1", arrayOf(system, series, maxOf(cursor, rawStart - rawStart % MINUTE_MS).toString(), to.toString())).use { c ->
                while (c.moveToNext()) out += Point(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), step, "raw", c.getInt(5))
            }
        } else buckets(MINUTE_MS, cursor, to + 1, "minute")
        return out
    }

    /** Часовые агрегаты ряда с покрытием не меньше получаса: (начало часа UTC, среднее). Профиль собирает вызывающий по поясу HA. */
    fun hourlyBuckets(system: String, series: String, since: Long): List<Pair<Long, Double>> =
        readableDatabase.rawQuery("SELECT ts, av FROM bucket WHERE sys = ? AND series = ? AND res = $HOUR_MS AND ts >= ? AND covered >= ${HOUR_MS / 2} ORDER BY ts",
            arrayOf(system, series, since.toString())).use { c -> ArrayList<Pair<Long, Double>>().also { while (c.moveToNext()) it += c.getLong(0) to c.getDouble(1) } }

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
    /** Эпизод, открытый по ошибке (повтор уже записанного отключения), — убрать целиком. */
    fun dropEpisode(system: String, episode: String) {
        if (episode.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM event WHERE sys = ? AND episode = ?", arrayOf<Any>(system, episode))
    }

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
        db.delete("energy_minute", "sys = ? AND ts < ?", arrayOf(system, (now - keep.minuteDays * DAY_MS).toString()))
        db.delete("event", "sys = ? AND ts < ?", arrayOf(system, (now - keep.eventDays * DAY_MS).toString()))
    }

    /** Вся история одной энергосистемы (ряды, энергия, события, обученная ёмкость) — одной транзакцией (EC-AUD-018). */
    open fun clear(system: String) {
        val db = writableDatabase
        db.transaction { listOf("sample", "bucket", "energy", "energy_minute", "event", "kv").forEach { db.delete(it, "sys = ?", arrayOf(system)) } }
    }

    fun sizeBytes(): Long {
        fun pragma(name: String) = readableDatabase.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return pragma("page_count") * pragma("page_size")
    }

    /** Занятое данными: страницы без свободного списка. Освобождённые страницы база использует снова — файл не растёт. */
    fun usedBytes(): Long {
        fun pragma(name: String) = readableDatabase.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return (pragma("page_count") - pragma("freelist_count")).coerceAtLeast(0) * pragma("page_size")
    }

    /**
     * Общий предел размера базы (EC-AUD-027): пока занято больше [budgetBytes], удаляется самое старое — сначала точки,
     * потом минуты (и минутная энергия), потом часы — всех систем и серверов, включая забытые. Суточные итоги и журнал
     * остаются (они малы). Возвращает, сколько строк удалено.
     */
    fun enforceBudget(budgetBytes: Long, now: Long): Int {
        var removed = 0
        val db = writableDatabase
        val steps = listOf("sample" to "", "bucket" to "AND res = $MINUTE_MS", "energy_minute" to "", "bucket" to "AND res = $HOUR_MS")
        for ((table, extra) in steps) {
            var age = 30L
            while (usedBytes() > budgetBytes && age >= 0) {
                val cutoff = now - age * DAY_MS
                removed += db.delete(table, "ts < ? $extra".removeSuffix(" "), arrayOf(cutoff.toString()))
                age = if (age > 1) age / 2 else age - 1
            }
            if (usedBytes() <= budgetBytes) break
        }
        return removed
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
        // Точки — если они за этот период есть; старый короткий период, где точек уже нет, — минутами (EC-AUD-029).
        val hasRaw = span <= 2 * DAY_MS && db.rawQuery("SELECT 1 FROM sample WHERE sys = ? AND ts >= ? AND ts <= ? LIMIT 1",
            arrayOf(system, from.toString(), to.toString())).use { it.moveToFirst() }
        if (hasRaw) {
            db.rawQuery("SELECT ts, series, v, q FROM sample WHERE sys = ? AND ts >= ? AND ts <= ? ORDER BY ts, series", arrayOf(system, from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) {
                    val (name, unit) = label(c.getString(1))
                    out.write("${iso.format(java.util.Date(c.getLong(0)))};${c.getString(1)};${safe(name)};${number(c.getDouble(2))};;;$unit;" +
                        "${if (c.getInt(3) == 2) "home_assistant" else "panel"};;raw\n")
                    rows++
                }
            }
        } else {
            val minutesThere = db.rawQuery("SELECT 1 FROM bucket WHERE sys = ? AND res = $MINUTE_MS AND ts >= ? AND ts <= ? LIMIT 1",
                arrayOf(system, from.toString(), to.toString())).use { it.moveToFirst() }
            val res = if (span <= 40 * DAY_MS && minutesThere) MINUTE_MS else HOUR_MS
            db.rawQuery("SELECT ts, series, av, mn, mx, covered, q FROM bucket WHERE sys = ? AND res = $res AND ts >= ? AND ts <= ? ORDER BY ts, series",
                arrayOf(system, from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) {
                    val (name, unit) = label(c.getString(1))
                    out.write("${iso.format(java.util.Date(c.getLong(0)))};${c.getString(1)};${safe(name)};${number(c.getDouble(2))};${number(c.getDouble(3))};" +
                        "${number(c.getDouble(4))};$unit;${source(c.getInt(6))};${c.getLong(5) / 1000};${if (res == MINUTE_MS) "minute" else "hour"}\n")
                    rows++
                }
            }
        }
        out.flush()
        return rows
    }

    companion object {
        const val DB_NAME = "energy_center.db"
        const val VERSION = 2
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000L

        fun system(instance: String, systemId: String) = "$instance|$systemId"

        /** Происхождение агрегата для CSV (EC-AUD-029). */
        fun source(q: Int) = when (q) { 1 -> "panel"; 2 -> "home_assistant"; else -> "unknown_v1" }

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
    class Batch(val samples: List<EnergyStore.Sample>, val minutes: List<EnergyStore.Bucket>, val energy: List<EnergyStore.EnergyMinute>) {
        val isEmpty get() = samples.isEmpty() && minutes.isEmpty() && energy.isEmpty()
    }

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
    /** Энергия по (минута, ключ) нарастающим итогом в этом сегменте записи: в базу — заменой, повтор не удваивает. */
    private val energy = HashMap<Pair<Long, String>, Pair<Double, Long>>()
    /** Минуты, изменившиеся после прошлой выдачи. */
    private val energyChanged = HashSet<Pair<Long, String>>()
    /** Сегмент записи: эта память с момента создания или сброса. Другой сегмент той же минуты — другая часть минуты. */
    var segment: String = newSegment()
        private set
    /** Дальше этого момента энергия уже посчитана: часы, переведённые назад, тот же интервал не повторяют (EC-AUD-022). */
    private var integratedUntil = Long.MIN_VALUE
    /** Энергия за текущие сутки, кВт·ч: то, что уже в базе, плюс накопленное в памяти. */
    private val today = HashMap<String, Double>()
    /** Сколько каждой ещё открытой минуты уже отдано на запись: повторная загрузка суток не прибавляет это второй раз. */
    private val written = HashMap<Pair<Long, String>, Double>()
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

    /**
     * Итоги суток из базы — основа; к ним прибавляется только посчитанное этим сегментом сверх того, что было отдано на
     * запись до чтения ([writtenBefore] — снимок [writtenSnapshot] в момент постановки чтения в очередь): такая запись
     * уже в итогах. Повторная загрузка не удваивает (EC-AUD-017), и открытая минута после переподключения — тоже.
     */
    fun loadToday(day: Long, totals: Map<String, Double>, writtenBefore: Map<Pair<Long, String>, Double> = emptyMap()) {
        if (todayDay != day) { todayDay = day; today.clear() }
        val own = energy.filter { (k, _) -> dayOf(k.first) == day }.entries
            .groupBy({ it.key.second }, { (it.value.first - (writtenBefore[it.key] ?: 0.0)).coerceAtLeast(0.0) })
        today.clear()
        (totals.keys + own.keys).forEach { k -> today[k] = (totals[k] ?: 0.0) + (own[k]?.sum() ?: 0.0) }
    }

    fun today(key: String): Double? = today[key]
    fun writtenSnapshot(): Map<Pair<Long, String>, Double> = HashMap(written)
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
            // Часы назад: момент не отступает — интервал до прежнего максимума не будет посчитан второй раз.
            track.at = maxOf(ts, track.at, integratedUntil.takeIf { it != Long.MIN_VALUE } ?: ts)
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
    fun reset() {
        tracks.clear(); samples.clear(); minutes.clear(); energy.clear(); energyChanged.clear(); written.clear(); today.clear(); todayDay = Long.MIN_VALUE
        integratedUntil = Long.MIN_VALUE; segment = newSegment()
    }

    /** Связь потеряна: значения больше не действуют, пока не придут новые. */
    fun breakAll(ts: Long) {
        tick(ts)
        tracks.values.forEach { it.known = false }
    }

    /** Прежнее значение действует от [Track.at] до [ts] — не дольше [MAX_HOLD_MS]; минуты закрываются по границам. */
    private fun advance(series: Series, track: Track, ts: Long) {
        if (!track.known || ts <= track.at) return
        if (ts > integratedUntil) integratedUntil = ts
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
        if (key in counted) return   // этот ключ считает накопительный счётчик — один интервал одним способом (EC-AUD-028)
        val kwh = kotlin.math.abs(watts) * dt / 3_600_000.0 / 1_000.0
        val day = dayOf(from)
        val slot = minuteOf(from) to key
        val had = energy[slot]
        energy[slot] = ((had?.first ?: 0.0) + kwh) to ((had?.second ?: 0L) + dt)
        energyChanged += slot
        if (day != todayDay) { todayDay = day; today.clear() }
        today[key] = (today[key] ?: 0.0) + kwh
    }

    /** Ключи энергии, которые считает накопительный счётчик HA: интеграл мощности их не трогает. */
    var counted: Set<String> = emptySet()

    /** Прибавка накопительного счётчика за минуту [ts] (кВт·ч) — в тот же учёт минут, что и интеграл. */
    fun addCounter(key: String, ts: Long, kwh: Double, covered: Long) {
        if (kwh <= 0 || !kwh.isFinite()) return
        val slot = minuteOf(ts) to key
        val had = energy[slot]
        energy[slot] = ((had?.first ?: 0.0) + kwh) to ((had?.second ?: 0L) + covered)
        energyChanged += slot
        val day = dayOf(ts)
        if (day != todayDay) { todayDay = day; today.clear() }
        today[key] = (today[key] ?: 0.0) + kwh
    }

    /** Закрыть начатые минуты (конец восстановленного отрезка): недописанное тоже попадает в базу. */
    fun flushOpenMinutes() = SERIES.forEach { series -> tracks[series.key]?.let { closeMinute(series, it) } }

    /**
     * Готовое к записи. Энергия — нарастающий итог изменившихся минут этого сегмента (запись заменяет строку); закрытые
     * минуты после выдачи забываются, текущая остаётся и дописывается дальше.
     */
    fun drain(): Batch {
        val open = if (integratedUntil == Long.MIN_VALUE) Long.MIN_VALUE else minuteOf(integratedUntil)
        val energyOut = energyChanged.mapNotNull { slot ->
            energy[slot]?.let { (kwh, covered) ->
                val day = dayOf(slot.first)
                EnergyStore.EnergyMinute(slot.second, slot.first, kwh, covered, day, nextDay(day), segment)
            }
        }
        val batch = Batch(ArrayList(samples), ArrayList(minutes), energyOut)
        samples.clear(); minutes.clear(); energyChanged.clear()
        energyOut.forEach { written[it.ts to it.key] = it.kwh }
        energy.keys.removeAll { it.first < open }
        written.keys.removeAll { it.first < open }
        return batch
    }

    /** Пачка не записалась: вернуть её в очередь (энергия — нарастающим итогом, повтор безопасен). */
    fun requeue(batch: Batch, limit: Int = MAX_PENDING) {
        if (samples.size + minutes.size >= limit) return
        samples.addAll(0, batch.samples.take(limit / 2)); minutes.addAll(0, batch.minutes.take(limit / 2))
        batch.energy.forEach { e ->
            val slot = e.ts to e.key
            if (!energy.containsKey(slot)) energy[slot] = e.kwh to e.covered
            if (written[slot] == e.kwh) written.remove(slot)
            energyChanged += slot
        }
    }

    /** Начало следующих суток после [day] (сутки бывают по 23 и 25 часов). */
    fun nextDay(day: Long): Long = dayOf(day + EnergyStore.DAY_MS + 2 * EnergyStore.HOUR_MS).let { if (it > day) it else day + EnergyStore.DAY_MS }

    val pending get() = samples.size + minutes.size + energyChanged.size

    class Series(val key: String, val title: String, val unit: String, val epsilon: Double, val positive: String? = null, val negative: String? = null)

    companion object {
        const val MIN_WRITE_MS = 5_000L
        /** Не записанное из-за ошибки базы держится в памяти не больше стольких точек и минут (EC-AUD-019). */
        const val MAX_PENDING = 20_000
        fun newSegment(): String = java.lang.Long.toString(System.nanoTime() xor java.util.UUID.randomUUID().mostSignificantBits, 36)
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
