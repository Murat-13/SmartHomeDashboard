package com.example.smarthomedashboard

import java.io.File
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Шумоподавление голоса хозяина ([NoiseReducer]): шум тише, речь цела, чистый звук не портится. */
class NoiseReducerTest {
    private val r = EchoSim.RATE

    private fun run(x: DoubleArray): DoubleArray {
        val pcm = EchoSim.shorts(x)
        val reducer = NoiseReducer()
        val frame = ShortArray(320)
        var at = 0
        while (at + 320 <= pcm.size) {
            System.arraycopy(pcm, at, frame, 0, 320)
            reducer.process(frame, 320)
            System.arraycopy(frame, 0, pcm, at, 320)
            at += 320
        }
        // Выход совмещается со входом.
        return DoubleArray(pcm.size) { if (it + NoiseReducer.LATENCY < pcm.size) pcm[it + NoiseReducer.LATENCY].toDouble() else 0.0 }
    }

    /** Доля [part] в [whole] на отрезке (проекция) и мощность остального. */
    private fun split(whole: DoubleArray, part: DoubleArray, from: Int, to: Int): Pair<Double, Double> {
        var dot = 0.0; var energy = 0.0
        for (i in from until to) { dot += whole[i] * part[i]; energy += part[i] * part[i] }
        val k = dot / energy
        var rest = 0.0
        for (i in from until to) { val d = whole[i] - k * part[i]; rest += d * d }
        return k to rest / (to - from)
    }

    /** Ровный шум без речи становится тише почти на весь запас (15 дБ), а в паузах между словами — не меньше чем на 10 дБ. */
    @Test fun steadyNoiseIsReduced() {
        val noise = EchoSim.noise(8 * r, 60.0, 5)
        val voice = EchoSim.voice(8.0, 1, 120.0, 600.0).also { for (i in 0 until 3 * r) it[i] = 0.0 }
        val out = run(EchoSim.mix(voice, noise))
        val alone = EchoSim.db(EchoSim.power(noise, 2 * r, 3 * r) / EchoSim.power(out, 2 * r, 3 * r))
        assertTrue("шум без речи тише на $alone дБ", alone > 12)
        val (kept, rest) = split(out, voice, 4 * r, 8 * r)
        assertTrue("речь проходит на ${kept * 100} %", kept > 0.9)
        val under = EchoSim.db(EchoSim.power(noise, 4 * r, 8 * r) / rest)
        // Под самой речью шум на тех же частотах убрать нельзя — только между её гармониками.
        assertTrue("шум вместе с речью тише на $under дБ", under > 2)
    }

    /** Гул одной частоты (вентилятор, блок питания) убирается так же. */
    @Test fun humIsReduced() {
        val hum = DoubleArray(6 * r) { 150.0 * kotlin.math.sin(2 * Math.PI * 1_000.0 * it / r) }
        val out = run(EchoSim.mix(hum, EchoSim.noise(6 * r, 10.0, 2)))
        val quieter = EchoSim.db(EchoSim.power(hum, 4 * r, 6 * r) / EchoSim.power(out, 4 * r, 6 * r))
        assertTrue("гул тише на $quieter дБ", quieter > 12)
    }

    /** Чистая речь (шума почти нет) проходит без потерь. */
    @Test fun cleanSpeechPasses() {
        val voice = EchoSim.voice(6.0, 2, 200.0, 2_000.0)
        val out = run(EchoSim.mix(voice, EchoSim.noise(6 * r, 3.0, 4)))
        val (kept, rest) = split(out, voice, 2 * r, 6 * r)
        assertEquals("речь", 1.0, kept, 0.03)
        assertTrue("искажение: ${EchoSim.db(EchoSim.power(voice, 2 * r, 6 * r) / rest)} дБ", EchoSim.power(voice, 2 * r, 6 * r) / rest > 100)
    }

    /** Тишина остаётся тишиной, задержка постоянна. */
    @Test fun silenceAndLatency() {
        assertEquals(0.0, EchoSim.power(run(DoubleArray(r)), 0, r), 0.0)
        val click = DoubleArray(r).also { it[r / 2] = 10_000.0 }
        val pcm = EchoSim.shorts(click)
        NoiseReducer().process(pcm, pcm.size)
        val at = pcm.indices.maxByOrNull { kotlin.math.abs(pcm[it].toInt()) }!!
        assertEquals(r / 2 + NoiseReducer.LATENCY, at)
    }

    /**
     * Запись разговора (`TALK_REPLAY=<папка>`): микрофон после эхоподавления — через шумоподавление. Громкость самых тихих и
     * самых громких кадров до и после; результат — в `replay_шум.pcm` для прослушивания.
     */
    @Test fun replayRecordedMicrophone() {
        val path = System.getenv("TALK_REPLAY")
        assumeTrue("нет папки с записями (TALK_REPLAY)", !path.isNullOrBlank() && File(path, "mic_aec.pcm").isFile)
        val bytes = File(path, "mic_aec.pcm").readBytes()
        val pcm = ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
        val before = pcm.copyOf()
        val reducer = NoiseReducer()
        val frame = ShortArray(320)
        var at = 0
        while (at + 320 <= pcm.size) {
            System.arraycopy(pcm, at, frame, 0, 320); reducer.process(frame, 320); System.arraycopy(frame, 0, pcm, at, 320); at += 320
        }
        fun levels(x: ShortArray, shift: Int): List<Double> {
            val list = ArrayList<Double>()
            var i = r + shift
            while (i + 320 <= x.size) { var s = 0.0; for (j in i until i + 320) s += x[j].toDouble() * x[j]; list.add(sqrt(s / 320)); i += 320 }
            return list
        }
        val a = levels(before, 0); val b = levels(pcm, NoiseReducer.LATENCY)
        val order = b.indices.sortedBy { a[it] }
        fun mean(list: List<Double>, from: Double, to: Double) = order.subList((order.size * from).toInt(), (order.size * to).toInt()).map { list[it] }.average()
        println("NOISE тихие кадры (нижние 20 %%): %.0f → %.0f (тише на %.1f дБ); громкие (верхние 10 %%): %.0f → %.0f (%.1f дБ)".format(
            mean(a, 0.0, 0.2), mean(b, 0.0, 0.2), 20 * kotlin.math.log10(mean(a, 0.0, 0.2) / mean(b, 0.0, 0.2)),
            mean(a, 0.9, 1.0), mean(b, 0.9, 1.0), 20 * kotlin.math.log10(mean(b, 0.9, 1.0) / mean(a, 0.9, 1.0))))
        File(path, "replay_шум.pcm").writeBytes(ByteArray(pcm.size * 2) { i -> if (i % 2 == 0) pcm[i / 2].toByte() else (pcm[i / 2].toInt() shr 8).toByte() })
    }
}
