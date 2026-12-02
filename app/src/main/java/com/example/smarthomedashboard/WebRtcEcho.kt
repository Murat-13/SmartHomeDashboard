package com.example.smarthomedashboard

import kotlin.math.log10

/**
 * Модуль обработки звука WebRTC (библиотека `libshd_apm.so`, сборка — tools/webrtc-apm) — второй движок эхоподавления
 * (ТЗ docs/sound-engine-tz.md). Кадры — 10 мс, 16 кГц, моно.
 */
internal object WebRtcApm {
    const val FRAME = 160

    /** Как загрузить библиотеку; тесты на компьютере подставляют свою сборку (в приложении — только из APK). */
    @Volatile internal var load: () -> Unit = { System.loadLibrary("shd_apm") }

    /** Библиотека загрузилась (её нет для 32-разрядных x86 — там работает свой движок). */
    val available: Boolean by lazy { try { load(); true } catch (_: UnsatisfiedLinkError) { false } }

    /** [noise]: 0 — без шумоподавления, 1…4 — от слабого до очень сильного; [gain] — автоусиление по речи с ограничителем. */
    @JvmStatic external fun create(echo: Boolean, noise: Int, highPass: Boolean, gain: Boolean): Long
    @JvmStatic external fun reverse(handle: Long, frame: ShortArray): Int
    @JvmStatic external fun process(handle: Long, frame: ShortArray): Int
    @JvmStatic external fun stats(handle: Long, out: DoubleArray)
    @JvmStatic external fun destroy(handle: Long)
}

/**
 * Эхоподавление WebRTC (AEC3) за интерфейсом [EchoEngine]. Опора приходит уже выровненной нашим поиском сдвига
 * ([DelayFinder]): на задержки домофона 0,6–1,5 с AEC3 не рассчитан, остаток в десятки миллисекунд и расхождение часов он
 * находит сам. Модель пути эха и «ошибку времени» наружу не показывает — контур сдвиг по ним не подстраивает.
 *
 * Блоки контура — [block] отсчётов, кадры WebRTC — 160: между ними очереди; задержка та же, что у своего движка, — блок.
 */
internal class WebRtcEcho(override val block: Int, private val profile: Profile = Profile.ECHO) : EchoEngine {
    /**
     * Что модуль делает кроме эхоподавления. При выборе WebRTC (решение владельца 27.11.2026: «максимально профессиональный
     * вариант») микрофон идёт через него целиком: срез гула, эхо, шум, автоусиление по речи; звук улицы — эхо.
     */
    class Profile(val noise: Int, val highPass: Boolean, val gain: Boolean) {
        /** Модуль меняет звук и без эха (шум, гул, громкость): тогда и без опоры звук идёт через него. */
        val cleans get() = noise > 0 || highPass || gain

        companion object {
            val ECHO = Profile(0, false, false)
            /**
             * Микрофон планшета: всё. Шумоподавление — уровень 1, в обёртке `shd_apm.cc` это слабое (`kLow`), а не среднее, как
             * здесь было написано с 29.11.2026 до 02.12.2026: на «очень высокой» на ночных проверочных записях 27.11.2026 голос
             * хозяина почти пропадал в 5–22 % четвертей секунды, когда он говорил один, на уровне 1 — в 3–16 %; эхо гостя при этом
             * громче в среднем на 1 дБ (прогон [MicChainReplayTest] на пяти записях, 29.11.2026). Владелец слушал именно уровень 1 —
             * он не меняется.
             */
            val MICROPHONE = Profile(1, true, true)
            /**
             * Звук с улицы: только эхо. Шум на приёме не чистится — это дело передающей стороны (домофона), а на ночной записи
             * 27.11.2026 шумоподавление здесь съедало слова гостя: почти пропадало 18–20 % четвертей секунды вместо 13 %.
             * Громкость гостя тоже не трогаем — её задаёт громкость планшета.
             */
            val STREET = Profile(0, false, false)
        }
    }

    private fun create() = WebRtcApm.create(true, profile.noise, profile.highPass, profile.gain)
    private var handle = create()
    private val refQueue = ShortFifo(4 * block)
    private val capQueue = ShortFifo(4 * block)
    private val outQueue = ShortFifo(8 * block)
    private val frame = ShortArray(WebRtcApm.FRAME)
    private val ref = ShortArray(WebRtcApm.FRAME)
    private val shorts = ShortArray(block)
    private val silence = DoubleArray(block)
    private val numbers = DoubleArray(3)
    private var blocks = 0
    private var erle = 0.0
    private var seen = 0
    override val latency get() = block
    override val taps get() = block
    override var echoDominant = false
        private set
    override var echoOnly = false
        private set
    override val converged get() = erle >= CONVERGED_DB
    override val lost get() = false
    override val linearDb get() = erle

    init {
        check(handle != 0L) { "Модуль WebRTC не создан" }
        outQueue.push(ShortArray(block), block, Int.MAX_VALUE)
    }

    private fun toShorts(from: DoubleArray, gain: Double = 1.0): ShortArray {
        for (i in 0 until block) shorts[i] = (from[i] * gain).coerceIn(-32_768.0, 32_767.0).toInt().toShort()
        return shorts
    }

    private fun emit(out: DoubleArray) {
        val got = outQueue.pop(shorts, block)
        for (i in 0 until block) out[i] = if (i < got) shorts[i].toDouble() else 0.0
    }

    @Synchronized override fun process(capture: DoubleArray, reference: DoubleArray, out: DoubleArray) {
        if (handle == 0L) { bypass(capture, 1.0, out); return }
        refQueue.push(toShorts(reference), block, Int.MAX_VALUE)
        capQueue.push(toShorts(capture), block, Int.MAX_VALUE)
        var refPower = 0.0; var inPower = 0.0; var outPower = 0.0
        while (capQueue.size >= WebRtcApm.FRAME && refQueue.size >= WebRtcApm.FRAME) {
            refQueue.pop(ref, WebRtcApm.FRAME)
            capQueue.pop(frame, WebRtcApm.FRAME)
            for (i in 0 until WebRtcApm.FRAME) { refPower += ref[i].toDouble() * ref[i]; inPower += frame[i].toDouble() * frame[i] }
            WebRtcApm.reverse(handle, ref)
            WebRtcApm.process(handle, frame)
            for (i in 0 until WebRtcApm.FRAME) outPower += frame[i].toDouble() * frame[i]
            outQueue.push(frame, WebRtcApm.FRAME, Int.MAX_VALUE)
        }
        // «Только эхо»: опора звучит, а от входа после очистки осталось меньше десятой доли мощности.
        val active = refPower > WebRtcApm.FRAME * ACTIVE_POWER
        // С автоусилением громкость выхода с входом не сравнить: «только эхо» этим способом не видно.
        echoOnly = !profile.gain && active && outPower < ECHO_ONLY * inPower
        echoDominant = echoOnly
        if (++blocks % STATS_BLOCKS == 0) {
            WebRtcApm.stats(handle, numbers)
            if (!numbers[0].isNaN()) erle = numbers[0]
        }
        // Показатель вычитания модуль отдаёт не сразу и не всегда: считаем и сами — по блокам «только эхо».
        if (echoOnly && inPower > 0 && outPower > 0 && erle == 0.0 && ++seen >= SEEN_BLOCKS) erle = 10 * log10(inPower / outPower)
        emit(out)
    }

    @Synchronized override fun bypass(capture: DoubleArray, gain: Double, out: DoubleArray) {
        if (handle != 0L && profile.cleans) {
            // Сдвиг ещё не найден, но голос хозяина всё равно идёт через срез гула, шумоподавление и автоусиление — с пустой
            // опорой: иначе до захвата эха (тихо у калитки, гость молчит) голос шёл без них, а после захвата громкость и тембр
            // менялись скачком. Приглушение поиска — после модуля, чтобы автоусиление не поднимало его обратно.
            process(capture, silence, out)
            if (gain != 1.0) for (i in 0 until block) out[i] *= gain
            return
        }
        outQueue.push(toShorts(capture, gain), block, Int.MAX_VALUE)
        echoOnly = false; echoDominant = false
        emit(out)
    }

    /** Сдвиг найден заново: модуль начинает с чистого листа — прежняя модель относится к другому месту опоры. */
    @Synchronized override fun reset() {
        if (handle == 0L) return
        WebRtcApm.destroy(handle)
        handle = create()
        erle = 0.0; seen = 0
    }

    override fun model(out: DoubleArray) = false
    override fun timing() = 0.0
    override fun realign(blocks: Int, history: DoubleArray) {}

    /** Освободить модуль (конец разговора); опоздавший кадр другого потока после этого проходит без очистки. */
    @Synchronized override fun release() { if (handle != 0L) WebRtcApm.destroy(handle); handle = 0 }

    protected fun finalize() = release()

    private companion object {
        const val ACTIVE_POWER = 150.0 * 150.0
        const val ECHO_ONLY = 0.1
        const val CONVERGED_DB = 3.0
        const val STATS_BLOCKS = 32
        const val SEEN_BLOCKS = 30
    }
}
