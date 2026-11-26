package com.example.smarthomedashboard

import kotlin.math.max
import kotlin.math.min

/** Линейная часть эхоподавления: что от неё нужно движку ([KotlinEcho]). Реализации — [LinearStage] и [DualSubtractor]. */
internal interface Subtractor {
    /** Оценка эха за последний блок. */
    val echo: DoubleArray
    /** Во сколько раз (по мощности) вычитание ослабляет вход, когда собеседник молчит. */
    val gain: Double
    val echoOnly: Boolean
    /** В последнем блоке вычитание не применено: на выходе весь вход. */
    val raw: Boolean
    val lost: Boolean
    val lostWhy: String
    val adapted: Boolean
    val updates: Int
    fun reset()
    fun process(d: DoubleArray, x: DoubleArray, e: DoubleArray)
    fun impulse(out: DoubleArray)
    fun realign(blocks: Int, history: DoubleArray)
}

/**
 * Вычитание эха двумя фильтрами — по устройству WebRTC AEC3 (docs/sound-engine-tz.md).
 *
 * **Точный** фильтр учится с шагом по оценке собственной ошибки по частотам ([hError]): чем увереннее модель и чем громче
 * во входе то, что эхом не объясняется (голос собеседника), тем шаг меньше. Поэтому одновременная речь его почти не портит —
 * у прежней линейной части ([LinearStage]) модель при одновременной речи «терялась» по 5–8 раз за полторы минуты разговора
 * (записи 26.11.2026).
 *
 * **Грубый** фильтр учится быстро и без памяти об ошибке: он первым замечает, что путь эха изменился. Он же — сторож: если
 * точный разошёлся (после вычитания стало громче, чем было), точный начинает заново с грубого; если разошлись оба — с нуля.
 * На выход идёт тот из двух, чья ошибка меньше; если оба хуже входа — вход как есть.
 */
internal class DualSubtractor(val n: Int, val parts: Int, rate: Int) : Subtractor {
    private val f = 2 * n
    private val k = n + 1
    private val fft = Fft(f)
    private val re = DoubleArray(f)
    private val im = DoubleArray(f)
    private val xTime = DoubleArray(f)
    private var xRe = Array(parts) { DoubleArray(k) }
    private var xIm = Array(parts) { DoubleArray(k) }
    private val mainRe = Array(parts) { DoubleArray(k) }
    private val mainIm = Array(parts) { DoubleArray(k) }
    private val coarseRe = Array(parts) { DoubleArray(k) }
    private val coarseIm = Array(parts) { DoubleArray(k) }
    private val x2 = DoubleArray(k)
    private val hError = DoubleArray(k)
    private val eRe = DoubleArray(k)
    private val eIm = DoubleArray(k)
    private val gRe = DoubleArray(k)
    private val gIm = DoubleArray(k)
    private val yMain = DoubleArray(n)
    private val yCoarse = DoubleArray(n)
    private val eMain = DoubleArray(n)
    private val eCoarse = DoubleArray(n)
    override val echo = DoubleArray(n)

    private val gate = parts * 2.0 * n * GATE_MS
    private val startBlocks = (START_S * rate / n).toInt()
    private var blocks = 0L
    private var constrainAt = 0
    private var poorCoarse = 0
    private var mainDiverged = 0
    private var sddAct = 1.0
    private var sffAct = 1.0
    private var failing = 0
    /** 0 — на выходе точный фильтр, 1 — грубый; меняется плавно, без щелчка. */
    private var blend = 0.0

    override var gain = 1.0
        private set
    override var echoOnly = false
        private set
    override var raw = false
        private set
    override var lost = false
        private set
    override var lostWhy = ""
        private set
    override var adapted = false
        private set
    override var updates = 0
        private set

    init { reset() }

    override fun reset() {
        for (p in 0 until parts) {
            mainRe[p].fill(0.0); mainIm[p].fill(0.0); coarseRe[p].fill(0.0); coarseIm[p].fill(0.0); xRe[p].fill(0.0); xIm[p].fill(0.0)
        }
        xTime.fill(0.0); echo.fill(0.0); hError.fill(H_ERROR_MAX)
        blocks = 0; poorCoarse = 0; mainDiverged = 0; sddAct = 1.0; sffAct = 1.0; failing = 0; blend = 0.0
        gain = 1.0; echoOnly = false; raw = false; lost = false; lostWhy = ""; adapted = false; updates = 0
    }

    override fun process(d: DoubleArray, x: DoubleArray, e: DoubleArray) {
        blocks++
        pushReference(x)
        for (i in 0 until k) {
            var s = 0.0
            for (p in 0 until parts) s += xRe[p][i] * xRe[p][i] + xIm[p][i] * xIm[p][i]
            x2[i] = s
        }
        filter(mainRe, mainIm, yMain)
        filter(coarseRe, coarseIm, yCoarse)
        var sdd = 0.0; var sxx = 0.0; var e2Main = 0.0; var e2Coarse = 0.0
        for (i in 0 until n) {
            eMain[i] = d[i] - yMain[i]; eCoarse[i] = d[i] - yCoarse[i]
            sdd += d[i] * d[i]; sxx += x[i] * x[i]; e2Main += eMain[i] * eMain[i]; e2Coarse += eCoarse[i] * eCoarse[i]
        }
        if (!(e2Main.isFinite() && e2Coarse.isFinite())) { reset(); System.arraycopy(d, 0, e, 0, n); return }
        val active = sxx > n * ACTIVE
        val loud = sdd > n * LOUD_MS

        // Сторож: точный фильтр делает вход громче — он разошёлся.
        if (loud && e2Main > DIVERGED * sdd) mainDiverged++ else mainDiverged = 0
        if (mainDiverged >= DIVERGED_BLOCKS) {
            mainDiverged = 0
            if (e2Coarse < sdd) copy(coarseRe, coarseIm, mainRe, mainIm) else { clear(mainRe, mainIm); clear(coarseRe, coarseIm) }
            hError.fill(H_ERROR_MAX)
            updates++
            filter(mainRe, mainIm, yMain)
            e2Main = 0.0
            for (i in 0 until n) { eMain[i] = d[i] - yMain[i]; e2Main += eMain[i] * eMain[i] }
        }
        // Грубый надолго хуже точного (его сбила одновременная речь) — начинает с точного.
        if (active && e2Main < e2Coarse) poorCoarse++ else if (e2Coarse < e2Main) poorCoarse = 0
        if (poorCoarse >= POOR_COARSE_BLOCKS) { poorCoarse = 0; copy(mainRe, mainIm, coarseRe, coarseIm) }

        // Выход: точный, если грубый не лучше его с запасом; оба хуже входа — вход.
        val useCoarse = loud && e2Coarse < COARSE_BETTER * e2Main
        blend += ((if (useCoarse) 1.0 else 0.0) - blend) * BLEND_RATE
        var sff = 0.0
        for (i in 0 until n) {
            val y = yMain[i] + (yCoarse[i] - yMain[i]) * blend
            echo[i] = y
            e[i] = d[i] - y
            sff += e[i] * e[i]
        }
        raw = sff > sdd
        echoOnly = active && sdd > sff * max(ONLY_MIN, ONLY_PART * gain)
        if (active) quality(sdd, sff)

        adaptMain(active)
        adaptCoarse(active)
        repeat(min(2, parts)) {
            constrain(mainRe[constrainAt], mainIm[constrainAt])
            constrain(coarseRe[constrainAt], coarseIm[constrainAt])
            constrainAt = (constrainAt + 1) % parts
        }
        if (raw) System.arraycopy(d, 0, e, 0, n)
    }

    /** Насколько вычитание ослабляет вход на блоках со звуком в опоре: растёт быстро, забывается медленно. */
    private fun quality(sdd: Double, sff: Double) {
        sddAct += 0.1 * (sdd - sddAct); sffAct += 0.1 * (sff - sffAct)
        val now = sddAct / max(sffAct, 1.0)
        gain += (now - gain) * if (now > gain) 0.2 else FORGET
        // Вычитание подряд дольше 0,2 с добавляет громкости — его оценке не верим, пока не начнёт помогать снова.
        failing = if (sffAct > 1.25 * sddAct) failing + 1 else 0
        if (failing >= 12) gain = 1.0
        if (gain > PROVEN) adapted = true
    }

    /** Точный фильтр: шаг по оценке собственной ошибки [hError] — как в AEC3 (refined filter update gain). */
    private fun adaptMain(active: Boolean) {
        paddedSpectrum(eMain, eRe, eIm)
        val leak = if (blocks < startBlocks) LEAK_START else LEAK
        for (i in 0 until k) {
            val h = hError[i]
            var mu = 0.0
            if (active && x2[i] > gate) {
                val e2 = eRe[i] * eRe[i] + eIm[i] * eIm[i]
                mu = h / (0.5 * h * x2[i] + parts * e2 + 1e-9)
                hError[i] = h - 0.5 * mu * x2[i] * h
            }
            gRe[i] = mu * eRe[i]; gIm[i] = mu * eIm[i]
            // Неуверенность понемногу растёт: путь эха меняется, и модель должна успевать за ним.
            var erl = 0.0
            for (p in 0 until parts) erl += mainRe[p][i] * mainRe[p][i] + mainIm[p][i] * mainIm[p][i]
            hError[i] = (hError[i] + leak * max(erl, ERL_FLOOR)).coerceIn(H_ERROR_MIN, H_ERROR_MAX)
        }
        update(mainRe, mainIm)
    }

    /** Грубый фильтр: нормированный шаг без памяти — быстро следует за изменениями. */
    private fun adaptCoarse(active: Boolean) {
        paddedSpectrum(eCoarse, eRe, eIm)
        for (i in 0 until k) {
            val mu = if (active && x2[i] > gate) COARSE_RATE / x2[i] else 0.0
            gRe[i] = mu * eRe[i]; gIm[i] = mu * eIm[i]
        }
        update(coarseRe, coarseIm)
    }

    /** H_p += conj(X_p) · G для всех блоков модели. */
    private fun update(wRe: Array<DoubleArray>, wIm: Array<DoubleArray>) {
        for (p in 0 until parts) {
            val wr = wRe[p]; val wi = wIm[p]; val xr = xRe[p]; val xi = xIm[p]
            for (i in 0 until k) {
                wr[i] += xr[i] * gRe[i] + xi[i] * gIm[i]
                wi[i] += xr[i] * gIm[i] - xi[i] * gRe[i]
            }
        }
    }

    private fun copy(fromRe: Array<DoubleArray>, fromIm: Array<DoubleArray>, toRe: Array<DoubleArray>, toIm: Array<DoubleArray>) {
        for (p in 0 until parts) { System.arraycopy(fromRe[p], 0, toRe[p], 0, k); System.arraycopy(fromIm[p], 0, toIm[p], 0, k) }
    }

    private fun clear(wRe: Array<DoubleArray>, wIm: Array<DoubleArray>) {
        for (p in 0 until parts) { wRe[p].fill(0.0); wIm[p].fill(0.0) }
    }

    private fun pushReference(x: DoubleArray) {
        System.arraycopy(xTime, n, xTime, 0, n)
        System.arraycopy(x, 0, xTime, n, n)
        val lastRe = xRe[parts - 1]; val lastIm = xIm[parts - 1]
        for (p in parts - 1 downTo 1) { xRe[p] = xRe[p - 1]; xIm[p] = xIm[p - 1] }
        xRe[0] = lastRe; xIm[0] = lastIm
        spectrum(xTime, xRe[0], xIm[0])
    }

    private fun spectrum(time: DoubleArray, outRe: DoubleArray, outIm: DoubleArray) {
        System.arraycopy(time, 0, re, 0, f)
        im.fill(0.0)
        fft.forward(re, im)
        System.arraycopy(re, 0, outRe, 0, k)
        System.arraycopy(im, 0, outIm, 0, k)
    }

    /** Спектр блока, дополненного нулями спереди: ошибка для обучения (как в MDF). */
    private fun paddedSpectrum(block: DoubleArray, outRe: DoubleArray, outIm: DoubleArray) {
        re.fill(0.0, 0, n)
        System.arraycopy(block, 0, re, n, n)
        im.fill(0.0)
        fft.forward(re, im)
        System.arraycopy(re, 0, outRe, 0, k)
        System.arraycopy(im, 0, outIm, 0, k)
    }

    private fun filter(wRe: Array<DoubleArray>, wIm: Array<DoubleArray>, out: DoubleArray) {
        for (i in 0 until k) {
            var ar = 0.0; var ai = 0.0
            for (p in 0 until parts) {
                val wr = wRe[p][i]; val wi = wIm[p][i]; val xr = xRe[p][i]; val xi = xIm[p][i]
                ar += wr * xr - wi * xi
                ai += wr * xi + wi * xr
            }
            re[i] = ar; im[i] = ai
        }
        for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
        fft.inverse(re, im)
        System.arraycopy(re, n, out, 0, n)
    }

    /** Отклик блока — только в первой половине окна (иначе циклическая свёртка даёт ложное эхо). */
    private fun constrain(wr: DoubleArray, wi: DoubleArray) {
        System.arraycopy(wr, 0, re, 0, k); System.arraycopy(wi, 0, im, 0, k)
        for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
        fft.inverse(re, im)
        re.fill(0.0, n, f)
        im.fill(0.0)
        fft.forward(re, im)
        System.arraycopy(re, 0, wr, 0, k); System.arraycopy(im, 0, wi, 0, k)
    }

    override fun impulse(out: DoubleArray) {
        for (p in 0 until parts) {
            System.arraycopy(mainRe[p], 0, re, 0, k); System.arraycopy(mainIm[p], 0, im, 0, k)
            for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
            fft.inverse(re, im)
            System.arraycopy(re, 0, out, p * n, n)
        }
    }

    override fun realign(blocks: Int, history: DoubleArray) {
        for (w in listOf(mainRe, mainIm, coarseRe, coarseIm)) rotate(w, blocks)
        for (p in 0 until parts) {
            System.arraycopy(history, (parts - 1 - p) * n, xTime, 0, f)
            spectrum(xTime, xRe[p], xIm[p])
        }
        System.arraycopy(history, (parts - 1) * n, xTime, 0, f)
    }

    private fun rotate(w: Array<DoubleArray>, blocks: Int) {
        if (blocks > 0) {
            for (p in 0 until parts) if (p + blocks < parts) System.arraycopy(w[p + blocks], 0, w[p], 0, k) else w[p].fill(0.0)
        } else if (blocks < 0) {
            for (p in parts - 1 downTo 0) if (p + blocks >= 0) System.arraycopy(w[p + blocks], 0, w[p], 0, k) else w[p].fill(0.0)
        }
    }

    private companion object {
        /** Опора «звучит» — как у прежней линейной части: громче −55 дБ от шкалы. */
        const val ACTIVE = 3_600.0
        /** Частота опоры учит фильтр, только если на ней есть звук (средний квадрат на отсчёт). */
        const val GATE_MS = 400.0
        /** Вход «слышен» (средний квадрат): тише — сравнивать фильтры не по чему. */
        const val LOUD_MS = 900.0
        const val H_ERROR_MIN = 1e-5
        const val H_ERROR_MAX = 2.0
        /** Рост неуверенности за блок, в долях силы модели: после схождения и в первые секунды. */
        const val LEAK = 5e-5
        const val LEAK_START = 0.05
        const val START_S = 1.5
        const val ERL_FLOOR = 1e-4
        const val COARSE_RATE = 0.7
        /** Точный «разошёлся»: после вычитания в полтора раза громче входа столько блоков подряд. */
        const val DIVERGED = 1.5
        const val DIVERGED_BLOCKS = 3
        const val POOR_COARSE_BLOCKS = 5
        /** Грубый идёт на выход, если его ошибка меньше 0,9 ошибки точного. */
        const val COARSE_BETTER = 0.9
        const val BLEND_RATE = 0.5
        const val ONLY_MIN = 1.6
        const val ONLY_PART = 0.6
        const val FORGET = 0.0002
        const val PROVEN = 3.2
    }
}

/** Какая линейная часть у движка: прежняя ([LinearStage]) или двухфильтровая ([DualSubtractor]). Меняется до начала разговора. */
internal object EchoCore {
    @Volatile var dual: Boolean = System.getenv("ECHO_DUAL") == "1"
}
