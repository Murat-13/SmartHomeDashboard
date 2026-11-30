package com.example.smarthomedashboard

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.TimeZone
import java.util.concurrent.Executor

/**
 * Аудит «Энергоцентра», этап E: целостность истории. Повтор пачки и восстановление из HA не меняют сутки, своё главнее
 * восстановленного, часы назад не повторяют энергию, сутки 23/25 ч, ошибка записи не теряет пачку, очистка атомарна,
 * предел размера и миграция v1 → v2 без потерь. Только синтетические базы.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterAuditETest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val stores = ArrayList<EnergyStore>()
    private val utc: (Long) -> Long = { 0L }
    private val minute = 60_000L
    private val hour = 3_600_000L

    @After fun close() { stores.forEach { it.close() }; PanelAlerts.enabled = true }
    private fun store(name: String? = null) = EnergyStore(context, name).also { stores += it }

    private fun feed(r: EnergyRecorder, series: String, watts: Double, from: Long, to: Long) {
        var t = from
        while (t < to) { r.record(mapOf(series to watts), t); t += 30_000L }
        r.tick(to)
    }

    @Test fun replayedBatchAndOverlappingBackfillDoNotChangeDayTotal() {
        val db = store()
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 3_000.0, 0, hour)
        val batch = r.drain()
        db.write("A|main", batch.samples, batch.minutes, batch.energy)
        db.write("A|main", batch.samples, batch.minutes, batch.energy)   // повтор той же пачки (перезапуск, повтор после ошибки)
        assertEquals(3.0, db.energy("A|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
        // Восстановление из HA за тот же час (и чуть дальше): своё главнее, сутки не меняются за перекрытие.
        val restored = EnergyRecorder(utc)
        feed(restored, EnergyRecorder.PV, 5_000.0, 0, hour + 10 * minute)
        val rb = restored.drain()
        db.write("A|main", rb.samples.map { it.copy(restored = true) }, rb.minutes, rb.energy, restored = true)
        db.write("A|main", rb.samples.map { it.copy(restored = true) }, rb.minutes, rb.energy, restored = true)
        assertEquals("3 кВт·ч своих + 10 мин восстановленных по 5 кВт", 3.0 + 5.0 / 6, db.energy("A|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
        // Минута, где своё покрытие 45 с, не заменяется восстановленным отрезком.
        val points = db.series("A|main", EnergyRecorder.PV, 0, hour - 1, 60)
        assertTrue(points.all { kotlin.math.abs(it.avg - 3_000.0) < 1e-6 })
    }

    @Test fun localDataDisplacesRestoredMinute() {
        val db = store()
        val restored = EnergyRecorder(utc)
        feed(restored, EnergyRecorder.PV, 5_000.0, 0, 10 * minute)
        val rb = restored.drain()
        db.write("A|main", emptyList(), rb.minutes, rb.energy, restored = true)
        val local = EnergyRecorder(utc)
        feed(local, EnergyRecorder.PV, 1_000.0, 0, 10 * minute)
        val lb = local.drain()
        db.write("A|main", emptyList(), lb.minutes, lb.energy)
        assertEquals(1.0 / 6, db.energy("A|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
    }

    @Test fun partialMinuteIsRewrittenNotAddedAcrossFlushes() {
        val db = store()
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 6_000.0, 0, 30_000L)   // полминуты
        val first = r.drain()
        db.write("A|main", first.samples, first.minutes, first.energy)
        feed(r, EnergyRecorder.PV, 6_000.0, 30_000L, 2 * minute)
        val second = r.drain()
        db.write("A|main", second.samples, second.minutes, second.energy)
        assertEquals(0.2, db.energy("A|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
        // Новая сессия той же минуты (перезапуск) — другая часть минуты, прибавляется, а не заменяет.
        val restart = EnergyRecorder(utc)
        feed(restart, EnergyRecorder.PV, 6_000.0, 2 * minute, 3 * minute)
        val third = restart.drain()
        db.write("A|main", third.samples, third.minutes, third.energy)
        assertEquals(0.3, db.energy("A|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
    }

    @Test fun clockBackDoesNotRepeatEnergy() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.HOUSE, 1_000.0, 0, hour)
        // Часы перевели на полчаса назад и прошёл ещё час по стене: первые полчаса уже посчитаны.
        feed(r, EnergyRecorder.HOUSE, 1_000.0, hour - 30 * minute, 2 * hour - 30 * minute)
        assertEquals(1.5, r.drain().energy.sumOf { it.kwh }, 0.02)
    }

    @Test fun daysOfTwentyThreeAndTwentyFiveHours() {
        val berlin = TimeZone.getTimeZone("Europe/Berlin")
        val r = EnergyRecorder({ berlin.getOffset(it).toLong() })
        val spring = r.dayOf(1_711_846_800_000L)   // 31.03.2024 01:00 UTC — день перевода вперёд
        assertEquals(23 * hour, r.nextDay(spring) - spring)
        val autumn = r.dayOf(1_729_990_800_000L)   // 27.10.2024 — назад
        assertEquals(25 * hour, r.nextDay(autumn) - autumn)
        // Энергия в 25-часовых сутках относится к ним целиком (полуоткрытый интервал).
        val db = store()
        val rec = EnergyRecorder({ berlin.getOffset(it).toLong() })
        feed(rec, EnergyRecorder.PV, 1_000.0, autumn, r.nextDay(autumn))
        val b = rec.drain()
        db.write("A|main", emptyList(), emptyList(), b.energy)
        assertEquals(25.0, db.energy("A|main", autumn, autumn).getValue(EnergyRecorder.E_PV).first, 0.02)
        assertTrue(db.energy("A|main", r.nextDay(autumn), r.nextDay(autumn)).isEmpty())
    }

    @Test fun migrationFromVersionOneKeepsDataAndMarksItsOrigin() {
        val name = "energy_v1_test.db"
        context.deleteDatabase(name)
        val v1 = object : android.database.sqlite.SQLiteOpenHelper(context, name, null, 1) {
            override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
                db.execSQL("CREATE TABLE sample (sys TEXT NOT NULL, series TEXT NOT NULL, ts INTEGER NOT NULL, v REAL NOT NULL, q INTEGER NOT NULL, PRIMARY KEY(sys, series, ts)) WITHOUT ROWID")
                db.execSQL("CREATE TABLE bucket (sys TEXT NOT NULL, series TEXT NOT NULL, res INTEGER NOT NULL, ts INTEGER NOT NULL, mn REAL NOT NULL, mx REAL NOT NULL, av REAL NOT NULL, covered INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(sys, series, res, ts)) WITHOUT ROWID")
                db.execSQL("CREATE TABLE energy (sys TEXT NOT NULL, day INTEGER NOT NULL, k TEXT NOT NULL, kwh REAL NOT NULL, covered INTEGER NOT NULL, PRIMARY KEY(sys, day, k)) WITHOUT ROWID")
                db.execSQL("CREATE TABLE event (id INTEGER PRIMARY KEY AUTOINCREMENT, sys TEXT NOT NULL, ts INTEGER NOT NULL, type TEXT NOT NULL, severity INTEGER NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, episode TEXT NOT NULL, end_ts INTEGER)")
                db.execSQL("CREATE INDEX event_sys_ts ON event (sys, ts)")
                db.execSQL("CREATE TABLE kv (sys TEXT NOT NULL, k TEXT NOT NULL, v TEXT NOT NULL, PRIMARY KEY(sys, k)) WITHOUT ROWID")
                db.execSQL("INSERT INTO energy VALUES ('A|main', 0, 'pv', 12.5, 3600000)")
                db.execSQL("INSERT INTO bucket VALUES ('A|main', 'pv', 60000, 0, 1, 2, 1.5, 60000, 4)")
            }
            override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, o: Int, n: Int) = Unit
        }
        v1.writableDatabase.close(); v1.close()
        val db = store(name)
        assertEquals("прежний итог суток сохранён", 12.5, db.energy("A|main", 0, 0).getValue("pv").first, 1e-9)
        assertEquals(listOf("unknown_v1"), db.series("A|main", "pv", 0, minute, 10).map { EnergyStore.source(it.quality) })
        // Новая запись того же дня складывается с перенесённым итогом, а не заменяет его.
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 1_000.0, 2 * hour, 3 * hour)
        val b = r.drain()
        db.write("A|main", b.samples, b.minutes, b.energy)
        assertEquals(13.5, db.energy("A|main", 0, 0).getValue("pv").first, 1e-6)
        // Минутная энергия «до версии 2» в точные интервалы не попадает (её точность не доказана).
        assertEquals(1.0, db.energyBetween("A|main", 0, 86_400_000L).getValue("pv").first, 1e-6)
    }

    @Test fun graphUsesLayerThatHasDataAndKeepsProvenance() {
        val db = store()
        val now = 400L * 86_400_000L
        // Год назад остались только часы; свежие — точки.
        val old = now - 300L * 86_400_000L
        db.writableDatabase.execSQL("INSERT INTO bucket (sys, series, res, ts, mn, mx, av, covered, n, q) VALUES ('A|main', 'pv', $hour, $old, 1, 3, 2, $hour, 60, 1)")
        val oldHour = db.series("A|main", "pv", old, old + hour, 60)
        assertEquals(listOf("hour"), oldHour.map { it.layer }.distinct())
        assertEquals(2.0, oldHour.single().avg, 1e-9)
        db.write("A|main", listOf(EnergyStore.Sample("pv", now - minute, 500.0)), emptyList(), emptyList())
        assertEquals(listOf("raw"), db.series("A|main", "pv", now - hour, now, 60).map { it.layer }.distinct())
    }

    @Test fun budgetIsEnforcedAndSizeIsMeasured() {
        val db = store()
        val day = 86_400_000L
        // Худший случай одной системы за сутки: 9 рядов точек раз в 5 с, минуты 9 рядов, минутная энергия 6 ключей.
        val samples = ArrayList<EnergyStore.Sample>()
        val buckets = ArrayList<EnergyStore.Bucket>()
        val energy = ArrayList<EnergyStore.EnergyMinute>()
        val series = EnergyRecorder.SERIES.map { it.key }
        var t = 0L
        while (t < day) { series.forEach { samples += EnergyStore.Sample(it, t, 1234.5 + t % 7) }; t += 5_000L }
        var m = 0L
        while (m < day) {
            series.forEach { buckets += EnergyStore.Bucket(it, m, 1.0, 2.0, 1.5, minute, 12) }
            EnergyRecorder.ENERGY.keys.forEach { energy += EnergyStore.EnergyMinute(it, m, 0.01, minute, 0, day, "s") }
            m += minute
        }
        db.write("A|main", samples, buckets, energy)
        val perDay = db.usedBytes()
        println("Энергоцентр: база за сутки худшего случая одной системы ≈ ${perDay / 1024} КБ (${samples.size} точек, ${buckets.size} минут, ${energy.size} минут энергии)")
        assertTrue("сутки худшего случая — меньше 20 МБ", perDay < 20L * 1_048_576)
        // Предел меньше занятого — удаляется старое, итоги суток остаются.
        val budget = perDay / 4
        db.enforceBudget(budget, day * 40)
        assertTrue("занято ${db.usedBytes()} > предела $budget", db.usedBytes() <= budget)
        assertEquals(EnergyRecorder.ENERGY.size, db.energy("A|main", 0, 0).size)
    }

    // ---- Хаб: ошибка записи, очистка, счётчики (EC-AUD-018, 019, 028) ----

    private class Failing(context: android.content.Context) : EnergyStore(context, null) {
        var failWrites = 0
        var failClear = false
        override fun write(system: String, samples: List<Sample>, minutes: List<Bucket>, energy: List<EnergyMinute>, restored: Boolean) {
            if (failWrites > 0) { failWrites--; throw android.database.sqlite.SQLiteFullException("synthetic") }
            super.write(system, samples, minutes, energy, restored)
        }
        override fun clear(system: String) { if (failClear) throw android.database.sqlite.SQLiteException("synthetic"); super.clear(system) }
    }

    private class Inputs(val values: MutableMap<String, String>) : EnergyInputs {
        override val connected = true
        override val synced = true
        override fun state(id: String) = values[id]
        override fun attributes(id: String): JSONObject? = null
        override fun stale(id: String) = false
    }

    private fun hub(db: EnergyStore, inputs: EnergyInputs, clock: LongArray) = EnergyHub().apply {
        io = Executor { it.run() }
        this.clock = { clock[0] }; wallClock = { clock[1] }
        this.inputs = { inputs }
        EnergyHub::class.java.getDeclaredField("store").apply { isAccessible = true }.set(this, db)
        attach(context)
        zone = TimeZone.getTimeZone("UTC")
    }

    private fun config() = EnergyConfig().let { c -> c.copy(roles = mapOf(EnergyRoles.PV_POWER to EnergyConfig.Role(EnergyRoles.PV_POWER, listOf(EnergyConfig.Source("s.pv"))),
        EnergyRoles.GRID_IMPORT to EnergyConfig.Role(EnergyRoles.GRID_IMPORT, listOf(EnergyConfig.Source("s.import"))),
        EnergyRoles.GRID_POWER to EnergyConfig.Role(EnergyRoles.GRID_POWER, listOf(EnergyConfig.Source("s.grid"))))) }

    private fun run(h: EnergyHub, clock: LongArray, seconds: Int, step: (Int) -> Unit = {}) {
        repeat(seconds / 10) { i -> clock[0] += 10_000; clock[1] += 10_000; step(i); h.find("main")?.let(h::process); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun writeFailureKeepsBatchAndIsVisibleUntilItSucceeds() {
        PanelAlerts.enabled = false
        val db = Failing(context).also { stores += it }
        val values = mutableMapOf("s.pv" to "3000", "s.grid" to "0", "s.import" to "10")
        val clock = longArrayOf(1_000_000L, 20 * 86_400_000L)
        val h = hub(db, Inputs(values), clock)
        h.setInstance("A"); h.setConfigs(listOf(config()))
        run(h, clock, 10)   // первая запись (только начальная точка) — успешно
        db.failWrites = 1
        run(h, clock, 30)   // вторая — с энергией за 30 с — с ошибкой
        assertNotNull("ошибка записи видна", h.find("main")!!.storageProblem)
        run(h, clock, 40)
        assertNull("следующая запись прошла — пометка снята", h.find("main")!!.storageProblem)
        val ns = EnergyStore.system("A", "main")
        val day = EnergyRecorder(utc).dayOf(clock[1])
        h.release()
        assertEquals("пачка с ошибкой не потерялась: 70 с по 3 кВт", 3.0 * 70 / 3600, db.energy(ns, day, day).getValue(EnergyRecorder.E_PV).first, 0.003)
    }

    @Test fun clearIsAtomicAndReportsFailure() {
        PanelAlerts.enabled = false
        val db = Failing(context).also { stores += it }
        val clock = longArrayOf(1_000_000L, 20 * 86_400_000L)
        val h = hub(db, Inputs(mutableMapOf("s.pv" to "3000", "s.grid" to "0")), clock)
        h.setInstance("A"); h.setConfigs(listOf(config()))
        run(h, clock, 60)
        h.release()
        val ns = EnergyStore.system("A", "main")
        assertNotNull(db.lastSample(ns, EnergyRecorder.PV))
        db.failClear = true
        var result: Boolean? = null
        h.clearHistory("main") { result = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, result)
        assertNotNull("неудача видна", h.find("main")!!.storageProblem)
        assertNotNull("ничего не удалено частично", db.lastSample(ns, EnergyRecorder.PV))
        db.failClear = false
        h.clearHistory("main") { result = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(true, result)
        assertNull(db.lastSample(ns, EnergyRecorder.PV))
        assertTrue(db.energy(ns, 0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun counterOwnsItsKeyAndResetIsNotEnergy() {
        PanelAlerts.enabled = false
        val db = store()
        val values = mutableMapOf("s.pv" to "0", "s.grid" to "5000", "s.import" to "100.0")
        val clock = longArrayOf(1_000_000L, 20 * 86_400_000L)
        val h = hub(db, Inputs(values), clock)
        h.setInstance("A"); h.setConfigs(listOf(config()))
        run(h, clock, 600) { i -> values["s.import"] = (100.0 + (i + 1) * 0.01).toString() }   // счётчик: +0,01 кВт·ч каждые 10 с
        // Сброс счётчика (новый прибор) — не энергия.
        values["s.import"] = "0.5"
        run(h, clock, 10)
        h.release()
        val ns = EnergyStore.system("A", "main")
        val day = EnergyRecorder(utc).dayOf(clock[1])
        val imported = db.energy(ns, day, day).getValue(EnergyRecorder.E_IMPORT).first
        assertEquals("по счётчику, а не интегралом 5 кВт × 10 мин (0,83 кВт·ч)", 0.59, imported, 0.02)
    }
}
