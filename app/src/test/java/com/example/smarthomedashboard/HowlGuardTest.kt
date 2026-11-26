package com.example.smarthomedashboard

import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Защита от завязки ([HowlGuard]): петля с усилением больше единицы на одной частоте гасится, речь фильтров не получает. */
class HowlGuardTest {
    private val r = EchoSim.RATE

    /**
     * Петля комнаты: отправленное возвращается в микрофон через [delayMs] вдвое тише, а около [hz] — вдвое громче (резонанс
     * динамика и комнаты). Возвращает то, что ушло в домофон.
     */
    private fun loop(voice: DoubleArray, hz: Double, guard: HowlGuard?, delayMs: Int = 450): DoubleArray {
        val out = DoubleArray(voice.size)
        val resonance = SpeechFilter.Biquad.peak(r, hz, 12.0, 8.0)
        val delay = delayMs * r / 1000
        val frame = ShortArray(320)
        var at = 0
        while (at + 320 <= voice.size) {
            for (i in 0 until 320) {
                val back = if (at + i >= delay) 0.5 * resonance.step(out[at + i - delay]) else 0.0
                frame[i] = VoiceGain.limit(voice[at + i] + back)
            }
            guard?.process(frame, 320)
            for (i in 0 until 320) out[at + i] = frame[i].toDouble()
            at += 320
        }
        return out
    }

    @Test fun feedbackToneIsNotched() {
        val voice = EchoSim.voice(30.0, 1, 120.0, 2_500.0)
        val free = loop(voice, 1_800.0, null)
        assertTrue("без защиты петля раскачивается: ${EchoSim.power(free, 25 * r, 30 * r) / EchoSim.power(voice, 25 * r, 30 * r)}",
            EchoSim.power(free, 25 * r, 30 * r) > 5 * EchoSim.power(voice, 25 * r, 30 * r))
        if (System.getenv("HOWL_TRACE") != null) {
            val fft = Fft(512); val re = DoubleArray(512); val im = DoubleArray(512)
            for (sec in listOf(5, 10, 15, 20, 25, 29)) {
                for (i in 0 until 512) { re[i] = free[sec * r + i] * (0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * (i + 0.5) / 512)); im[i] = 0.0 }
                fft.forward(re, im)
                val p = DoubleArray(256) { re[it] * re[it] + im[it] * im[it] }
                val order = p.indices.sortedByDescending { p[it] }.take(6)
                println("HOWLT $sec с: rms %.0f; ".format(Math.sqrt(EchoSim.power(free, sec * r, sec * r + 512))) + order.joinToString { "%d Гц %.0f%%".format(it * r / 512, 100 * p[it] / p.sum()) })
            }
        }
        val guard = HowlGuard()
        val out = loop(voice, 1_800.0, guard)
        assertTrue("тоны: ${guard.tones}", guard.tones.isNotEmpty() && guard.tones.all { abs(it - 1_800.0) < 120 })
        assertTrue("с защитой громкость как у речи: ${EchoSim.power(out, 25 * r, 30 * r) / EchoSim.power(voice, 25 * r, 30 * r)}",
            EchoSim.power(out, 25 * r, 30 * r) < 2 * EchoSim.power(voice, 25 * r, 30 * r))
    }

    /** Речь разных голосов и свист одной нотой с гармониками фильтров не получают. */
    @Test fun speechGetsNoNotches() {
        for ((seed, pitch) in listOf(1L to 110.0, 2L to 160.0, 3L to 220.0, 4L to 300.0)) {
            val guard = HowlGuard()
            val pcm = EchoSim.shorts(EchoSim.voice(30.0, seed, pitch, 3_000.0))
            guard.process(pcm, pcm.size)
            assertEquals("голос $pitch Гц", emptyList<Double>(), guard.tones)
        }
    }

    /** Короткий сигнал одной частоты (писк, 150 мс) — не завязка. */
    @Test fun shortBeepIsNotHowl() {
        val guard = HowlGuard()
        val pcm = ShortArray(4 * r) { i -> if (i % r < r * 15 / 100) (8_000 * kotlin.math.sin(2 * Math.PI * 2_000 * i / r)).toInt().toShort() else 0 }
        guard.process(pcm, pcm.size)
        assertEquals(emptyList<Double>(), guard.tones)
    }

    /** Запись разговора (`TALK_REPLAY=<папка>`): отправленное в домофон — сколько тонов защита нашла бы. */
    @Test fun replayRecordedSent() {
        val path = System.getenv("TALK_REPLAY")
        assumeTrue("нет папки с записями (TALK_REPLAY)", !path.isNullOrBlank() && File(path, "sent.pcm").isFile)
        val bytes = File(path, "sent.pcm").readBytes()
        val pcm = ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
        val guard = HowlGuard()
        var at = 0
        guard.log = { println("HOWL %.1f с: $it".format(at.toDouble() / r)) }
        while (at + 320 <= pcm.size) { val f = pcm.copyOfRange(at, at + 320); guard.process(f, 320); at += 320 }
        println("HOWL итог: тонов ${guard.tones.size} ${guard.tones.map { it.toInt() }}")
    }
}
