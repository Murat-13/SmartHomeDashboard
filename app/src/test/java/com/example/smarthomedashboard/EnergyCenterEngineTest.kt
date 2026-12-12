package com.example.smarthomedashboard

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.StringWriter
import java.util.TimeZone
import java.util.concurrent.Executor

// «Энергоцентр»: история и энергия, оценка АКБ, оповещения, команды, автоматика, прогноз и их общий владелец EnergyHub.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterEngineTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val stores = ArrayList<EnergyStore>()

    @After fun close() {
        stores.forEach { it.close() }
        PanelAlerts.enabled = true
    }

    private fun store() = EnergyStore(context, null).also { stores += it }
    private val utc: (Long) -> Long = { 0L }
    private val hour = 3_600_000L
    private val minute = 60_000L

    /** Показания каждые 30 с, как это делает [EnergyHub]: значение «держится», пока есть связь. */
    private fun feed(recorder: EnergyRecorder, series: String, value: Double?, from: Long, to: Long) {
        var t = from
        while (t < to) { recorder.record(mapOf(series to value), t); t += 30_000L }
        recorder.tick(to)
    }

    // ---- Энергия и история ----

    @Test fun oneKilowattForOneHourIsOneKilowattHour() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 1_000.0, 0, hour)
        assertEquals(1.0, r.today(EnergyRecorder.E_PV)!!, 1e-9)
        val batch = r.drain()
        assertEquals(60, batch.minutes.size)
        assertTrue(batch.minutes.all { it.covered == minute && kotlin.math.abs(it.avg - 1_000.0) < 1e-9 })
        assertEquals(1.0, batch.energy.sumOf { it.kwh }, 1e-9)
    }

    @Test fun stepPowerIntegratesPerSegment() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.HOUSE, 1_000.0, 0, hour / 2)
        feed(r, EnergyRecorder.HOUSE, 2_000.0, hour / 2, hour)
        assertEquals(1.5, r.today(EnergyRecorder.E_HOUSE)!!, 1e-9)
    }

    @Test fun signedPowerIsSplitIntoImportAndExportChargeAndDischarge() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.GRID, -1_000.0, 0, hour / 2)
        feed(r, EnergyRecorder.GRID, 1_000.0, hour / 2, hour)
        feed(r, EnergyRecorder.BATTERY, 600.0, hour, 2 * hour)
        feed(r, EnergyRecorder.BATTERY, -300.0, 2 * hour, 3 * hour)
        assertEquals(0.5, r.today(EnergyRecorder.E_EXPORT)!!, 1e-9)
        assertEquals(0.5, r.today(EnergyRecorder.E_IMPORT)!!, 1e-9)
        assertEquals(0.6, r.today(EnergyRecorder.E_CHARGE)!!, 1e-9)
        assertEquals(0.3, r.today(EnergyRecorder.E_DISCHARGE)!!, 1e-9)
    }

    @Test fun gapsAreNotIntegratedOrBridged() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 2_000.0, 0, 10 * minute)
        // Связь пропала на час: энергия за это время не достраивается.
        r.breakAll(10 * minute)
        feed(r, EnergyRecorder.PV, 2_000.0, 70 * minute, 80 * minute)
        assertEquals(2.0 * 20 / 60, r.today(EnergyRecorder.E_PV)!!, 1e-9)
        val minutes = r.drain().minutes.map { it.start }
        assertTrue(minutes.none { it in 11 * minute until 70 * minute })
        // Показание не обновлялось дольше предела — тоже пробел, без «вечной» прямой.
        val silent = EnergyRecorder(utc)
        silent.record(mapOf(EnergyRecorder.PV to 1_000.0), 0)
        silent.tick(hour)
        assertEquals(1.0 * EnergyRecorder.MAX_HOLD_MS / hour, silent.today(EnergyRecorder.E_PV)!!, 1e-9)
        // Неизвестное значение рвёт ряд, а не становится нулём.
        val unknown = EnergyRecorder(utc)
        feed(unknown, EnergyRecorder.HOUSE, 1_000.0, 0, 30 * minute)
        feed(unknown, EnergyRecorder.HOUSE, null, 30 * minute, hour)
        assertEquals(0.5, unknown.today(EnergyRecorder.E_HOUSE)!!, 1e-9)
    }

    @Test fun measuredZeroIsRecordedAsZero() {
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.GRID, 0.0, 0, 10 * minute)
        val batch = r.drain()
        assertTrue(batch.samples.any { it.series == EnergyRecorder.GRID && it.value == 0.0 })
        assertEquals(10, batch.minutes.count { it.series == EnergyRecorder.GRID && it.avg == 0.0 })
    }

    @Test fun calendarDaysFollowLocalTimeIncludingDst() {
        val zone = TimeZone.getTimeZone("Europe/Berlin")
        val r = EnergyRecorder({ zone.getOffset(it).toLong() })
        // 29.03.2026 в Берлине 23 часа (переход на летнее время), 25.10.2026 — 25 часов.
        fun day(y: Int, m: Int, d: Int) = java.util.GregorianCalendar(zone).apply { clear(); set(y, m - 1, d) }.timeInMillis
        assertEquals(day(2026, 3, 29), r.dayOf(day(2026, 3, 29) + 5 * hour))
        assertEquals(23 * hour, day(2026, 3, 30) - day(2026, 3, 29))
        assertEquals(day(2026, 3, 30), r.dayOf(day(2026, 3, 29) + 23 * hour))
        assertEquals(25 * hour, day(2026, 10, 26) - day(2026, 10, 25))
        assertEquals(day(2026, 10, 25), r.dayOf(day(2026, 10, 25) + 24 * hour + 30 * minute))
        // Сутки с 23 часами дают 23 кВт·ч при 1 кВт — без пропуска и удвоения.
        val start = day(2026, 3, 29)
        feed(r, EnergyRecorder.HOUSE, 1_000.0, start, start + 23 * hour)
        assertEquals(setOf(start), r.drain().energy.map { it.day }.toSet())
    }

    @Test fun storeKeepsSystemsApartDeduplicatesAndAggregates() {
        val db = store()
        val r = EnergyRecorder(utc)
        feed(r, EnergyRecorder.PV, 1_500.0, 0, 3 * hour)
        val batch = r.drain()
        db.write("ha1|main", batch.samples, batch.minutes, batch.energy)
        db.write("ha1|main", batch.samples, batch.minutes, emptyList())   // повтор той же пачки точек не удваивает ряд
        assertEquals(4.5, db.energy("ha1|main", 0, 0).getValue(EnergyRecorder.E_PV).first, 1e-9)
        assertTrue(db.energy("ha2|main", 0, 0).isEmpty())
        assertTrue(db.series("ha2|main", EnergyRecorder.PV, 0, 3 * hour, 100).isEmpty())
        val points = db.series("ha1|main", EnergyRecorder.PV, 0, 3 * hour, 60)
        assertTrue(points.isNotEmpty() && points.size <= 181 && points.all { kotlin.math.abs(it.avg - 1_500.0) < 1e-6 })
        db.rollHours("ha1|main", 0, 3 * hour)
        val week = db.series("ha1|main", EnergyRecorder.PV, 0, 5 * EnergyStore.DAY_MS, 200)
        assertEquals(3, week.size)
        assertEquals(hour, week[0].covered)
        assertEquals(0L, db.earliest("ha1|main"))
        assertEquals(mapOf(0 to (1_500.0 to 1), 1 to (1_500.0 to 1), 2 to (1_500.0 to 1)), db.hourlyProfile("ha1|main", EnergyRecorder.PV, 0, 0))
        // Восстановленное из HA не затирает собственные точки.
        db.write("ha1|main", listOf(EnergyStore.Sample(EnergyRecorder.PV, 0, 9_999.0, restored = true)), emptyList(), emptyList())
        assertEquals(1_500.0, db.series("ha1|main", EnergyRecorder.PV, 0, 1_000, 10).first().avg, 1e-9)
    }

    @Test fun retentionRemovesOnlyOldRowsOfThatSystem() {
        val db = store()
        val now = 400 * EnergyStore.DAY_MS
        fun fill(system: String) {
            db.write(system, listOf(EnergyStore.Sample("pv", now - 10 * EnergyStore.DAY_MS, 1.0), EnergyStore.Sample("pv", now - hour, 2.0)),
                listOf(EnergyStore.Bucket("pv", now - 40 * EnergyStore.DAY_MS, 1.0, 1.0, 1.0, minute, 1), EnergyStore.Bucket("pv", now - hour, 2.0, 2.0, 2.0, minute, 1)), emptyList())
            db.addEvent(system, now - 400 * EnergyStore.DAY_MS, "x", 0, "старое", "")
            db.addEvent(system, now - hour, "x", 0, "новое", "")
        }
        fill("a|main"); fill("b|main")
        db.retain("a|main", now, EnergyConfig.Retention())
        assertEquals(listOf("новое"), db.events("a|main", 0, Long.MAX_VALUE, 10).map { it.title })
        assertEquals(1, db.series("a|main", "pv", now - 2 * hour, now, 100).size)
        assertEquals(2, db.events("b|main", 0, Long.MAX_VALUE, 10).size)
        db.clear("b|main")
        assertTrue(db.events("b|main", 0, Long.MAX_VALUE, 10).isEmpty())
        assertEquals(1, db.events("a|main", 0, Long.MAX_VALUE, 10).size)
        assertTrue(db.sizeBytes() > 0)
    }

    @Test fun journalPairsOutageWithItsEndAndSurvivesRestart() {
        val db = store()
        db.addEvent("s", 1_000, "grid_lost", 2, "Внешняя сеть пропала", "", "grid:1000")
        assertEquals(1_000L, db.openEpisode("s", "grid_lost")!!.ts)
        db.closeEpisode("s", "grid:1000", 61_000)
        assertNull(db.openEpisode("s", "grid_lost"))
        assertEquals(61_000L, db.events("s", 0, Long.MAX_VALUE, 5).single().endTs)
        assertTrue(db.events("s", 2, Long.MAX_VALUE, 5).isNotEmpty() && db.events("s", 3, Long.MAX_VALUE, 5).isEmpty())
        db.put("s", "k", "v"); assertEquals("v", db.get("s", "k")); db.put("s", "k", null); assertNull(db.get("s", "k"))
    }

    @Test fun csvIsStreamedWithHeaderAndFormulaProtection() {
        val db = store()
        db.write("s", listOf(EnergyStore.Sample("pv", 0, 1234.5), EnergyStore.Sample("grid", 1_000, -20.0, restored = true)), emptyList(), emptyList())
        val out = StringWriter()
        val rows = db.exportCsv("s", 0, hour, out) { series -> (if (series == "pv") "=СУММ(A1)" else "Сеть; дом") to "Вт" }
        val lines = out.toString().trim().lines()
        assertEquals(2, rows)
        assertEquals("timestamp;series;name;value;min;max;unit;source;coverage_s;aggregation", lines[0])
        assertEquals("1970-01-01T00:00:00Z;pv;'=СУММ(A1);1234.5;;;Вт;panel;;raw", lines[1])
        assertEquals("1970-01-01T00:00:01Z;grid;Сеть, дом;-20;;;Вт;home_assistant;;raw", lines[2])
        assertEquals("'+7", EnergyStore.safe("+7")); assertEquals("'@x", EnergyStore.safe("@x")); assertEquals("ok", EnergyStore.safe("ok"))
    }

    // ---- Оценка АКБ ----

    private val rules = EnergyConfig.BatteryRules()

    /** Разряд или заряд ровной мощностью: заряд BMS меняется по [capacity] кВт·ч. */
    private fun run(est: EnergyBatteryEstimator, fromSoc: Double, toSoc: Double, watts: Double, capacity: Double, start: Long, eta: Double = 1.0): Long {
        val kwh = capacity * kotlin.math.abs(toSoc - fromSoc) / 100.0 * (if (watts < 0) eta else 1 / eta)
        val duration = (kwh / (kotlin.math.abs(watts) / 1_000.0) * hour).toLong()
        var t = 0L
        while (t <= duration) {
            est.update(fromSoc + (toSoc - fromSoc) * t / duration, watts, start + t)
            t += minute
        }
        est.update(toSoc, 0.0, start + duration + minute)
        return start + duration + 2 * minute
    }

    @Test fun capacityCandidatesFromSpecification() {
        // 6 кВт·ч разряда за 40 пунктов — 15 кВт·ч; при КПД разряда 0,95 во внутренней модели — 15,789 кВт·ч.
        val terminal = EnergyBatteryEstimator(15.0, rules.copy(estimation = EnergyConfig.Estimation.ADAPTIVE))
        run(terminal, 80.0, 40.0, -1_500.0, 15.0, 0)
        assertEquals(15.0, terminal.learnedKwh!!, 0.2)
        val internal = EnergyBatteryEstimator(15.0, rules.copy(etaDischarge = 0.95))
        assertTrue(internal.accept(6.0 / 0.95 / 0.4, 0))
        assertEquals(15.789, internal.learnedKwh!!, 1e-3)
    }

    @Test fun learningNeedsWideCleanWindowsAndRejectsOutliers() {
        val est = EnergyBatteryEstimator(15.0, rules)
        // Узкий участок (10 пунктов) ничему не учит.
        run(est, 60.0, 50.0, -1_000.0, 12.0, 0)
        assertNull(est.learnedKwh)
        // Участок с разрывом данных бракуется.
        est.update(80.0, -1_500.0, 10 * hour); est.update(70.0, -1_500.0, 10 * hour + 30 * minute); est.update(40.0, -1_500.0, 14 * hour); est.update(40.0, 0.0, 14 * hour + minute)
        assertNull(est.learnedKwh)
        // Неправдоподобный кандидат (вдвое больше паспорта) отбрасывается; правдоподобные принимаются.
        assertFalse(est.accept(31.0, 0)); assertFalse(est.accept(5.0, 0)); assertFalse(est.accept(Double.NaN, 0))
        assertTrue(est.accept(13.0, 1)); assertTrue(est.accept(13.4, 2)); assertTrue(est.accept(12.8, 3))
        assertEquals(3, est.windows)
        assertEquals(13.0, est.learnedKwh!!, 1e-9)
        // Одна странная серия после этого оценку резко не меняет: выброс — мимо, близкое — плавно.
        assertFalse(est.accept(7.0, 4))
        assertTrue(est.accept(14.0, 5))
        assertEquals(13.15, est.learnedKwh!!, 1e-9)
        assertEquals(13.15 / 15 * 100, est.sohEstimate!!, 1e-9)
    }

    @Test fun learnedStateSurvivesRestartButNotBatteryChange() {
        val est = EnergyBatteryEstimator(15.0, rules)
        est.accept(13.0, 1); est.accept(13.2, 2)
        val saved = est.save()
        val same = EnergyBatteryEstimator.restore(saved, 15.0, rules)
        assertEquals(est.learnedKwh, same.learnedKwh)
        assertEquals(2, same.windows)
        assertNull("другая паспортная ёмкость — обучение не переносится", EnergyBatteryEstimator.restore(saved, 20.0, rules).learnedKwh)
        assertNull(EnergyBatteryEstimator.restore("мусор", 15.0, rules).learnedKwh)
        est.reset()
        assertNull(est.learnedKwh); assertEquals(0, est.windows)
    }

    @Test fun threeEstimationModes() {
        val soc = EnergyBatteryEstimator(15.0, rules.copy(estimation = EnergyConfig.Estimation.SOC))
        soc.accept(12.0, 0)
        assertEquals("паспортная ёмкость, обучение не влияет", 11.7, soc.estimate(78.0, 1_100.0, 15.0).remainingKwh!!, 1e-9)

        val adaptive = EnergyBatteryEstimator(15.0, rules)
        assertEquals(0, adaptive.estimate(78.0, 1_100.0, 15.0).confidence)
        repeat(3) { adaptive.accept(12.0, it.toLong()) }
        val learned = adaptive.estimate(50.0, -1_000.0, 15.0)
        assertEquals(6.0, learned.remainingKwh!!, 1e-9)
        assertEquals(2, learned.confidence)

        val integral = EnergyBatteryEstimator(10.0, rules.copy(estimation = EnergyConfig.Estimation.INTEGRAL))
        integral.update(50.0, -1_000.0, 0)
        // Заряд BMS стоит на 50 %, а счёт энергии за полчаса разряда 1 кВт уже снял 0,5 кВт·ч.
        var t = minute
        while (t <= 30 * minute) { integral.update(50.0, -1_000.0, t); t += minute }
        assertEquals(4.5, integral.estimate(50.0, -1_000.0, 15.0).remainingKwh!!, 0.02)
        assertFalse(integral.drifted)
        // Расхождение со счётом больше 10 пунктов — новая опора по заряду BMS.
        integral.update(30.0, -1_000.0, 31 * minute)
        assertEquals(3.0, integral.estimate(30.0, -1_000.0, 15.0).remainingKwh!!, 0.05)
        // Нет мощности — счёт рвётся; нет заряда — оценки нет, а не «0».
        assertNull(EnergyBatteryEstimator(10.0, rules).estimate(null, -500.0, 15.0).remainingKwh)
    }

    // ---- Оповещения ----

    private fun demoState(id: String, memory: EnergyMemory = EnergyMemory(), step: Int = 0) = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario(id), step, memory, 0, 0).copy(demo = false)
    private val fast = EnergyConfig(alerts = EnergyAlertConfig(rules = EnergyEvent.entries.associateWith { EnergyAlertRule(enabled = true, threshold = it.threshold, delaySec = 0, night = it.critical) }))

    @Test fun startupDoesNotAnnounceWhatWasAlreadyThere() {
        val engine = EnergyAlertEngine()
        val first = engine.evaluate(demoState("V05"), fast, null, null, 0, quiet = false)
        assertTrue("идущее отключение — в журнал один раз, без звука", first.any { it.event == EnergyEvent.GRID_LOST && it.journal && it.startup })
        assertTrue(first.none { it.audioDue || it.push })
        assertTrue(engine.evaluate(demoState("V05"), fast, null, null, 60_000, quiet = false).none { it.event == EnergyEvent.GRID_LOST })
        assertTrue(engine.active(EnergyEvent.GRID_LOST))
    }

    @Test fun gridLossAndReturnAreAnnouncedOnceEach() {
        val engine = EnergyAlertEngine()
        engine.evaluate(demoState("V01"), fast, null, null, 0, false)
        val lost = engine.evaluate(demoState("V05"), fast, null, null, 1_000, false)
        assertEquals(1, lost.count { it.event == EnergyEvent.GRID_LOST && it.journal })
        assertEquals(1, lost.count { it.event == EnergyEvent.GRID_LOST && it.audioDue && it.phrase.contains("сеть пропала") })
        assertTrue(engine.evaluate(demoState("V05"), fast, null, null, 2_000, false).none { it.event == EnergyEvent.GRID_LOST })
        val back = engine.evaluate(demoState("V01"), fast, null, null, 3_000, false)
        assertEquals(1, back.count { it.event == EnergyEvent.GRID_BACK && it.audioDue })
        assertEquals(1, back.count { it.event == EnergyEvent.GRID_LOST && it.recovery && it.journal })
    }

    @Test fun unknownGridIsNeitherLossNorReturn() {
        val engine = EnergyAlertEngine()
        engine.evaluate(demoState("V01"), fast, null, null, 0, false)
        // Датчик сети отказал: не «сеть пропала».
        assertTrue(engine.evaluate(demoState("V20"), fast, null, null, 1_000, false).none { it.event == EnergyEvent.GRID_LOST || it.event == EnergyEvent.GRID_BACK })
        // Данные вернулись: не «сеть вернулась» — мы не видели, что её не было.
        assertTrue(engine.evaluate(demoState("V01"), fast, null, null, 2_000, false).none { it.event == EnergyEvent.GRID_BACK })
        // Нет связи с HA: аварию и «дом обесточен» не выдумываем.
        val offline = engine.evaluate(demoState("V18"), fast, null, null, 3_000, false)
        assertTrue(offline.any { it.event == EnergyEvent.DATA_LOST })
        assertTrue(offline.none { it.event == EnergyEvent.HOUSE_DARK || it.event == EnergyEvent.FAULT || it.event == EnergyEvent.SOC_CRITICAL })
    }

    @Test fun delayRepeatQuietHoursAndThresholdHysteresis() {
        val config = EnergyConfig(alerts = EnergyAlertConfig(rules = mapOf(
            EnergyEvent.SOC_LOW to EnergyAlertRule(enabled = true, threshold = 30.0, delaySec = 60, repeatMin = 10, night = false),
            EnergyEvent.SOC_CRITICAL to EnergyAlertRule(enabled = true, threshold = 10.0, night = true))))
        val engine = EnergyAlertEngine()
        val memory = EnergyMemory()
        fun at(step: Int, now: Long, quiet: Boolean = false) = engine.evaluate(demoState("V15", memory, step), config, null, null, now, quiet)
        at(0, 0)                                               // 35 % — норма
        val onset = at(1, 1_000)                               // 30 % — событие началось
        assertTrue(onset.any { it.event == EnergyEvent.SOC_LOW && it.journal } && onset.none { it.audioDue })
        assertTrue("ждём задержку", at(1, 30_000).none { it.audioDue })
        assertEquals(1, at(1, 62_000).count { it.event == EnergyEvent.SOC_LOW && it.audioDue })
        assertTrue(at(1, 5 * 60_000).none { it.audioDue })
        assertEquals("повтор через 10 минут", 1, at(1, 12 * 60_000).count { it.event == EnergyEvent.SOC_LOW && it.audioDue })
        // Тихие часы: обычное молчит, критическое с «и ночью» звучит.
        val night = at(2, 22 * 60_000, quiet = true)           // 12 % → ещё не критично
        assertTrue(night.any { it.event == EnergyEvent.SOC_LOW && it.audioDue })
        assertFalse(PanelSoundProfiles.energy(config, EnergyEvent.SOC_LOW).legacy.quiet)
        val critical = at(3, 23 * 60_000, quiet = true)        // 0 %
        assertEquals(1, critical.count { it.event == EnergyEvent.SOC_CRITICAL && it.audioDue })
        // Гистерезис: 32 % ещё «низкий» (порог 30 + запас 3), 34 % — снято.
        val h = EnergyAlertEngine()
        fun soc(value: String, now: Long) = h.evaluate(EnergyDemo.state(EnergyConfig(), EnergyDemo.Scenario("s", "", listOf(EnergyDemo.Step(mapOf("grid_voltage" to "230", "bat_soc" to value)))),
            0, EnergyMemory(), 0, 0).copy(demo = false), config, null, null, now, false)
        soc("50", 0); soc("29", 1); assertTrue(h.active(EnergyEvent.SOC_LOW))
        soc("32", 2); assertTrue(h.active(EnergyEvent.SOC_LOW))
        soc("34", 3); assertFalse(h.active(EnergyEvent.SOC_LOW))
        soc("unknown", 4); assertFalse("неизвестный заряд — не «0 %»", h.active(EnergyEvent.SOC_CRITICAL))
    }

    @Test fun demoStateNeverAlerts() {
        val engine = EnergyAlertEngine()
        engine.evaluate(EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V01"), 0, EnergyMemory(), 0, 0), fast, null, null, 0, false)
        assertTrue(engine.evaluate(EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V05"), 0, EnergyMemory(), 0, 0), fast, null, null, 1, false).isEmpty())
    }

    @Test fun sharedEventsAndQuietHours() {
        assertEquals(AlertEvent.GRID_LOST, EnergyAlertEngine.shared(EnergyEvent.GRID_LOST))
        assertEquals(AlertEvent.BATTERY_LOW, EnergyAlertEngine.shared(EnergyEvent.SOC_LOW))
        assertNull(EnergyAlertEngine.shared(EnergyEvent.HOUSE_DARK))
        val quiet = EnergyAlertConfig(quietFromHour = 23, quietToHour = 7)
        assertTrue(EnergyAlertEngine.quiet(quiet, 23) && EnergyAlertEngine.quiet(quiet, 3) && !EnergyAlertEngine.quiet(quiet, 7) && !EnergyAlertEngine.quiet(quiet, 12))
        assertFalse(EnergyAlertEngine.quiet(EnergyAlertConfig(quietFromHour = 5, quietToHour = 5), 5))
    }

    // ---- Команды ----

    private class Ha(val states: MutableMap<String, String> = HashMap(), val attributes: MutableMap<String, JSONObject> = HashMap(), override var connected: Boolean = true) : EnergyInputs {
        val calls = ArrayList<String>()
        val results = ArrayList<(ServiceCommandResult) -> Unit>()
        var accept = true
        override val synced get() = connected
        override fun state(id: String) = states[id]
        override fun attributes(id: String) = attributes[id]
        override fun stale(id: String) = false
        // Настоящий HA присылает метку каждого состояния; здесь значения меняются по ходу теста — считаются свежими.
        // Факт без метки команду не подтверждает (EC-REV-005).
        override fun updatedAt(id: String): Long = Long.MAX_VALUE
        fun send(domain: String, service: String, id: String, data: Map<String, Any>, result: (ServiceCommandResult) -> Unit): Boolean {
            if (!accept) return false
            calls += "$domain.$service $id $data"; results += result; return true
        }
    }

    /** Синтетическое состояние системы: заряд, сеть и отсутствие аварии известны — обязательные показания команд (этап C). */
    private val ok: (String) -> EnergyState? = { demoState("V01") }
    private val server: () -> String? = { "ha1" }
    private val priority = EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет питания", "select.priority", policy = EnergyPolicy.PIN, timeoutSec = 20)
    private val current = EnergyControlConfig("i", EnergyControlConfig.Kind.CHARGE_CURRENT, "Ток заряда", "number.charge", min = 10.0, max = 60.0)
    private fun ha() = Ha(hashMapOf("select.priority" to "SBU", "number.charge" to "30", "switch.force" to "off"),
        hashMapOf("select.priority" to JSONObject().put("options", JSONArray(listOf("SBU", "UTI", "SOL"))),
            "number.charge" to JSONObject().put("min", 0).put("max", 100).put("step", 5).put("unit_of_measurement", "A")))
    private val live = EnergyConfig(controls = listOf(priority, current))

    @Test fun commandIsDoneOnlyAfterReadback() {
        val ha = ha()
        var time = 0L
        val changes = ArrayList<EnergyCommands.Phase>()
        val cmd = EnergyCommands(ha::send, { ha }, now = { time }, writeBlockedReason = null, state = ok, server = server)
        cmd.onChange = { _, _, status -> changes += status.phase }
        assertNull(cmd.execute(live, priority, "UTI", "вручную"))
        assertEquals(listOf("select.select_option select.priority {option=UTI}"), ha.calls)
        assertEquals(EnergyCommands.Phase.SENDING, cmd.status("main", priority)!!.phase)
        // Повторное нажатие, пока ждём, — второй команды нет.
        assertNotNull(cmd.execute(live, priority, "SOL", "вручную"))
        assertEquals(1, ha.calls.size)
        ha.results[0](ServiceCommandResult.ACKNOWLEDGED)
        assertEquals("ответ HA — ещё не «выполнено»", EnergyCommands.Phase.WAITING, cmd.status("main", priority)!!.phase)
        assertEquals("факт не подменяется", "SBU", cmd.current(priority))
        ha.states["select.priority"] = "UTI"
        cmd.onEntity("select.priority")
        assertEquals(EnergyCommands.Phase.DONE, cmd.status("main", priority)!!.phase)
        assertFalse(cmd.busy("main", priority))
        assertEquals(listOf(EnergyCommands.Phase.SENDING, EnergyCommands.Phase.WAITING, EnergyCommands.Phase.DONE), changes)
        // Уже на месте — лишнего переключения нет.
        assertEquals("Уже установлено", cmd.execute(live, priority, "UTI", "вручную"))
        assertEquals(1, ha.calls.size)
    }

    @Test fun stateBeforeAckCountsAndLateAckOfOldCommandDoesNot() {
        val ha = ha()
        var time = 0L
        val cmd = EnergyCommands(ha::send, { ha }, now = { time }, writeBlockedReason = null, state = ok, server = server)
        cmd.execute(live, priority, "UTI", "вручную")
        ha.states["select.priority"] = "UTI"; cmd.onEntity("select.priority")
        // Факт раньше ответа HA засчитан, но «выполнено» — только с ответом (EC-AUD-009): отказ после факта — не успех.
        assertEquals(EnergyCommands.Phase.WAITING, cmd.status("main", priority)!!.phase)
        ha.results[0](ServiceCommandResult.ACKNOWLEDGED)
        assertEquals(EnergyCommands.Phase.DONE, cmd.status("main", priority)!!.phase)
        cmd.execute(live, priority, "SOL", "вручную")
        // Запоздалый ответ на первую команду новую не завершает.
        ha.results[0](ServiceCommandResult.REJECTED)
        assertEquals(EnergyCommands.Phase.SENDING, cmd.status("main", priority)!!.phase)
        // Пришёл не тот вариант — это не подтверждение.
        ha.states["select.priority"] = "SBU"; cmd.onEntity("select.priority")
        assertTrue(cmd.busy("main", priority))
        ha.results[1](ServiceCommandResult.ACKNOWLEDGED)
        time = 23_000; cmd.tick()
        val status = cmd.status("main", priority)!!
        assertEquals(EnergyCommands.Phase.UNCONFIRMED, status.phase)
        assertTrue(status.reason.contains("не подтвердило"))
        assertEquals("повтора после тайм-аута нет", 2, ha.calls.size)
    }

    @Test fun failuresDisconnectAndNoAutoResend() {
        val ha = ha()
        val cmd = EnergyCommands(ha::send, { ha }, now = { 0L }, writeBlockedReason = null, state = ok, server = server)
        cmd.execute(live, priority, "UTI", "вручную"); ha.results[0](ServiceCommandResult.REJECTED)
        assertEquals(EnergyCommands.Phase.FAILED, cmd.status("main", priority)!!.phase)
        cmd.execute(live, priority, "UTI", "вручную"); cmd.disconnected()
        assertEquals(EnergyCommands.Phase.UNCONFIRMED, cmd.status("main", priority)!!.phase)
        assertEquals("после обрыва команда сама не повторяется", 2, ha.calls.size)
        cmd.execute(live, priority, "UTI", "вручную"); ha.results[2](ServiceCommandResult.ACK_TIMEOUT)
        assertEquals(EnergyCommands.Phase.UNCONFIRMED, cmd.status("main", priority)!!.phase)
        ha.accept = false
        cmd.execute(live, priority, "UTI", "вручную")
        assertEquals(EnergyCommands.Phase.FAILED, cmd.status("main", priority)!!.phase)
        ha.connected = false
        assertEquals("Нет связи с Home Assistant", cmd.execute(live, priority, "UTI", "вручную"))
        assertNull("без связи факт неизвестен", cmd.current(priority))
    }

    @Test fun validationOfValuesPolicyDemoAndConflicts() {
        val ha = ha()
        val cmd = EnergyCommands(ha::send, { ha }, foreignPending = { it == "switch.force" }, now = { 0L }, writeBlockedReason = null, state = ok, server = server)
        assertEquals("Варианта «XXX» у сущности нет", cmd.blocked(live, priority, "XXX"))
        assertEquals("Нужно число", cmd.blocked(live, current, "много"))
        assertTrue(cmd.blocked(live, current, "65")!!.startsWith("Допустимо от 10"))
        assertTrue(cmd.blocked(live, current, "5")!!.startsWith("Допустимо от 10"))
        assertTrue(cmd.blocked(live, current, "42")!!.startsWith("Шаг значения"))
        assertNull(cmd.blocked(live, current, "45"))
        assertNotNull(cmd.blocked(live, current, "NaN"))
        val forbidden = priority.copy(policy = EnergyPolicy.FORBIDDEN)
        assertTrue(cmd.execute(live, forbidden, "UTI", "вручную")!!.contains("запрещена"))
        assertTrue(cmd.execute(live, forbidden, "UTI", "автоматика", automated = true)!!.contains("запрещена"))
        assertTrue(cmd.execute(live.copy(demo = EnergyConfig.Demo(true)), priority, "UTI", "вручную")!!.contains("Демонстрация"))
        assertTrue(cmd.blocked(live, priority.copy(entityId = "light.kitchen"), "on")!!.contains("не умеет"))
        assertTrue(cmd.blocked(live, priority.copy(entityId = "select.none"), "UTI")!!.contains("нет сущности"))
        ha.states["select.priority"] = "unavailable"
        assertEquals("Сущность управления недоступна", cmd.blocked(live, priority, "UTI"))
        ha.states["select.priority"] = "SBU"
        // Команда старой плитки по той же сущности ещё ждёт — новая не уходит.
        val force = EnergyControlConfig("f", EnergyControlConfig.Kind.FORCE_CHARGE, "Заряд от сети", "switch.force")
        assertTrue(cmd.blocked(live, force, "on")!!.contains("другая команда"))
        // Две функции одной группы («заряд») одновременно не выполняются.
        val target = EnergyControlConfig("t", EnergyControlConfig.Kind.TARGET_SOC, "Цель заряда", "number.target")
        ha.states["number.target"] = "80"
        ha.attributes["number.target"] = JSONObject().put("min", 0).put("max", 100).put("step", 1).put("unit_of_measurement", "%")
        cmd.execute(live, current, "45", "вручную")
        assertTrue(cmd.blocked(live, target, "50")!!.contains("Сначала дождитесь"))
        assertTrue(ha.calls.none { it.contains("light") } && ha.calls.size == 1)
    }

    @Test fun numberSwitchScriptAndAutomationServices() {
        val ha = ha().apply { states["script.night"] = "off"; states["automation.night"] = "off"; states["input_number.reserve"] = "20"
            attributes["input_number.reserve"] = JSONObject().put("min", 0).put("max", 100).put("step", 1).put("unit_of_measurement", "%") }
        val cmd = EnergyCommands(ha::send, { ha }, now = { 0L }, writeBlockedReason = null, state = ok, server = server)
        cmd.execute(live, current, "45", "вручную")
        ha.results.last()(ServiceCommandResult.ACKNOWLEDGED)
        ha.states["number.charge"] = "45.0"; cmd.onEntity("number.charge")
        assertEquals("число сверяется с точностью до шага", EnergyCommands.Phase.DONE, cmd.status("main", current)!!.phase)
        assertEquals("45 A", cmd.label(current, "45.0"))
        cmd.execute(live, EnergyControlConfig("r", EnergyControlConfig.Kind.RESERVE, "Резерв", "input_number.reserve"), "30", "вручную")
        // Скрипт — запуск без наблюдаемого результата: для энергосистемы закрыт (EC-AUD-010, этап C).
        assertNotNull(cmd.execute(live, EnergyControlConfig("s", EnergyControlConfig.Kind.CUSTOM, "Скрипт", "script.night"), "on", "вручную"))
        cmd.execute(live, EnergyControlConfig("a", EnergyControlConfig.Kind.HA_AUTOMATION, "Автоматизация", "automation.night"), "on", "вручную")
        assertEquals(listOf("number.set_value number.charge {value=45.0}", "input_number.set_value input_number.reserve {value=30.0}",
            "automation.turn_on automation.night {}"), ha.calls)
        assertEquals("Солнце → АКБ → Сеть (SBU)", cmd.label(priority.copy(optionLabels = mapOf("SBU" to "Солнце → АКБ → Сеть")), "SBU"))
    }

    // ---- Автоматика ----

    private val nightCharge = EnergyRuleConfig("n", "Ночной заряд", armed = true, fromMinute = 23 * 60, toMinute = 6 * 60, controlId = "p", value = "UTI",
        conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, below = true, value = 60.0)), cooldownMin = 30).armedNow()
    /** Расписание без отсрочки после запуска, состояние правил прочитано (этап D). */
    private fun automation() = EnergyAutomation().apply { load(null); startupGraceMs = 0 }
    private val auto = EnergyConfig(controls = listOf(priority, current), rules = listOf(nightCharge),
        smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "ha1"))
    private val zone = TimeZone.getTimeZone("UTC")
    private fun wall(dayOfWeekMonday0: Int, hourOfDay: Int, minuteOfHour: Int = 0) = (4 + dayOfWeekMonday0) * EnergyStore.DAY_MS + hourOfDay * hour + minuteOfHour * minute  // 05.01.1970 — понедельник

    @Test fun localRuleFiresOnlyInsideWindowWhenArmedAndInputsLive() {
        val a = automation()
        val low = demoState("V04")          // заряд 42 %, сеть есть
        assertEquals(1, a.due(auto, low, "ha1", 0, wall(0, 23, 30), zone).size)
        assertEquals("через полночь", 1, a.due(auto, low, "ha1", 0, wall(1, 5, 59), zone).size)
        assertTrue(a.due(auto, low, "ha1", 0, wall(0, 12), zone).isEmpty())
        assertTrue(a.due(auto, low, "ha1", 0, wall(0, 6, 0), zone).isEmpty())
        assertTrue("заряд выше порога", a.due(auto, demoState("V01"), "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue("заряд неизвестен — условие не выполнено", a.due(auto, demoState("V16"), "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        // Не разрешено, не тот режим, не исполнитель, другой сервер, нет связи, демонстрация — правило молчит.
        assertTrue(a.due(auto.copy(rules = listOf(nightCharge.copy(armed = false))), low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto.copy(smart = auto.smart.copy(mode = EnergyConfig.SmartMode.ADVISE)), low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto.copy(smart = auto.smart.copy(localExecutor = false)), low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto, low, "ha2", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto, low, null, 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto, demoState("V18"), "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto, low.copy(demo = true), "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertTrue(a.due(auto.disarmed(), low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertNotNull(a.idleReason(auto, low.copy(conflicts = listOf("Сеть — напряжение")), "ha1"))
    }

    @Test fun copyOnAnotherTabletOrFromBackupDoesNotRunAutomation() {
        val a = automation()
        val low = demoState("V04")
        val mine = auto.copy(smart = auto.smart.copy(armedDevice = "планшет-1"))
        assertEquals(1, a.due(mine, low, "ha1", 0, wall(0, 23, 30), zone, device = "планшет-1").size)
        // Те же настройки на втором планшете того же дома: команды не дублируются.
        assertTrue(a.due(mine, low, "ha1", 0, wall(0, 23, 30), zone, device = "планшет-2").isEmpty())
        assertEquals("автоматика разрешалась на другом планшете", a.idleReason(mine, low, "ha1", "планшет-2"))
        // Импорт файла копии снимает автоматику с разрешения у плиток «Энергоцентра» и не трогает остальные.
        val other = org.json.JSONObject().put("id", "b").put("type", "button").put("config", "{\"entity_id\":\"light.x\"}")
        val energy = org.json.JSONObject().put("id", "e").put("type", EnergyConfig.TYPE).put("config", mine.writeTo("{\"button_size\":900}"))
        val text = JSONArray().put(other).put(energy).toString()
        val imported = JSONArray(EnergyConfig.disarmTiles(text))
        assertEquals(other.toString(), imported.getJSONObject(0).toString())
        val after = EnergyConfig.from(imported.getJSONObject(1).getString("config"))
        assertEquals(EnergyConfig.SmartMode.OBSERVE, after.smart.mode)
        assertFalse(after.smart.localExecutor)
        assertTrue(after.rules.single().let { !it.armed && it.name == "Ночной заряд" })
        assertEquals("остальное в плитке не меняется", mine.controls, after.controls)
        assertEquals(900, org.json.JSONObject(imported.getJSONObject(1).getString("config")).getInt("button_size"))
        val fake = ha()
        val commands = EnergyCommands(fake::send, { fake })
        assertEquals(EnergyWritePolicy.blockedReason, commands.execute(after, after.controls.first(), "UTI", "импорт"))
        assertFalse(commands.anyPending)
        assertTrue(fake.calls.isEmpty())
        // Нечего снимать — текст возвращается как был, байт в байт.
        val calm = JSONArray().put(other).put(org.json.JSONObject().put("id", "e").put("type", EnergyConfig.TYPE).put("config", EnergyConfig().writeTo("{}"))).toString() + " "
        assertSame(calm, EnergyConfig.disarmTiles(calm))
        assertEquals("не json", EnergyConfig.disarmTiles("не json"))
    }

    @Test fun stoppingLocalRulesPreservesServerPermissionsAndUnknownFields() {
        val rule = auto.rules.single()
        val server = rule.copy(id = "server", executor = EnergyRuleConfig.Executor.HA, haAutomation = "automation.synthetic")
        val root = org.json.JSONObject(auto.copy(rules = listOf(rule, server)).writeTo("""{"button_size":900}"""))
        val settings = root.getJSONObject(EnergyConfig.KEY)
        settings.getJSONObject("smart").put("future_setting", "keep")
        settings.getJSONArray("rules").getJSONObject(0).put("future_condition", 42)
        val original = root.toString()
        val result = org.json.JSONObject(EnergyConfig.from(original).stopLocalRulesIn(original))
        val stopped = EnergyConfig.from(result.toString())
        assertFalse(stopped.hasLocalPermissions)
        assertEquals(rule.copy(armed = false), stopped.rules.first())
        assertEquals(server, stopped.rules.last())
        assertEquals(900, result.getInt("button_size"))
        val rewritten = result.getJSONObject(EnergyConfig.KEY)
        assertEquals("keep", rewritten.getJSONObject("smart").getString("future_setting"))
        assertEquals(42, rewritten.getJSONArray("rules").getJSONObject(0).getInt("future_condition"))
    }

    @Test fun cooldownDaysAndConflictGroup() {
        val a = automation()
        val low = demoState("V04")
        // Случай окна выполнен — в том же окне повтора нет (этап D, EC-AUD-012); следующей ночью — новый случай.
        a.outcome(a.due(auto, low, "ha1", 0, wall(0, 23, 30), zone).single(), null, 0, wall(0, 23, 30))
        assertTrue(a.due(auto, low, "ha1", 29 * minute, wall(0, 23, 59), zone).isEmpty())
        assertTrue(a.due(auto, low, "ha1", 5 * hour, wall(1, 4), zone).isEmpty())
        assertEquals(1, a.due(auto, low, "ha1", 24 * hour, wall(1, 23, 30), zone).size)
        // Только по вторникам: окно, начавшееся во вторник вечером, действует и в среду до шести утра.
        val tuesday = auto.copy(rules = listOf(nightCharge.copy(days = 1 shl 1).armedNow()))
        val b = automation()
        assertTrue(b.due(tuesday, low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
        assertEquals(1, b.due(tuesday, low, "ha1", 0, wall(1, 23, 30), zone).size)
        assertEquals(1, b.due(tuesday, low, "ha1", 0, wall(2, 3), zone).size)
        assertTrue(b.due(tuesday, low, "ha1", 0, wall(1, 3), zone).isEmpty())
        // Два правила одной группы («режим») — выполняется первое.
        val second = nightCharge.copy(id = "m", name = "Другое", controlId = "p", value = "SOL").armedNow()
        assertEquals(listOf("n"), automation().due(auto.copy(rules = listOf(nightCharge, second)), low, "ha1", 0, wall(0, 23, 30), zone).map { it.rule.id })
        // Правило сервера панель сама не выполняет.
        assertTrue(automation().due(auto.copy(rules = listOf(nightCharge.copy(executor = EnergyRuleConfig.Executor.HA, haAutomation = "automation.x"))), low, "ha1", 0, wall(0, 23, 30), zone).isEmpty())
    }

    @Test fun yamlForHomeAssistantIsGeneratedInsteadOfWritingToServer() {
        val config = auto.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.bms_soc"))))
        val yaml = EnergyYaml.compile(nightCharge, config) { "%" }.text!!
        listOf("alias: \"Энергоцентр: Ночной заряд\"", "at: \"23:00:00\"", "entity_id: sensor.bms_soc", "below: 60", "action: select.select_option",
            "entity_id: select.priority", "option: \"UTI\"", "mode: single", "initial_state: false").forEach { assertTrue(it, yaml.contains(it)) }
        assertTrue(EnergyAutomation.describe(nightCharge, priority).contains("С 23:00 до 06:00"))
    }

    // ---- Прогноз ----

    @Test fun forecastNeedsHistoryAndFindsReserveShortage() {
        val utc = TimeZone.getTimeZone("UTC")
        val house = EnergyForecast.Profile((0..23).associateWith { 1_000.0 to 5 })
        val sun = EnergyForecast.Profile((8..16).associateWith { 2_500.0 to 5 })
        val evening = 4 * EnergyStore.DAY_MS + 20 * hour
        val morning = EnergyForecast.morning(evening, utc, 7)!!
        assertNull("новый объект: истории мало", EnergyForecast.simulate(60.0, 15.0, rules, EnergyForecast.Profile((0..23).associateWith { 1_000.0 to 1 }), sun, evening, morning, utc, false))
        assertNull(EnergyForecast.simulate(60.0, 0.0, rules, house, sun, evening, morning, utc, false))
        // 20:00, 60 %, 15 кВт·ч, резерв 30 %: до резерва 4,5 кВт·ч — при 1 кВт их хватит на 4,5 ч из 11.
        val night = EnergyForecast.simulate(60.0, 15.0, rules, house, sun, evening, morning, utc, false)!!
        assertEquals(11.0, night.horizonHours, 1e-9)
        assertEquals(4.5, night.hoursToReserve!!, 1e-9)
        assertEquals(6.5, night.deficitKwh, 1e-6)
        assertEquals(30.0, night.minSoc, 1e-6)
        assertEquals(true, night.reserveShort)
        // Сеть есть — нехватку покрывает она, АКБ не трогаем.
        val grid = EnergyForecast.simulate(60.0, 15.0, rules, house, sun, evening, morning, utc, true)!!
        assertEquals(false, grid.reserveShort)
        assertEquals(60.0, grid.minSoc, 1e-6)
        // Днём солнце заряжает до цели, не выше.
        val day = EnergyForecast.simulate(60.0, 15.0, rules, house, sun, 4 * EnergyStore.DAY_MS + 8 * hour, 4 * EnergyStore.DAY_MS + 16 * hour, utc, false)!!
        assertEquals(100.0, day.soc.max(), 1e-6)
        // Утренний час — ночной прогноз не нужен; за час до утра — ровно час.
        assertNull(EnergyForecast.morning(4 * EnergyStore.DAY_MS + 7 * hour + 30 * minute, utc, 7))
        assertEquals(hour, EnergyForecast.morning(4 * EnergyStore.DAY_MS + 6 * hour, utc, 7)!! - (4 * EnergyStore.DAY_MS + 6 * hour))
        assertTrue(EnergyForecast.advice(demoState("V05"), EnergyConfig(), night, null).first().contains("может не хватить"))
    }

    // ---- Владелец: одна система — одна запись, одни оповещения, одни команды ----

    private class World {
        val ha = Ha(HashMap())
        var mono = 1_000_000L
        var wall = 20 * EnergyStore.DAY_MS + 12 * 3_600_000L
        val notified = ArrayList<String>()
        val hub = EnergyHub().apply {
            io = Executor { it.run() }
            clock = { mono }; wallClock = { wall }
            inputs = { ha }
            notify = { service, title, message -> notified += "$service|$title|$message" }
            commands = EnergyCommands(ha::send, { ha }, now = { mono }, writeBlockedReason = null, state = { id -> find(id)?.state }, server = { instance })
        }
        fun set(values: Map<String, String>) { values.forEach { (role, value) -> ha.states["s.$role"] = value } }
        fun pass(seconds: Int) {
            repeat(seconds / 10) { mono += 10_000; wall += 10_000; hub.find("main")?.let(hub::process); shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    private fun liveConfig(base: EnergyConfig = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0)))) =
        base.copy(roles = base.catalog().associate { it.id to EnergyConfig.Role(it.id, listOf(EnergyConfig.Source("s.${it.id}"))) })
    private val day = mapOf("grid_voltage" to "230", "grid_power" to "0", "pv_power" to "3000", "house_power" to "1000", "bat_power" to "2000", "bat_soc" to "60",
        "house_voltage" to "230", "inv_fault" to "0", "bat_fault" to "0")

    @Test fun hubRecordsOncePerSystemAndSkipsDemoTiles() {
        PanelAlerts.enabled = false
        val w = World()
        w.hub.attach(context)
        w.hub.setInstance("ha1")
        // Две плитки одной системы и одна в демонстрации: живая система одна.
        w.hub.setConfigs(listOf(liveConfig(), liveConfig(), liveConfig(EnergyConfig(systemId = "демо", demo = EnergyConfig.Demo(true)))))
        assertNotNull(w.hub.find("main")); assertNull(w.hub.find("демо"))
        w.set(day)
        w.pass(3_600)
        val today = w.hub.today("main")
        assertEquals(3.0, today.getValue(EnergyRecorder.E_PV), 0.03)
        assertEquals(1.0, today.getValue(EnergyRecorder.E_HOUSE), 0.02)
        assertEquals(2.0, today.getValue(EnergyRecorder.E_CHARGE), 0.02)
        var points: List<EnergyStore.Point>? = null
        w.hub.series("main", EnergyRecorder.PV, w.wall - 3_600_000L, w.wall, 60) { points = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(points!!.isNotEmpty() && points!!.all { kotlin.math.abs(it.avg - 3_000.0) < 1 })
        // Тот же расчёт и та же память у плитки и у записи.
        assertEquals(EnergyState.GridStatus.PRESENT, w.hub.state(liveConfig()).grid.status)
        // Потеря связи — пробел в истории, а не продолжение прежних значений.
        w.ha.connected = false
        w.hub.onDisconnected()
        w.pass(1_800)
        assertEquals(3.0, w.hub.today("main").getValue(EnergyRecorder.E_PV), 0.03)
        w.hub.release()
    }

    @Test fun hubJournalsOutageEpisodeCommandsAndPushesNotification() {
        PanelAlerts.enabled = false
        val w = World()
        val config = liveConfig().copy(controls = listOf(priority), alerts = EnergyAlertConfig(pushService = "notify.mobile_app_phone",
            rules = mapOf(EnergyEvent.GRID_LOST to EnergyAlertRule(enabled = true, push = true, night = true))))
        w.hub.attach(context); w.hub.setInstance("ha1"); w.hub.setConfigs(listOf(config))
        w.set(day); w.pass(60)
        w.set(mapOf("grid_voltage" to "0", "bat_power" to "-1000")); w.pass(600)
        assertEquals(1, w.notified.size)
        assertTrue(w.notified[0].startsWith("mobile_app_phone|Энергоцентр: Внешняя сеть пропала"))
        w.set(mapOf("grid_voltage" to "231")); w.pass(60)
        w.ha.states["select.priority"] = "SBU"; w.ha.attributes["select.priority"] = JSONObject().put("options", JSONArray(listOf("SBU", "UTI")))
        assertNull(w.hub.commands!!.execute(config, config.controls[0], "UTI", "вручную с панели"))
        w.ha.results.last()(ServiceCommandResult.ACKNOWLEDGED)
        w.ha.states["select.priority"] = "UTI"; w.hub.onEntity("select.priority")
        var events: List<EnergyStore.Event>? = null
        w.hub.events("main", 0, Long.MAX_VALUE, 50) { events = it }
        shadowOf(Looper.getMainLooper()).idle()
        val titles = events!!.map { it.title }
        val outage = events!!.single { it.type == "grid_lost" }
        assertTrue("отключение закрыто временем возврата", outage.endTs != null && outage.endTs!! - outage.ts in 590_000L..620_000L)
        assertTrue(titles.toString(), titles.any { it == "Внешняя сеть вернулась" })
        assertTrue(titles.toString(), titles.any { it.startsWith("Приоритет питания: UTI — выполнено") })
        assertEquals("уведомление на телефон — одно на событие", 1, w.notified.size)
        w.hub.release()
    }

    @Test fun hubRunsArmedRuleOnceAndNeverInDemoOrOnAnotherServer() {
        PanelAlerts.enabled = false
        val w = World()
        val always = EnergyRuleConfig("r", "Сеть первой при низком заряде", armed = true, controlId = "p", value = "UTI",
            conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, below = true, value = 40.0)), cooldownMin = 30).armedNow()
        val config = liveConfig().copy(controls = listOf(priority), rules = listOf(always),
            smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "ha1", armedDevice = EnergyHub.deviceId(context)))
        w.ha.states["select.priority"] = "SBU"; w.ha.attributes["select.priority"] = JSONObject().put("options", JSONArray(listOf("SBU", "UTI")))
        w.hub.attach(context); w.hub.setInstance("ha1"); w.hub.setConfigs(listOf(config))
        w.set(day); w.pass(60)
        assertTrue(w.ha.calls.isEmpty())
        w.set(mapOf("bat_soc" to "35")); w.pass(30)
        assertEquals(listOf("select.select_option select.priority {option=UTI}"), w.ha.calls)
        // Подтверждения нет: правило не «долбит» команду — следующая попытка не раньше паузы правила.
        w.pass(600)
        assertEquals(1, w.ha.calls.size)
        // Другой сервер HA: разрешение для него не давалось.
        val other = World()
        other.ha.states["select.priority"] = "SBU"; other.ha.attributes["select.priority"] = JSONObject().put("options", JSONArray(listOf("SBU", "UTI")))
        other.hub.attach(context); other.hub.setInstance("ha2"); other.hub.setConfigs(listOf(config))
        other.set(day + ("bat_soc" to "35")); other.pass(120)
        assertTrue(other.ha.calls.isEmpty())
        // Демонстрация: системы нет вовсе — ни записи, ни команд.
        val demo = World()
        demo.hub.attach(context); demo.hub.setInstance("ha1"); demo.hub.setConfigs(listOf(config.copy(demo = EnergyConfig.Demo(true, "V05"))))
        demo.set(day + ("bat_soc" to "35")); demo.pass(120)
        assertTrue(demo.ha.calls.isEmpty() && demo.notified.isEmpty() && demo.hub.today("main").isEmpty())
        w.hub.release(); other.hub.release(); demo.hub.release()
    }

    @Test fun outageStartSurvivesRestartThroughJournal() {
        PanelAlerts.enabled = false
        val w = World()
        w.hub.attach(context); w.hub.setInstance("ha1"); w.hub.setConfigs(listOf(liveConfig()))
        w.set(day); w.pass(60)
        val lostAt = w.wall
        w.set(mapOf("grid_voltage" to "0")); w.pass(300)
        w.hub.release()
        // «Перезапуск»: новая панель видит, что сети нет, и берёт начало отключения из журнала.
        val again = World().apply { wall = w.wall + 60_000; mono = 5_000_000L }
        again.hub.attach(context); again.hub.setInstance("ha1"); again.hub.setConfigs(listOf(liveConfig()))
        again.set(day + ("grid_voltage" to "0")); again.pass(30)
        val since = again.hub.state(liveConfig()).grid.outageSince
        assertNotNull(since)
        assertTrue("начало ${since!! - lostAt} мс от настоящего", kotlin.math.abs(since - lostAt) <= 20_000)
        again.hub.release()
    }
}
