package com.example.smarthomedashboard

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Голос гостя для динамика планшета ([GuestVoice]): гул и шум улицы тише, речь не громче, чем пришла, громкая — не режет ухо. */
class GuestVoiceTest {
    private val r = 16_000

    private fun run(input: DoubleArray): DoubleArray {
        val g = GuestVoice(r)
        val out = DoubleArray(input.size)
        val buf = ShortArray(320)
        var at = 0
        while (at + 320 <= input.size) {
            for (i in 0 until 320) buf[i] = input[at + i].coerceIn(-32_767.0, 32_767.0).toInt().toShort()
            g.process(buf, 320)
            for (i in 0 until 320) out[at + i] = buf[i].toDouble()
            at += 320
        }
        return out
    }

    private fun rms(x: DoubleArray, from: Int, to: Int): Double { var s = 0.0; for (i in from until to) s += x[i] * x[i]; return sqrt(s / (to - from)) }
    private fun db(x: Double) = 20 * log10(x)

    /** Речь гостя на −34 дБ поверх шума улицы с гулом 60 Гц: речь не громче и почти не тише, гул и шум между словами — заметно тише к речи. */
    @Test fun rumbleAndNoiseAreCutAndGuestIsNotMadeLouder() {
        val voice = EchoSim.voice(16.0, 3, 160.0, 650.0).also { for (i in 0 until 6 * r) it[i] = 0.0 }
        val hum = DoubleArray(voice.size) { 900 * sin(2 * PI * 60 * it / r) }
        val noise = EchoSim.noise(voice.size, 80.0, 7)
        val input = EchoSim.mix(voice, hum, noise)
        val out = run(input)
        val speechIn = rms(voice, 10 * r, 15 * r); val speechOut = rms(out, 10 * r, 15 * r)
        val pauseIn = rms(input, 3 * r, 5 * r); val pauseOut = rms(out, 3 * r, 5 * r)
        assertTrue("речь изменилась на ${db(speechOut / speechIn)} дБ", db(speechOut / speechIn) in -4.0..1.0)
        val better = db((speechOut / pauseOut) / (rms(input, 10 * r, 15 * r) / pauseIn))
        assertTrue("гул и шум к речи тише на $better дБ", better > 10)
    }

    /** Громкий голос вплотную к домофону: не громче потолка и тише, чем был. */
    @Test fun loudGuestIsNotClippedAndIsTamed() {
        val voice = EchoSim.voice(10.0, 4, 140.0, 12_000.0)
        val out = run(voice)
        assertTrue("пики ${out.maxOf { kotlin.math.abs(it) }}", out.all { kotlin.math.abs(it) <= GuestVoice.CEILING + 1 })
        assertTrue("громкая речь тише", rms(out, 5 * r, 9 * r) < rms(voice, 5 * r, 9 * r))
    }

    /**
     * Домофон в одной комнате с планшетом: сыгранное снова приходит в микрофон домофона через [delayMs] и тише на [loopDb]
     * дБ. После последнего слова круг затихает — обработка его не поддерживает.
     */
    private fun loopAfterSpeech(loopDb: Double, delayMs: Int): Pair<Double, Double> {
        val g = GuestVoice(r)
        val voice = EchoSim.voice(6.0, 5, 150.0, 900.0)
        val total = 16 * r
        val input = DoubleArray(total).also { System.arraycopy(voice, 0, it, 0, voice.size) }
        val noise = EchoSim.noise(total, 60.0, 9)
        val out = DoubleArray(total)
        val back = Math.pow(10.0, loopDb / 20); val lag = delayMs * r / 1000
        val buf = ShortArray(320)
        var at = 0
        while (at + 320 <= total) {
            for (i in 0 until 320) {
                val j = at + i
                buf[i] = (input[j] + noise[j] + (if (j >= lag) back * out[j - lag] else 0.0)).coerceIn(-32_767.0, 32_767.0).toInt().toShort()
            }
            g.process(buf, 320)
            for (i in 0 until 320) out[at + i] = buf[i].toDouble()
            at += 320
        }
        return rms(out, 2 * r, 5 * r) to rms(out, 12 * r, 16 * r)
    }

    @Test fun roomLoopDiesAwayAfterGuestStops() {
        for ((db, ms) in listOf(-20.0 to 400, -14.0 to 300, -14.0 to 700)) {
            val (speech, after) = loopAfterSpeech(db, ms)
            val left = db(speech / after)
            assertTrue("круг $db дБ через $ms мс: через 6 с после речи тише неё на $left дБ", left > 20)
        }
    }

    /** Прогон записи звука улицы (`GV_IN`, 16 кГц) → `GV_OUT`; для разбора на записях разговоров, без файла пропускается. */
    @Test fun replayFile() {
        val input = System.getenv("GV_IN")?.let(::File)?.takeIf { it.isFile }
        assumeTrue("нет записи (GV_IN)", input != null)
        val bytes = input!!.readBytes()
        val pcm = DoubleArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort().toDouble() }
        val out = run(pcm)
        File(System.getenv("GV_OUT")).writeBytes(ByteArray(out.size * 2) { i ->
            val v = out[i / 2].toInt(); if (i % 2 == 0) v.toByte() else (v shr 8).toByte() })
    }
}
