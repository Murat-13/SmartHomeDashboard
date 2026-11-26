package com.example.smarthomedashboard

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10

/**
 * Вычитание эха двумя фильтрами ([DualSubtractor]) отдельно от подавителя — на искусственном эхе (docs/sound-engine-tz.md).
 * Мера — насколько тише становится само эхо (голос собеседника из выхода вычтен), по отрезкам в 2 секунды.
 */
class EchoSubtractorTest {
    private val r = 16_000
    private val n = 256
    private val x = EchoSim.voice(24.0, 1, 120.0, 3_000.0)
    private val clean = EchoSim.convolve(x, EchoSim.room(5, direct = 300, gain = 0.5, rt60Ms = 150, reverbDb = -8.0, length = 1_200))
    private val guest = EchoSim.voice(24.0, 2, 200.0, 2_000.0)
    /** Голос собеседника — с 10-й по 18-ю секунду. */
    private val near = DoubleArray(x.size) { if (it in 10 * r until 18 * r) guest[it] else 0.0 }
    private val silent = DoubleArray(x.size)

    /** Ослабление эха по отрезкам в 2 с, дБ. */
    private fun erle(sub: Subtractor, echo: DoubleArray, near: DoubleArray): List<Double> {
        val d = DoubleArray(n); val xb = DoubleArray(n); val e = DoubleArray(n)
        val out = ArrayList<Double>()
        var num = 0.0; var den = 0.0; var at = 0
        while (at + n <= x.size) {
            for (i in 0 until n) { d[i] = echo[at + i] + near[at + i]; xb[i] = x[at + i] }
            sub.process(d, xb, e)
            for (i in 0 until n) { val rest = e[i] - near[at + i]; num += echo[at + i] * echo[at + i]; den += rest * rest }
            at += n
            if (at % (2 * r) < n) { out += 10 * log10(num / (den + 1e-9)); num = 0.0; den = 0.0 }
        }
        return out
    }

    private fun dual() = DualSubtractor(n, 6, r)
    private fun noise(rms: Double) = EchoSim.noise(x.size, rms, 3)

    /** Чистое эхо: сходится за секунды и не портится, пока говорит собеседник. */
    @Test fun cleanEchoConvergesFastAndSurvivesDoubleTalk() {
        val got = erle(dual(), EchoSim.mix(clean, noise(10.0)), near)
        assertTrue("через 2–4 с: $got", got[1] > 18)
        assertTrue("под голосом собеседника (10–18 с): $got", got.subList(5, 9).all { it > 20 })
        assertTrue("после него: $got", got.subList(9, 12).all { it > 24 })
    }

    /** Эхо с искажениями 18 % (динамик, кодек): вычитается всё, что можно вычесть линейно (предел — около 15 дБ). */
    @Test fun distortedEchoReachesItsLimit() {
        val got = erle(dual(), EchoSim.mix(EchoSim.grit(clean, 0.18, 9), noise(10.0)), near)
        assertTrue("после 4 с: $got", got.subList(2, 12).all { it > 10 })
    }

    /** Громкий шум комнаты не раскачивает фильтр. */
    @Test fun noiseDoesNotBreakModel() {
        val got = erle(dual(), EchoSim.mix(clean, noise(250.0)), near)
        assertTrue("после 4 с: $got", got.subList(2, 12).all { it > 9 })
    }

    /** Путь эха сменился на 12-й секунде: вычитание возвращается за 2–4 с (точный фильтр начинает с грубого). */
    @Test fun pathChangeIsFollowed() {
        val other = EchoSim.convolve(x, EchoSim.room(77, direct = 420, gain = 0.5, rt60Ms = 150, reverbDb = -8.0, length = 1_200))
        val moved = EchoSim.grit(DoubleArray(x.size) { if (it < 12 * r) clean[it] else other[it] }, 0.1, 5)
        val got = erle(dual(), moved, silent)
        assertTrue("до смены: $got", got.subList(1, 6).all { it > 11 })
        assertTrue("через 2–4 с после смены: $got", got[7] > 10)
        assertTrue("дальше: $got", got.subList(8, 12).all { it > 9 })
    }

    /** Прежняя линейная часть на тех же сигналах — для сравнения в отчёте (без порогов: она остаётся как запасная). */
    @Test fun printComparison() {
        val scenes = listOf("чистое" to EchoSim.mix(clean, noise(10.0)), "искажения 18 %" to EchoSim.mix(EchoSim.grit(clean, 0.18, 9), noise(10.0)),
            "шум 250" to EchoSim.mix(clean, noise(250.0)))
        for ((name, echo) in scenes) {
            println("SUBTRACTOR $name: прежняя ${erle(LinearStage(n, 6, r), echo, near).map { it.toInt() }}, двойная ${erle(dual(), echo, near).map { it.toInt() }}")
        }
    }
}
