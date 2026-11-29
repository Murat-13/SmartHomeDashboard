package com.example.smarthomedashboard

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Голос гостя для динамика планшета. Микрофон домофона пишет с улицы гул и шум, а голос с метра — тихо: на записях разговоров
 * 25–26.11.2026 речь гостя в среднем на −30…−36 дБ от шкалы (наш голос в домофон идёт на −14 дБ), шум между словами — на −48…−52
 * дБ, и ниже 150 Гц он на 10–15 дБ сильнее, чем на средних частотах. Раньше звук улицы шёл в динамик как есть: громкость планшета
 * поднимала вместе с голосом и гул, и шум улицы (владелец 29.11.2026: «со стороны домофона звук очень некачественный»).
 *
 * Здесь, как для микрофона хозяина, но мягче: срез гула ниже [CUT_HZ], шумоподавление не глубже [NOISE_DB] (глубже — пропадают
 * тихие согласные), автоусиление по речи к [LEVEL] в пределах [MIN_GAIN]–[MAX_GAIN] (усиление подстраивается только на речи —
 * фон между словами не вытягивается) и небольшой подъём разборчивых частот. Пики — мягко не выше [CEILING].
 *
 * Только 16 кГц (кадры шумоподавления рассчитаны на неё); при другой частоте — срез гула и усиление без шумоподавления.
 * Задержка — [NoiseReducer.LATENCY] отсчётов (8 мс).
 */
internal class GuestVoice(private val rate: Int = 16_000) {
    private val hp = SpeechFilter.Biquad.highPass(rate, CUT_HZ)
    private val hp2 = SpeechFilter.Biquad.highPass(rate, CUT_HZ)
    private val presence = SpeechFilter.Biquad.peak(rate, PRESENCE_HZ, PRESENCE_DB, PRESENCE_Q)
    private val reducer = if (rate == 16_000) NoiseReducer(NOISE_DB) else null
    private val floor = NoiseFloor()
    /**
     * Домофон в одной комнате с планшетом: динамик планшета → микрофон домофона → снова динамик. На этом круге ничего не
     * вычитается, и прибавка громкости могла бы довести его до свиста — устойчивый тон уходит под узкий фильтр.
     */
    private val howl = if (rate == 16_000) HowlGuard(rate) else null
    internal var log: (String) -> Unit
        get() = howl?.log ?: {}
        set(value) { howl?.log = value }
    private val release = kotlin.math.exp(-1.0 / (RELEASE_S * rate))
    private var envelope = 0.0
    var gain = START_GAIN
        private set
    private var sumGain = 0.0
    private var frames = 0

    /** Средн. усиление за разговор — для журнала. */
    val average get() = if (frames == 0) gain else sumGain / frames

    /**
     * Обработать [count] отсчётов на месте. [adapt] = false — в звуке улицы сейчас наш же голос (эхо из домофона): громкость
     * по нему не подстраивается, иначе прибавка вытягивала бы его остаток.
     */
    fun process(pcm: ShortArray, count: Int, adapt: Boolean = true) {
        if (count <= 0) return
        for (i in 0 until count) pcm[i] = hp2.step(hp.step(pcm[i].toDouble())).coerceIn(-32_767.0, 32_767.0).toInt().toShort()
        reducer?.process(pcm, count)
        var sum = 0.0
        for (i in 0 until count) sum += pcm[i].toDouble() * pcm[i]
        val rms = sqrt(sum / count)
        if (floor.speech(rms) && adapt && rms > GATE) {
            val wanted = (LEVEL / rms).coerceIn(MIN_GAIN, MAX_GAIN)
            // Вниз — быстро (громкий голос рядом с домофоном), вверх — плавно (за ≈ 1 с речи).
            gain += (wanted - gain) * if (wanted < gain) ATTACK else RISE
        }
        sumGain += gain; frames++
        for (i in 0 until count) {
            val x = presence.step(pcm[i] * gain)
            val a = abs(x)
            envelope = if (a > envelope) a else envelope * release + (1 - release) * a
            val squeeze = if (envelope <= THRESHOLD) 1.0 else (THRESHOLD + (envelope - THRESHOLD) / RATIO) / envelope
            pcm[i] = limit(x * squeeze)
        }
        howl?.process(pcm, count)
    }

    companion object {
        /** Срез гула: ниже — ветер, машины, гул сети; динамик планшета эти частоты всё равно не отдаёт, а запас громкости они занимают. */
        const val CUT_HZ = 140.0
        /** Шум улицы между словами — тише не больше чем на 12 дБ: улица остаётся слышна, тихие согласные не пропадают. */
        const val NOISE_DB = 12.0
        /** Речь гостя — к RMS ≈ −20 дБ от шкалы. */
        const val LEVEL = 3_300.0
        /**
         * До +9,5 дБ. Больше — опасно, когда домофон в одной комнате с планшетом: круг «динамик планшета → микрофон домофона»,
         * на котором ничего не вычитается, при −14 дБ уже держался бы на уровне речи (проверка [GuestVoiceTest]); на записях
         * разговоров в кабинете 25–26.11.2026 он слабее −20 дБ (по сыгранному планшетом ничего не находится).
         */
        const val MAX_GAIN = 3.0
        /** Громкий голос вплотную к домофону — тише, до −6 дБ. */
        const val MIN_GAIN = 0.5
        /** С первых слов — +6 дБ: голос гостя почти всегда тише нужного. */
        const val START_GAIN = 2.0
        private const val GATE = 60.0
        private const val ATTACK = 0.3
        private const val RISE = 0.04
        const val PRESENCE_HZ = 2_800.0
        const val PRESENCE_DB = 2.0
        private const val PRESENCE_Q = 0.8
        /** Сжатие пиков выше −9 дБ втрое: громкое «Алло!» не режет ухо. */
        private const val THRESHOLD = 12_000.0
        private const val RATIO = 3.0
        private const val RELEASE_S = 0.08
        private const val KNEE = 20_000.0
        const val CEILING = 26_000.0

        fun limit(x: Double): Short {
            val a = abs(x)
            val y = if (a <= KNEE) a else KNEE + (CEILING - KNEE) * kotlin.math.tanh((a - KNEE) / (CEILING - KNEE))
            return (if (x < 0) -y else y).toInt().coerceIn(-32_767, 32_767).toShort()
        }
    }
}
