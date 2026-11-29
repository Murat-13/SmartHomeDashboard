package com.example.smarthomedashboard

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Эхоподавление для одновременного разговора через домофон (docs/talk-tz.md, «Одновременный разговор»).
 *
 * Два контура, у каждого свой опорный сигнал:
 * - **ближний** — звук улицы из динамика планшета попадает в микрофон планшета; опора — то, что записано в динамик;
 * - **дальний** — наш голос из динамика домофона попадает в его же микрофон и возвращается в звуке улицы через
 *   0,5–1,3 с; опора — то, что реально отправлено в домофон.
 *
 * Движок свой, на Kotlin (решение владельца 20.11.2026: без нативных библиотек), по опубликованным алгоритмам того же
 * класса, что SpeexDSP: адаптивный фильтр в частотной области с разбиением на блоки (MDF, Soo & Pang 1990) с шагом
 * обучения, устойчивым к одновременной речи (Valin 2007), два фильтра — рабочий и обучаемый; после него — подавитель
 * остатка эха по спектру с «комфортным» шумом. Движок стоит за интерфейсом [EchoEngine]: его можно заменить (например,
 * на WebRTC AEC3), не трогая остальное.
 *
 * Выравнивание — по номерам отсчётов, а не по часам: домофон играет присланное подряд, поэтому сдвиг между потоком
 * «отправлено» и потоком «вернулось» постоянен, пока его очередь не опустела; сдвиг ищет [DelayFinder] по огибающим.
 * В этом файле нет зависимостей от Android — всё проверяется обычными тестами на модели тракта.
 */
internal class Fft(val size: Int) {
    private val bits = Integer.numberOfTrailingZeros(size)
    private val rev = IntArray(size) { Integer.reverse(it) ushr (32 - bits) }
    private val cosT = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sinT = DoubleArray(size / 2) { sin(2 * PI * it / size) }

    init { require(size >= 4 && size and (size - 1) == 0) { "Размер БПФ — степень двойки, а не $size" } }

    fun forward(re: DoubleArray, im: DoubleArray) = run(re, im, -1.0)

    fun inverse(re: DoubleArray, im: DoubleArray) {
        run(re, im, 1.0)
        val s = 1.0 / size
        for (i in 0 until size) { re[i] *= s; im[i] *= s }
    }

    private fun run(re: DoubleArray, im: DoubleArray, sign: Double) {
        for (i in 0 until size) {
            val j = rev[i]
            if (j > i) { val r = re[i]; re[i] = re[j]; re[j] = r; val m = im[i]; im[i] = im[j]; im[j] = m }
        }
        var len = 2
        while (len <= size) {
            val half = len / 2
            val step = size / len
            var i = 0
            while (i < size) {
                var k = 0
                for (j in 0 until half) {
                    val wr = cosT[k]; val wi = sign * sinT[k]
                    val a = i + j; val b = a + half
                    val tr = re[b] * wr - im[b] * wi; val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                    k += step
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Опорный сигнал с абсолютной нумерацией отсчётов: кольцо на несколько секунд. Пишет один поток (отправка в домофон
 * или воспроизведение), читает другой (эхоподавление). Для каждого записанного куска помнится время записи — по нему
 * считается, через сколько эхо возвращается на самом деле.
 */
internal class RefTap(val rate: Int, seconds: Int = 8) {
    private val buf = ShortArray(rate * seconds)
    private val markEnd = LongArray(MARKS)
    private val markTime = LongArray(MARKS)
    private var markHead = 0
    internal var clock: () -> Long = System::nanoTime
    @Volatile var total = 0L
        private set

    @Synchronized fun write(pcm: ShortArray, count: Int) {
        var at = (total % buf.size).toInt()
        for (i in 0 until count) { buf[at] = pcm[i]; at++; if (at == buf.size) at = 0 }
        total += count
        markEnd[markHead] = total; markTime[markHead] = clock()
        markHead = (markHead + 1) % MARKS
    }

    /** Отсчёты с номера [from]; чего ещё нет или что уже затёрто — нули. */
    @Synchronized fun read(from: Long, out: DoubleArray, offset: Int, count: Int) {
        val oldest = max(0L, total - buf.size)
        for (i in 0 until count) {
            val index = from + i
            out[offset + i] = if (index < oldest || index >= total) 0.0 else buf[(index % buf.size).toInt()].toDouble()
        }
    }

    /** Когда был записан отсчёт с номером [index] (время [clock]); 0 — неизвестно. */
    @Synchronized fun timeOf(index: Long): Long {
        var best = 0L
        var bestEnd = Long.MAX_VALUE
        for (i in 0 until MARKS) {
            val end = markEnd[i]
            if (end > index && end < bestEnd) { bestEnd = end; best = markTime[i] }
        }
        return best
    }

    private companion object { const val MARKS = 512 }
}

/** Движок эхоподавления — «розетка»: блок за блоком, опорный сигнал уже выровнен (эхо отстаёт от него на 0…[taps]). */
internal interface EchoEngine {
    /** Длина блока в отсчётах. */
    val block: Int
    /** На сколько отсчётов выход отстаёт от входа. */
    val latency: Int
    /** Длина модели пути эха в отсчётах. */
    val taps: Int
    fun process(capture: DoubleArray, reference: DoubleArray, out: DoubleArray)
    /**
     * Осторожный режим на следующий блок: где сейчас эхо, известно неточно (модель потеряна, сдвиг перепроверяется). [fresh] —
     * самый свежий блок опоры (без выравнивания), [level] — во сколько раз эхо бывает тише опоры по мощности, с запасом; 0 — режим
     * выключен. Эхо ждём от [ageFrom] до [ageTo] блоков назад (прежнее место) и, слабее, где угодно.
     */
    fun caution(fresh: DoubleArray?, level: Double, ageFrom: Int = 0, ageTo: Int = Int.MAX_VALUE) {}
    /** Без опорного сигнала (сдвиг ещё не найден): пропустить с усилением [gain], сохранив ту же задержку. */
    fun bypass(capture: DoubleArray, gain: Double, out: DoubleArray)
    fun reset()
    /** Модель пути эха во времени ([taps] отсчётов) → [out]; false — модели нет (не сошлась или движок её не показывает). */
    fun model(out: DoubleArray): Boolean
    /**
     * На сколько отсчётов настоящее эхо в среднем отстаёт от модели (минус — опережает) с прошлого вызова; 0 — нет
     * данных. По этому числу контур подстраивает сдвиг и скорость его ухода (расхождение часов).
     */
    fun timing(): Double
    /** Выравнивание сдвинуто на [blocks] блоков (плюс — опора стала старше); [history] — опора за [taps] + блок до текущего места. */
    fun realign(blocks: Int, history: DoubleArray)
    /** В последнем блоке почти всё, что было на входе, — эхо (а не голос собеседника). */
    val echoDominant: Boolean
    /** В последнем блоке, по оценке вычитания, только эхо — собеседник молчит (по таким блокам меряется подавление). */
    val echoOnly: Boolean
    /** Модель пути эха сошлась (линейная часть работает). */
    val converged: Boolean
    /** Модель была, но теперь добавляет ложное эхо: путь изменился (например, сдвиг скакнул). */
    val lost: Boolean
    /** Насколько вычитание (линейная часть) ослабляет эхо, когда собеседник молчит, дБ. */
    val linearDb: Double
    /** Конец разговора: освободить то, что движок держит вне памяти Java (у своего движка такого нет). */
    fun release() {}
}

/**
 * Линейная часть: адаптивный фильтр в частотной области из [parts] блоков по [n] отсчётов (MDF). Обучается «фоновый»
 * фильтр; «рабочий» получает его копию, только когда фоновый заметно лучше, — одновременная речь не портит рабочий.
 * Шаг обучения по частотам ≈ (остаток эха) / (ошибка): когда говорит собеседник, ошибка большая — шаг малый.
 */
internal class LinearStage(val n: Int, val parts: Int, rate: Int) : Subtractor {
    private val f = 2 * n
    private val k = n + 1
    private val fft = Fft(f)
    private val re = DoubleArray(f)
    private val im = DoubleArray(f)
    private val xTime = DoubleArray(f)
    private var xRe = Array(parts) { DoubleArray(k) }
    private var xIm = Array(parts) { DoubleArray(k) }
    private val fgRe = Array(parts) { DoubleArray(k) }
    private val fgIm = Array(parts) { DoubleArray(k) }
    private val bgRe = Array(parts) { DoubleArray(k) }
    private val bgIm = Array(parts) { DoubleArray(k) }
    private val eRe = DoubleArray(k)
    private val eIm = DoubleArray(k)
    private val power = DoubleArray(k)
    private val prop = DoubleArray(parts)
    private val eh = DoubleArray(k)
    private val yh = DoubleArray(k)
    private val rf = DoubleArray(k)
    private val yf = DoubleArray(k)
    private val step = DoubleArray(k)
    private val yBg = DoubleArray(n)
    private val eBg = DoubleArray(n)
    /** Оценка эха рабочим фильтром за последний блок. */
    override val echo = DoubleArray(n)

    private val specAverage = n.toDouble() / rate
    private val beta0 = 2.0 * n / rate
    private val betaMax = 0.5 * n / rate
    private var peyAvg = 1.0
    private var pyyAvg = 1.0
    private var sumAdapt = 0.0
    private var davg1 = 0.0
    private var davg2 = 0.0
    private var dvar1 = 0.0
    private var dvar2 = 0.0
    private var broken = 0
    private var constrainAt = 0
    private var sddAct = 1.0
    private var sffAct = 1.0
    private var seeAct = 1.0
    private var failing = 0
    private var strength = 0.0
    private var current = 0.0
    private val usualRef = DoubleArray(k)
    private var clock = 0L
    private var poorRun = 0
    private var poorAt = 0L
    private var shallow = 0
    /**
     * Во сколько раз рабочий фильтр ослабляет эхо (по мощности), когда говорим только мы: растёт быстро, падает
     * медленно — одновременная речь (ошибка большая не из-за фильтра) оценку почти не трогает.
     */
    override var gain = 1.0
        private set
    /**
     * В последнем блоке, судя по всему, только эхо (собеседник молчит): рабочий фильтр ослабил вход почти так же, как
     * умеет в лучшем случае. При голосе собеседника ошибка заметно больше — признак пропадает.
     */
    override var echoOnly = false
        private set
    /** В последнем блоке вычитание не применено (сделало бы хуже): на выходе весь вход, эхо в нём целиком. */
    override var raw = false
        private set
    /** Рабочий фильтр добавляет ложное эхо (путь изменился); снимается, когда фильтр снова помогает. */
    override var lost = false
        private set
    /** Почему модель признана потерянной (для журнала). */
    override var lostWhy = ""
        private set
    /** Доля эха, остающаяся после вычитания (0…1): по ней подавитель оценивает остаток. */
    var leak = 0.0
        private set
    override var adapted = false
        private set
    /** Сколько раз рабочий фильтр получал копию обученного. */
    override var updates = 0
        private set

    init { reset() }

    override fun reset() {
        for (p in 0 until parts) { fgRe[p].fill(0.0); fgIm[p].fill(0.0); bgRe[p].fill(0.0); bgIm[p].fill(0.0); xRe[p].fill(0.0); xIm[p].fill(0.0) }
        xTime.fill(0.0); power.fill(1.0); eh.fill(0.0); yh.fill(0.0); echo.fill(0.0)
        peyAvg = 1.0; pyyAvg = 1.0; sumAdapt = 0.0; leak = 0.0; adapted = false; updates = 0
        davg1 = 0.0; davg2 = 0.0; dvar1 = 0.0; dvar2 = 0.0; broken = 0
        sddAct = 1.0; sffAct = 1.0; seeAct = 1.0; failing = 0; gain = 1.0; echoOnly = false; lost = false; strength = 0.0; current = 0.0; poorRun = 0; shallow = 0; raw = false; usualRef.fill(0.0)
        // До схождения шаг поровну по блокам: где главный отклик, заранее неизвестно.
        prop.fill(1.0 / parts)
    }

    /** Блок опоры [x] и блок входа [d] → ошибка рабочего фильтра в [e] (вход минус оценка эха), оценка эха — в [echo]. */
    override fun process(d: DoubleArray, x: DoubleArray, e: DoubleArray) {
        clock++
        pushReference(x)
        val ss = 0.35 / parts
        val x0r = xRe[0]; val x0i = xIm[0]
        for (i in 0 until k) power[i] = (1 - ss) * power[i] + 1 + ss * (x0r[i] * x0r[i] + x0i[i] * x0i[i])
        filter(fgRe, fgIm, echo)
        filter(bgRe, bgIm, yBg)
        var sff = 0.0; var see = 0.0; var sdd = 0.0; var sxx = 0.0; var syy = 0.0; var sey = 0.0; var dbf = 10.0
        for (i in 0 until n) {
            e[i] = d[i] - echo[i]
            eBg[i] = d[i] - yBg[i]
            sff += e[i] * e[i]; see += eBg[i] * eBg[i]; sdd += d[i] * d[i]; sxx += x[i] * x[i]
            syy += yBg[i] * yBg[i]; sey += eBg[i] * yBg[i]
            val diff = echo[i] - yBg[i]
            dbf += diff * diff
        }
        raw = false
        if (!(sff.isFinite() && see.isFinite() && syy.isFinite())) { reset(); for (i in 0 until n) e[i] = d[i]; return }
        when (switchFilters(sff, see, dbf)) {
            1 -> { for (i in 0 until n) { e[i] = eBg[i]; echo[i] = yBg[i] }; sff = see; weigh(sdd, see, syy, sxx) }
            -1 -> {
                // Обученный фильтр заметно хуже рабочего (испорчен одновременной речью) — начать снова с рабочего.
                for (i in 0 until n) { eBg[i] = e[i]; yBg[i] = echo[i] }
                see = sff; syy = 0.0; sey = 0.0
                for (i in 0 until n) { syy += yBg[i] * yBg[i]; sey += eBg[i] * yBg[i] }
            }
        }
        if (sxx > n * ACTIVE) for (i in 0 until k) usualRef[i] += USUAL_RATE * (x0r[i] * x0r[i] + x0i[i] * x0i[i] - usualRef[i])
        echoOnly = sxx > n * ACTIVE && sdd > sff * max(ONLY_MIN, ONLY_PART * gain)
        if (sxx > n * ACTIVE) quality(sdd, sff, see)
        adapt(sxx, see, syy, sey)
        // Рабочий фильтр хуже, чем ничего (эхо изменилось, а обученный ещё не готов), — не портить вход.
        broken = if (sff > sdd + n * 10_000.0) broken + 1 else 0
        if (broken >= 50) { reset(); for (i in 0 until n) e[i] = d[i]; return }
        // Вычитание сделало бы громче (громкий пик — динамик исказил; путь изменился): вход не трогаем, но оценку эха
        // оставляем — подавитель должен знать, что эхо здесь есть, и целиком.
        raw = sff > sdd
        if (raw) System.arraycopy(d, 0, e, 0, n)
    }

    /**
     * Рабочий фильтр обновился: если модель разом «обмелела» (отклик стал втрое слабее привычного), значит эха на
     * прежнем месте больше нет — сдвиг скакнул. Модели не верим, пока она снова не начнёт ослаблять вход.
     */
    private fun weigh(sdd: Double, see: Double, syy: Double, sxx: Double) {
        // Сила отклика — усиление пути для обычного спектра опоры: частоты, где в опоре пусто (там коэффициенты
        // ничем не определены и гуляют), в счёт не идут.
        var now = 0.0; var weight = 1e-9
        for (i in 0 until k) weight += usualRef[i]
        for (p in 0 until parts) { val wr = fgRe[p]; val wi = fgIm[p]; for (i in 0 until k) now += (wr[i] * wr[i] + wi[i] * wi[i]) * usualRef[i] }
        now /= weight
        // Второй признак: рабочий фильтр меняется раз за разом (обученный каждый раз «значимо лучше»), модель обещает
        // заметное эхо, а вход всё равно не ослабляется. При голосе собеседника так не бывает — тогда обученный не
        // лучше и замен нет. Блоки, где эха по модели почти нет (паузы, один фон), в счёт не идут.
        if (sxx > n * ACTIVE && syy > 0.25 * sdd && syy > n * POOR_LEVEL) {
            if (sdd > POOR_GAIN * see) poorRun = 0
            else { poorRun = if (clock - poorAt < POOR_WINDOW) poorRun + 1 else 1; poorAt = clock }
        }
        current = now
        // «Обмелела» — три замены подряд слабее привычного втрое (одна слабая замена после долгой одновременной речи
        // ещё ничего не значит: обученный фильтр просто не успел восстановиться).
        shallow = if (now < COLLAPSE * strength) shallow + 1 else 0
        if (gain > PROVEN && (shallow >= SHALLOW_RUN || poorRun >= POOR_RUN)) {
            lostWhy = if (poorRun >= POOR_RUN) "замены фильтра не помогают" else "отклик модели обмелел"
            lost = true; gain = 1.0; sddAct = 1.0; sffAct = 1.0; strength = now; poorRun = 0; shallow = 0
        }
    }

    /** Блок, в котором в опоре есть звук: насколько фильтры ослабляют вход. */
    private fun quality(sdd: Double, sff: Double, see: Double) {
        sddAct += 0.1 * (sdd - sddAct); sffAct += 0.1 * (sff - sffAct); seeAct += 0.1 * (see - seeAct)
        val now = sddAct / max(sffAct, 1.0)
        gain += (now - gain) * if (now > gain) 0.2 else FORGET
        // Рабочий фильтр добавляет ложное эхо подряд дольше 0,2 с — его оценке больше не верим: подавитель считает
        // эхом всё, что звучало в опоре, пока фильтр не начнёт помогать снова. Сдвиг при этом не трогаем: так бывает и
        // без скачка задержки (фильтр подпортила долгая одновременная речь).
        failing = if (sffAct > 1.25 * sddAct) failing + 1 else 0
        if (failing >= 12) gain = 1.0
        if (gain > 2.0) lost = false
        // Привычная сила отклика — среднее за последние секунды речи (ранний «перелёт» обучения быстро забывается).
        strength += STRENGTH_RATE * (current - strength)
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

    /** Спектр блока, дополненного нулями спереди (как в MDF): ошибка и оценка эха для обучения. */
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

    /** Рабочий фильтр ← обученный, если тот значимо лучше (1); обученный ← рабочий, если он значимо хуже (−1); иначе 0. */
    private fun switchFilters(sff: Double, see: Double, dbf: Double): Int {
        val gain = sff - see
        davg1 = 0.6 * davg1 + 0.4 * gain
        davg2 = 0.85 * davg2 + 0.15 * gain
        dvar1 = 0.36 * dvar1 + 0.16 * sff * dbf
        dvar2 = 0.7225 * dvar2 + 0.0225 * sff * dbf
        val better = gain * abs(gain) > sff * dbf || davg1 * abs(davg1) > 0.5 * dvar1 || davg2 * abs(davg2) > 0.25 * dvar2
        if (better) {
            for (p in 0 until parts) { System.arraycopy(bgRe[p], 0, fgRe[p], 0, k); System.arraycopy(bgIm[p], 0, fgIm[p], 0, k) }
            davg1 = 0.0; davg2 = 0.0; dvar1 = 0.0; dvar2 = 0.0
            updates++
            return 1
        }
        val worse = -gain * abs(gain) > BACKTRACK * sff * dbf || -davg1 * abs(davg1) > BACKTRACK * dvar1 ||
            -davg2 * abs(davg2) > BACKTRACK * dvar2
        if (worse) {
            for (p in 0 until parts) { System.arraycopy(fgRe[p], 0, bgRe[p], 0, k); System.arraycopy(fgIm[p], 0, bgIm[p], 0, k) }
            davg1 = 0.0; davg2 = 0.0; dvar1 = 0.0; dvar2 = 0.0
            return -1
        }
        return 0
    }

    private fun adapt(sxx: Double, seeIn: Double, syy: Double, sey: Double) {
        val see = max(seeIn, n * 100.0)
        paddedSpectrum(eBg, eRe, eIm)
        for (i in 0 until k) rf[i] = eRe[i] * eRe[i] + eIm[i] * eIm[i]
        // Оценка эха обученным фильтром — в спектр (через общий буфер), только мощность.
        re.fill(0.0, 0, n); System.arraycopy(yBg, 0, re, n, n); im.fill(0.0)
        fft.forward(re, im)
        var pey = 0.0; var pyy = 0.0
        for (i in 0 until k) {
            yf[i] = re[i] * re[i] + im[i] * im[i]
            val eCur = rf[i] - eh[i]; val yCur = yf[i] - yh[i]
            pey += eCur * yCur; pyy += yCur * yCur
            eh[i] = (1 - specAverage) * eh[i] + specAverage * rf[i]
            yh[i] = (1 - specAverage) * yh[i] + specAverage * yf[i]
        }
        pyy = sqrt(pyy)
        pey = if (pyy > 0) pey / pyy else 0.0
        val alpha = min(beta0 * syy, betaMax * see) / see
        peyAvg = (1 - alpha) * peyAvg + alpha * pey
        pyyAvg = (1 - alpha) * pyyAvg + alpha * pyy
        if (pyyAvg < 1.0) pyyAvg = 1.0
        if (peyAvg < MIN_LEAK * pyyAvg) peyAvg = MIN_LEAK * pyyAvg
        if (peyAvg > pyyAvg) peyAvg = pyyAvg
        leak = peyAvg / pyyAvg

        var rer = (0.0001 * sxx + 3.0 * leak * syy) / see
        // Ошибка заметно повторяет оценку эха — фильтр недооценивает эхо, учить быстрее. Слабое совпадение (до 0,15)
        // бывает и случайно, когда во входе голос собеседника, — оно шаг не поднимает.
        val bound = sey * sey / (1.0 + see * syy)
        if (bound > LIKE_ECHO && rer < bound) rer = bound
        if (rer > 0.5) rer = 0.5
        // В рабочий режим — когда обученный фильтр уже заметно ослабляет вход (больше 4 дБ) и в любом случае после
        // полутора секунд быстрого шага: дольше им учить нельзя — при одновременной речи он портит фильтр.
        if (!adapted && sumAdapt > parts && (sddAct > 2.5 * seeAct || sumAdapt > BOOT_LIMIT * parts)) adapted = true
        val active = sxx > n * ACTIVE

        if (adapted) {
            // Нижняя граница шага — только пока эхо составляет заметную часть входа. Когда голос собеседника намного
            // громче эха (на записи разговора 20.11.2026 — на 12–20 дБ у микрофона планшета), даже малый постоянный
            // шаг за секунды учил фильтр вычитать этот голос; потом модель признавалась потерянной.
            val low = if (active) MIN_STEP * min(1.0, 4 * syy / see) else 0.0
            for (i in 0 until k) {
                val e = rf[i] + 1
                var r = leak * yf[i]
                if (r > 0.5 * e) r = 0.5 * e
                r = max(0.7 * r + 0.3 * rer * e, low * e)
                step[i] = r / (e * (power[i] + 10))
            }
            proportion()
        } else {
            // Быстрый старт: шаг тем меньше, чем ошибка громче опоры (говорит собеседник).
            var rate = 0.0
            if (active) rate = BOOT * min(sxx, see) / see
            for (i in 0 until k) step[i] = rate / (power[i] + 10)
            sumAdapt += rate
            // Как только в модели проступил отклик — больше шага тому блоку, где он.
            if (updates > 0) proportion()
        }
        for (p in 0 until parts) {
            val wr = bgRe[p]; val wi = bgIm[p]; val xr = xRe[p]; val xi = xIm[p]; val g = prop[p]
            for (i in 0 until k) {
                val s = g * step[i]
                wr[i] += s * (xr[i] * eRe[i] + xi[i] * eIm[i])
                wi[i] += s * (xr[i] * eIm[i] - xi[i] * eRe[i])
            }
        }
        // Ограничение: отклик каждого блока — только в первой половине окна (иначе циклическая свёртка даёт ложное эхо).
        // По два блока за раз по кругу: дёшево, а накопиться ошибке некогда.
        repeat(min(2, parts)) {
            constrain(bgRe[constrainAt], bgIm[constrainAt])
            constrainAt = (constrainAt + 1) % parts
        }
    }

    /** После схождения — больше шага тем блокам, где отклик сильнее. */
    private fun proportion() {
        var maxSum = 1.0
        for (p in 0 until parts) {
            var s = 1.0
            val wr = bgRe[p]; val wi = bgIm[p]
            for (i in 0 until k) s += wr[i] * wr[i] + wi[i] * wi[i]
            prop[p] = sqrt(s)
            if (prop[p] > maxSum) maxSum = prop[p]
        }
        var sum = 1.0
        for (p in 0 until parts) { prop[p] += 0.1 * maxSum; sum += prop[p] }
        for (p in 0 until parts) prop[p] = 0.99 * prop[p] / sum
    }

    private fun constrain(wr: DoubleArray, wi: DoubleArray) {
        System.arraycopy(wr, 0, re, 0, k); System.arraycopy(wi, 0, im, 0, k)
        for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
        fft.inverse(re, im)
        re.fill(0.0, n, f)
        im.fill(0.0)
        fft.forward(re, im)
        System.arraycopy(re, 0, wr, 0, k); System.arraycopy(im, 0, wi, 0, k)
    }

    /** Отклик рабочего фильтра во времени ([parts] × [n] отсчётов) — чтобы найти главный отклик. */
    override fun impulse(out: DoubleArray) {
        for (p in 0 until parts) {
            System.arraycopy(fgRe[p], 0, re, 0, k); System.arraycopy(fgIm[p], 0, im, 0, k)
            for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
            fft.inverse(re, im)
            System.arraycopy(re, 0, out, p * n, n)
        }
    }

    /**
     * Выравнивание сдвинулось на [blocks] блоков: отклики блоков переезжают на соседние места (модель не теряется), а
     * спектры опоры пересчитываются по [history] — опоре за ([parts] + 1) блоков до текущего места при новом сдвиге.
     */
    override fun realign(blocks: Int, history: DoubleArray) {
        for (w in listOf(fgRe, fgIm, bgRe, bgIm)) rotate(w, blocks)
        for (p in 0 until parts) {
            // Блок p назад: окно из двух блоков, кончающееся за p блоков до конца истории.
            System.arraycopy(history, (parts - 1 - p) * n, xTime, 0, f)
            spectrum(xTime, xRe[p], xIm[p])
        }
        System.arraycopy(history, (parts - 1) * n, xTime, 0, f)
    }

    private fun rotate(w: Array<DoubleArray>, blocks: Int) {
        if (blocks > 0) {
            // Опора стала старше — отклик в модели ближе к началу.
            for (p in 0 until parts) if (p + blocks < parts) System.arraycopy(w[p + blocks], 0, w[p], 0, k) else w[p].fill(0.0)
        } else if (blocks < 0) {
            for (p in parts - 1 downTo 0) if (p + blocks >= 0) System.arraycopy(w[p + blocks], 0, w[p], 0, k) else w[p].fill(0.0)
        }
    }

    private companion object {
        const val MIN_LEAK = 0.005
        const val BACKTRACK = 4.0
        /**
         * Опора «звучит»: громче −55 дБ от шкалы (после подъёма верхних частот). Тише — не в счёт: совсем тихий звук
         * (около −60 дБ) планшет SM-X216B динамиком почти не воспроизводит — модель обещает эхо, которого нет (запись
         * разговора 20.11.2026: три ложные «потери модели» за минуту на тихом фоне улицы).
         */
        const val ACTIVE = 3_600.0
        /** «Пустые» замены считаются, только когда модель обещает эхо громче −58 дБ: тише — нечего и сравнивать. */
        const val POOR_LEVEL = 1_600.0
        const val BOOT = 0.5
        const val BOOT_LIMIT = 8
        /** «Только эхо»: вход ослаблен не меньше чем на 2 дБ и не меньше 0,6 от лучшего. */
        const val ONLY_MIN = 1.6
        const val ONLY_PART = 0.6
        /** Лучшее ослабление забывается медленно (десятки секунд речи): долгая одновременная речь его не сбивает. */
        const val FORGET = 0.0002
        /** Модель «была хорошей» — ослабляла эхо больше чем на 5 дБ: только тогда её обвал значит скачок сдвига. */
        const val PROVEN = 3.2
        const val COLLAPSE = 0.3
        const val SHALLOW_RUN = 3
        /** Шесть «пустых» замен рабочего фильтра подряд (вход после вычитания не тише), каждая не позже секунды после прошлой. */
        const val POOR_RUN = 6
        const val POOR_GAIN = 1.0
        /** Обычный спектр опоры — среднее примерно за 5 с речи. */
        const val USUAL_RATE = 0.003
        const val POOR_WINDOW = 62L
        /** Привычная сила отклика — среднее примерно за 3 с речи. */
        const val STRENGTH_RATE = 0.005
        /**
         * Нижняя граница шага после схождения — малая: при одновременной речи большой шаг учит фильтр вычитать голос
         * собеседника (найдено на речи синтезатора). За уходом часов следит контур, а не шаг.
         */
        const val MIN_STEP = 0.01
        const val LIKE_ECHO = 0.15
    }
}

/**
 * Подавитель остатка эха. Линейная часть убирает только то, что повторяет опору точно (у домофона — около 90 % эха:
 * остальное — искажения динамика и кодеков); остаток оценивается по спектру как доля от оценки эха ([LinearStage.leak])
 * и убирается усилением по частотам: где остаток сильнее полезного звука — тише, где голос собеседника сильнее — без
 * изменений. Пока модель не сошлась, остатком считается вся опора с запасом [preset] — в эти секунды разговор похож
 * на «говорит кто-то один». На месте убранного эха — шум той же громкости, что фон: тишина не «проваливается».
 */
internal class Suppressor(
    private val n: Int, rate: Int, private val preset: Double,
    /**
     * Насколько «общий замок» может приглушить всё целиком, когда слышимое похоже на остаток эха (1 — замка нет). У звука с улицы
     * замка нет: при одновременной речи он закрывался и на словах гостя (разговор 26.11.2026, [DuplexEcho.FAR_GATE_FLOOR]).
     */
    private val gateFloor: Double = GATE_FLOOR,
    /** Самое сильное ослабление полосы (по амплитуде). */
    private val minGain: Double = FLOOR
) {
    private val f = 2 * n
    private val k = n + 1
    private val fft = Fft(f)
    private val window = DoubleArray(f) { sin(PI * (it + 0.5) / f) }
    private val re = DoubleArray(f)
    private val im = DoubleArray(f)
    private val ePrev = DoubleArray(n)
    private val yPrev = DoubleArray(n)
    private val xPrev = DoubleArray(n)
    private val freshPrev = DoubleArray(n)
    private val held = Array(HELD_SLOTS) { DoubleArray(k) }
    private val heldTop = DoubleArray(k)
    private var heldAt = 0
    private var heldBlocks = 0
    private val eRe = DoubleArray(k)
    private val eIm = DoubleArray(k)
    private val yRe = DoubleArray(k)
    private val yIm = DoubleArray(k)
    private var timeNum = 0.0
    private var timeDen = 0.0
    private val py = DoubleArray(k)
    private val px = DoubleArray(k)
    private val pxPrev = DoubleArray(k)
    private val smear = DoubleArray(k)
    private val resid = DoubleArray(k)
    private val gPrev = DoubleArray(k) { 1.0 }
    private val pePrev = DoubleArray(k)
    private val smooth = DoubleArray(k)
    private val minNow = DoubleArray(k) { Double.MAX_VALUE }
    private val minOld = DoubleArray(k) { Double.MAX_VALUE }
    private val noise = DoubleArray(k)
    private var noiseBlocks = 0
    private val pe = DoubleArray(k)
    private val peS = DoubleArray(k)
    private val rS = DoubleArray(k)
    private var broad = 1.0
    private val eh = DoubleArray(k)
    private val yh = DoubleArray(k)
    private var peyAvg = 0.0
    private var pyyAvg = 1.0
    private val specAverage = n.toDouble() / rate
    /** Какая доля оценки эха сейчас остаётся после вычитания — по тому, как громкость ошибки следует за громкостью эха. */
    var leak = 0.0
        private set
    private val shapeNum = DoubleArray(k)
    private val shapeBlur = DoubleArray(k)
    private var shapeDen = 0.0
    private val spread = DoubleArray(k)
    private val ola = DoubleArray(n)
    private var seed = 0x2545F491
    private val lowBin = (300.0 * f / rate).toInt()
    private val highBin = min(k - 1, (4_000.0 * f / rate).toInt())
    private val noisePeriod = max(1, (2.5 * rate / n).toInt())
    var echoDominant = false
        private set
    /** Модель хоть раз сошлась за этот разговор. */
    private var proven = false
    private var settled = 0
    private var trusted = 0
    /** Комфортный шум (в тестах выключается, чтобы мерить остаток эха точно). */
    var comfort = true

    fun reset() {
        ePrev.fill(0.0); yPrev.fill(0.0); xPrev.fill(0.0); pxPrev.fill(0.0); smear.fill(0.0); resid.fill(0.0)
        gPrev.fill(1.0); pePrev.fill(0.0); echoDominant = false
        shapeNum.fill(0.0); shapeDen = 0.0; spread.fill(0.0); broad = 1.0
        eh.fill(0.0); yh.fill(0.0); peyAvg = 0.0; pyyAvg = 1.0; leak = 0.0; timeNum = 0.0; timeDen = 0.0
    }

    /** Сглаживание спектра мощности по частоте треугольным окном ±[BLUR] полос. */
    private fun blur(from: DoubleArray, to: DoubleArray) {
        for (i in 0 until k) {
            var sum = 0.0; var weight = 0.0
            for (j in -BLUR..BLUR) {
                val at = i + j
                if (at < 0 || at >= k) continue
                val w = (BLUR + 1 - abs(j)).toDouble()
                sum += w * from[at]; weight += w
            }
            to[i] = sum / weight
        }
    }

    private fun windowed(prev: DoubleArray, cur: DoubleArray) {
        for (i in 0 until n) { re[i] = prev[i] * window[i]; re[n + i] = cur[i] * window[n + i] }
        im.fill(0.0)
        fft.forward(re, im)
    }

    /**
     * [e] — вход после линейной части, [y] — оценка эха, [x] — опора; [trust] 0…1 — насколько модель сошлась;
     * [share] — какая доля оценки эха остаётся после вычитания; [echoOnly] — в блоке только эхо (собеседник молчит).
     * Очищенный блок — в [out] (на блок позже входа).
     */
    /**
     * Свежая опора для осторожного режима: по каждой частоте — наибольшая громкость за последние ≈ 3 с. Пока неизвестно, где
     * эхо, остатком считается всё, что мы отправили за это время, на любой задержке: голос собеседника проходит на тех частотах,
     * где он громче возможного эха, а не глушится целиком вместе с ним.
     */
    fun remember(fresh: DoubleArray) {
        windowed(freshPrev, fresh)
        System.arraycopy(fresh, 0, freshPrev, 0, n)
        val slot = held[heldAt]
        for (i in 0 until k) { val p = re[i] * re[i] + im[i] * im[i]; if (p > slot[i]) slot[i] = p }
        if (++heldBlocks >= HELD_SLOT_BLOCKS) { heldBlocks = 0; heldAt = (heldAt + 1) % held.size; held[heldAt].fill(0.0) }
    }

    /**
     * Возможное эхо по частотам — в [heldTop]: наибольшая громкость опоры от [ageFrom] до [ageTo] блоков назад (эхо рядом с
     * прежним местом) и средняя за всю память (эхо скакнуло неизвестно куда). По всей памяти наибольшее не берётся: за три
     * секунды речи оно на 10–15 дБ выше самой речи, и собеседник под такой оценкой пропадал целиком, даже громкий.
     */
    private fun heldMax(ageFrom: Int, ageTo: Int) {
        heldTop.fill(0.0)
        for (slot in held) for (i in 0 until k) heldTop[i] += slot[i]
        val part = 1.0 / held.size
        for (i in 0 until k) heldTop[i] *= part
        if (ageTo < ageFrom) return
        val first = (ageFrom / HELD_SLOT_BLOCKS).coerceIn(0, held.size - 1)
        val last = (ageTo / HELD_SLOT_BLOCKS).coerceIn(first, held.size - 1)
        for (age in first..last) {
            val slot = held[(heldAt - age + held.size) % held.size]
            for (i in 0 until k) if (slot[i] > heldTop[i]) heldTop[i] = slot[i]
        }
    }

    fun process(e: DoubleArray, y: DoubleArray, x: DoubleArray, trust: Double, share: Double, echoOnly: Boolean, out: DoubleArray,
                caution: Double = 0.0, ageFrom: Int = 0, ageTo: Int = Int.MAX_VALUE) {
        if (caution > 0) heldMax(ageFrom, ageTo)
        windowed(yPrev, y)
        System.arraycopy(re, 0, yRe, 0, k); System.arraycopy(im, 0, yIm, 0, k)
        var echoNow = 0.0
        for (i in 0 until k) { py[i] = re[i] * re[i] + im[i] * im[i]; echoNow += py[i] }
        windowed(xPrev, x)
        for (i in 0 until k) px[i] = re[i] * re[i] + im[i] * im[i]
        windowed(ePrev, e)
        System.arraycopy(re, 0, eRe, 0, k); System.arraycopy(im, 0, eIm, 0, k)
        System.arraycopy(e, 0, ePrev, 0, n); System.arraycopy(y, 0, yPrev, 0, n); System.arraycopy(x, 0, xPrev, 0, n)

        var pey = 0.0; var pyy = 0.0; var errNow = 0.0
        for (i in 0 until k) {
            pe[i] = eRe[i] * eRe[i] + eIm[i] * eIm[i]
            errNow += pe[i]
            // Колебания громкости ошибки и оценки эха по частотам (без средних): эхо, которое фильтр не убрал,
            // колеблется вместе с оценкой; голос собеседника — сам по себе и в среднем в оценку не попадает.
            val eCur = pe[i] - eh[i]; val yCur = py[i] - yh[i]
            pey += eCur * yCur; pyy += yCur * yCur
            eh[i] += specAverage * (pe[i] - eh[i]); yh[i] += specAverage * (py[i] - yh[i])
        }
        // «Ошибка времени»: если настоящее эхо чуть позже модели, ошибка — это оценка эха, повёрнутая по фазе тем
        // сильнее, чем выше частота. Голос собеседника с оценкой не связан и в сумме даёт ноль.
        // Копится только по блокам без собеседника: при долгом наложении его голос понемногу уводил оценку ухода
        // часов (на записи разговора — до −13 млн⁻¹ при настоящем нуле).
        if (echoOnly) {
            for (i in lowBin..highBin) {
                val w = 2 * PI * i / f
                timeNum -= w * (eIm[i] * yRe[i] - eRe[i] * yIm[i])
                timeDen += w * w * py[i]
            }
        }
        pyy = sqrt(pyy)
        if (pyy > 0 && errNow > 0) {
            val alpha = min(LEAK_RATE * echoNow, 0.25 * LEAK_RATE * errNow) / errNow
            peyAvg += alpha * (pey / pyy - peyAvg)
            pyyAvg += alpha * (pyy - pyyAvg)
            if (pyyAvg < 1.0) pyyAvg = 1.0
            peyAvg = peyAvg.coerceIn(0.0, MAX_SHARE * pyyAvg)
            leak = peyAvg / pyyAvg
        }
        val part = max(share, leak).coerceIn(MIN_SHARE, MAX_SHARE)
        // «Разлитый» остаток: искажения динамика и кодеков попадают и на частоты, где в самой оценке эха пусто.
        // Сколько остатка на каждой частоте приходится на единицу громкости эха, запоминается по блокам, где звучит
        // только эхо (голос собеседника в оценку не попадает).
        if (echoOnly && echoNow > 0) {
            for (i in 0 until k) shapeNum[i] += SHAPE * (max(pe[i] - noise[i], 0.0) - shapeNum[i])
            shapeDen += SHAPE * (echoNow - shapeDen)
        }
        blur(shapeNum, shapeBlur)
        val perEcho = if (shapeDen > 0) echoNow / shapeDen else 0.0
        for (i in 0 until k) {
            spread[i] = shapeBlur[i] * perEcho
            smear[i] = max(max(px[i], pxPrev[i]), SMEAR * smear[i])
            pxPrev[i] = px[i]
            var r = max(max(max(part * py[i], spread[i]), (1 - trust) * preset * smear[i]), HOLD * resid[i])
            if (caution > 0) r = max(r, caution * heldTop[i])
            resid[i] = r
        }
        // Усиление считается по спектрам, сглаженным по частоте (≈ ±100 Гц): у отдельной частоты громкость случайна,
        // и без сглаживания остаток то и дело «выскакивал» бы выше своей оценки.
        blur(pe, peS)
        blur(resid, rS)
        var total = 0.0; var echoPart = 0.0; var echoAll = 0.0
        for (i in lowBin..highBin) { total += peS[i]; echoAll += OVER_SHUT * rS[i]; echoPart += min(OVER_SHUT * rS[i], peS[i]) }
        // Общий замок: если всё слышимое объясняется остатком эха (собеседник молчит), приглушить целиком; голос
        // собеседника открывает сразу, закрывается плавно.
        val ratio = total / (echoAll + 1e-9)
        // До первой настройки модели (начало разговора) замок полный: вычитание ещё ничего не убирает, и без замка первые
        // секунды эхо слышно почти целиком. Дальше — по [gateFloor].
        // «Настроена» — вычитание уверенно убирает заметную часть эха (остаётся не больше [PROVEN_SHARE]) ≈ 3 с подряд; если оно
        // так хорошо не умеет (сильные искажения), то просто после ≈ 8 с уверенной работы.
        if (!proven) {
            settled = if (trust >= 0.99 && share <= PROVEN_SHARE) settled + 1 else 0
            trusted = if (trust >= 0.99) trusted + 1 else 0
            if (settled >= PROVEN_BLOCKS || trusted >= TRUSTED_BLOCKS) proven = true
        }
        val floor = if (proven) gateFloor else GATE_FLOOR
        val wanted = ((ratio - GATE_SHUT) / (GATE_OPEN - GATE_SHUT)).coerceIn(floor, 1.0)
        broad = if (wanted > broad) wanted else broad + (wanted - broad) * 0.3
        // Запас оценки: собеседник молчит — больше (эхо не проскочит), говорит — меньше (его голос целее).
        val over = if (floor >= 1.0) OVER_OPEN else OVER_OPEN + (OVER_SHUT - OVER_OPEN) * (1 - broad) / (1 - floor)
        for (i in 0 until k) {
            val rEff = over * rS[i] + 1e-9
            val post = peS[i] / rEff
            val prior = DD * gPrev[i] * gPrev[i] * pePrev[i] / rEff + (1 - DD) * max(post - 1, 0.0)
            val g = max(prior / (1 + prior) * broad, minGain)
            gPrev[i] = g; pePrev[i] = peS[i]
            trackNoise(i, pe[i])
            var cr = 0.0; var ci = 0.0
            if (comfort && g < 0.99 && noise[i] > 0) {
                // Шум на месте убранного — не громче фона и не громче того, что убрано.
                val c = sqrt((1 - g * g) * min(noise[i], peS[i]))
                seed = seed * 1_103_515_245 + 12_345
                val phase = 2 * PI * ((seed ushr 8) and 0xFFFF) / 65_536.0
                cr = c * cos(phase); ci = if (i == 0 || i == n) 0.0 else c * sin(phase)
            }
            re[i] = g * eRe[i] + cr; im[i] = g * eIm[i] + ci
        }
        noiseBlocks++
        if (noiseBlocks >= noisePeriod) {
            noiseBlocks = 0
            System.arraycopy(minNow, 0, minOld, 0, k)
            minNow.fill(Double.MAX_VALUE)
        }
        echoDominant = total > 0 && echoPart > 0.6 * total
        synthesize(out)
    }

    /** На сколько отсчётов эхо отстаёт от модели, в среднем с прошлого вызова (0 — эха не было). */
    fun timing(): Double {
        val t = if (timeDen > TIMING_MIN) timeNum / timeDen else 0.0
        timeNum = 0.0; timeDen = 0.0
        return t
    }

    /** Без подавления, с общим усилением [gain] — тем же путём (та же задержка, без щелчка при переключении). */
    fun bypass(e: DoubleArray, gain: Double, out: DoubleArray) {
        windowed(ePrev, e)
        System.arraycopy(e, 0, ePrev, 0, n)
        yPrev.fill(0.0); xPrev.fill(0.0)
        for (i in 0 until k) {
            val pe = re[i] * re[i] + im[i] * im[i]
            trackNoise(i, pe)
            gPrev[i] = gain; pePrev[i] = pe
            re[i] *= gain; im[i] *= gain
        }
        echoDominant = gain < 0.5
        synthesize(out)
    }

    private fun trackNoise(i: Int, pe: Double) {
        smooth[i] = 0.85 * smooth[i] + 0.15 * pe
        if (smooth[i] < minNow[i]) minNow[i] = smooth[i]
        val m = min(minNow[i], minOld[i])
        noise[i] = if (m == Double.MAX_VALUE) 0.0 else NOISE_BIAS * m
    }

    private fun synthesize(out: DoubleArray) {
        for (i in 1 until n) { re[f - i] = re[i]; im[f - i] = -im[i] }
        fft.inverse(re, im)
        for (i in 0 until n) {
            out[i] = ola[i] + re[i] * window[i]
            ola[i] = re[n + i] * window[n + i]
        }
    }

    companion object {
        /** Нижняя граница усиления по частоте: −40 дБ. */
        const val FLOOR = 0.01
        /**
         * Остаток считается не меньше этой доли оценки эха (−15 дБ), даже если модель кажется идеальной. На стенде
         * (20.11.2026) вычитание даёт 15 дБ у домофона и 21 дБ у планшета; запас больше (−10 дБ и правило «громкого
         * пика») давал эху −44…−49 дБ, но глушил голос собеседника при наложении — выбран баланс: эхо −30…−32 дБ.
         */
        const val MIN_SHARE = 0.03
        /** И не больше учетверённой оценки (фильтр устарел: настоящего эха больше, чем он думает). */
        const val MAX_SHARE = 4.0
        private const val LEAK_RATE = 0.016
        private const val TIMING_MIN = 1e6
        /** Запас по оценке остатка: +3 дБ, пока собеседник молчит, без запаса, когда говорит. */
        const val OVER_SHUT = 2.0
        const val OVER_OPEN = 1.0
        private const val DD = 0.6
        /** Остаток гаснет на 3 дБ за блок — хвост комнаты после слова. */
        private const val HOLD = 0.5
        private const val SMEAR = 0.5
        private const val NOISE_BIAS = 1.5
        /** Среднее для оценки «разлитого» остатка: около 0,8 с звучания эха. */
        private const val SHAPE = 0.02
        private const val BLUR = 3
        /** Общий замок: слышимое не больше 0,75 оценки остатка — закрыт (до −20 дБ), больше 1,5 — открыт. */
        private const val GATE_SHUT = 0.75
        private const val GATE_OPEN = 1.5
        const val GATE_FLOOR = 0.1
        /** Модель считается настроенной после стольких блоков подряд с полным доверием (≈ 3 с). */
        private const val PROVEN_BLOCKS = 190
        /** Память свежей опоры: 52 отрезка по 4 блока (64 мс) — наибольшая задержка эха 3 с с запасом. */
        private const val HELD_SLOTS = 52
        private const val HELD_SLOT_BLOCKS = 4
        private const val TRUSTED_BLOCKS = 500
        /** Вычитание ослабляет эхо на 8 дБ и больше: после него остаётся не больше пятой части. */
        private const val PROVEN_SHARE = 0.2
    }
}

/** Свой движок: [LinearStage] + [Suppressor]. */
internal class KotlinEcho(override val block: Int, private val parts: Int, private val rate: Int, preset: Double,
                          gateFloor: Double = Suppressor.GATE_FLOOR,
                          /**
                           * Насколько подавитель остатка может ослабить полосу (по амплитуде). Для петли комнаты — немного:
                           * её опора — наш же голос, и подавитель, считая остатком всё похожее на опору, резал сам голос хозяина
                           * (проверочный разговор 26.11.2026 23:28: после этого контура пропадало 26 % слов вместо 10 %).
                           */
                          minGain: Double = Suppressor.FLOOR) : EchoEngine {
    private val linear: Subtractor = if (EchoCore.dual) DualSubtractor(block, parts, rate, EchoCore.tuning) else LinearStage(block, parts, rate)
    internal val suppressor = Suppressor(block, rate, preset, gateFloor, minGain)
    private val error = DoubleArray(block)
    private val capPre = DoubleArray(block)
    private val refPre = DoubleArray(block)
    private var capLast = 0.0
    private var refLast = 0.0
    private var outLast = 0.0
    private var trust = 0.0
    override val latency get() = block
    override val taps get() = parts * block
    override val echoDominant get() = suppressor.echoDominant
    override val echoOnly get() = linear.echoOnly
    override val converged get() = trust > 0.5
    override val lost get() = linear.lost
    internal val lostWhy get() = linear.lostWhy
    override fun timing() = suppressor.timing()
    override val linearDb get() = 10 * kotlin.math.log10(linear.gain)

    /** Подъём верхних частот на входе (и обратный на выходе): басы и гул не заслоняют речь в оценках громкости. */
    private fun emphasize(from: DoubleArray, to: DoubleArray, last: Double): Double {
        var prev = last
        for (i in 0 until block) { val v = from[i]; to[i] = v - PRE * prev; prev = v }
        return prev
    }

    private fun deemphasize(out: DoubleArray) {
        for (i in 0 until block) { outLast = out[i] + PRE * outLast; out[i] = outLast }
    }

    private val freshPre = DoubleArray(block)
    private var freshLast = 0.0
    private var cautionLevel = 0.0
    private var cautionFrom = 0
    private var cautionTo = Int.MAX_VALUE

    override fun caution(fresh: DoubleArray?, level: Double, ageFrom: Int, ageTo: Int) {
        if (fresh != null) { freshLast = emphasize(fresh, freshPre, freshLast); suppressor.remember(freshPre) }
        cautionLevel = level; cautionFrom = ageFrom; cautionTo = ageTo
    }

    override fun process(capture: DoubleArray, reference: DoubleArray, out: DoubleArray) {
        capLast = emphasize(capture, capPre, capLast)
        refLast = emphasize(reference, refPre, refLast)
        linear.process(capPre, refPre, error)
        // Доверие модели — по тому, насколько рабочий фильтр ослабляет эхо: 2 дБ — нет, 5 дБ — полное.
        val db = 10 * kotlin.math.log10(linear.gain)
        val wanted = ((db - TRUST_FROM_DB) / (TRUST_FULL_DB - TRUST_FROM_DB)).coerceIn(0.0, 1.0)
        trust = if (wanted > trust) min(wanted, trust + TRUST_UP) else max(wanted, trust - TRUST_DOWN)
        // Остаток после вычитания — доля от оценки эха: при ослаблении в G раз остаётся 1 / (G − 1).
        val usual = if (linear.gain > 1.0) 1.0 / (linear.gain - 1.0) else 1.0
        val share = if (linear.raw) 1.0 else usual
        suppressor.process(error, linear.echo, refPre, trust, share, linear.echoOnly, out, cautionLevel, cautionFrom, cautionTo)
        deemphasize(out)
    }

    override fun bypass(capture: DoubleArray, gain: Double, out: DoubleArray) {
        capLast = emphasize(capture, capPre, capLast)
        suppressor.bypass(capPre, gain, out)
        deemphasize(out)
    }

    override fun reset() { linear.reset(); suppressor.reset(); trust = 0.0; refLast = 0.0 }

    internal fun debug() = "остаток %.2f, вычитание %.1f дБ, доверие %.2f, обучен %s, замен %d".format(suppressor.leak,
        linearDb, trust, linear.adapted, linear.updates)

    override fun model(out: DoubleArray): Boolean {
        // Только сошедшаяся модель: по недоученной главный отклик легко принять не за тот, и сдвиг уедет.
        if (!converged) return false
        linear.impulse(out)
        return true
    }

    override fun realign(blocks: Int, history: DoubleArray) {
        var prev = 0.0
        for (i in history.indices) { val v = history[i]; history[i] = v - PRE * prev; prev = v }
        refLast = prev
        linear.realign(blocks, history)
    }

    private companion object {
        const val PRE = 0.9
        const val TRUST_FROM_DB = 2.0
        const val TRUST_FULL_DB = 5.0
        const val TRUST_UP = 0.04
        const val TRUST_DOWN = 0.25
    }
}

/**
 * Поиск сдвига между опорой и входом по огибающим: громкость по полосам для каждого блока (логарифм — усиление пути
 * не важно), сравнение рисунка громкости за последние секунды при всех допустимых сдвигах. Огибающая переживает
 * кодеки и искажения динамика, а голос собеседника во входе с опорой не связан и максимум не сдвигает. Точность —
 * около половины блока; дальше модель пути эха уточняет сама.
 */
internal class DelayFinder(private val n: Int, rate: Int, private val ref: RefTap, minDelayMs: Int, maxDelayMs: Int,
                           loudRms: Double = 150.0,
                           /**
                            * Искать по самому звуку, а не по рисунку громкости. Для петли комнаты: её опора — наш же голос, и в
                            * микрофоне он есть напрямую, намного громче своего эха из домофона, — рисунок громкости эха под ним не
                            * виден (запись 26.11.2026 18:21: петля находилась только на 76-й секунде, когда уже звенела; ночная
                            * проверка: не находилась вовсе, началась завязка). Сам звук прямого голоса с опорой совпадает только
                            * «назад во времени» (в опору он попадает позже, чем в микрофон), а эхо — через 0,15–3 с вперёд, и в
                            * взаимной корреляции они не мешают друг другу.
                            */
                           private val wave: Boolean = false) {
    /** Громкость опоры, от которой её эхо стоит глушить, пока сдвиг не найден ([echoPossible]). */
    private val loudPower = (loudRms * loudRms).toFloat()
    private val fft = Fft(n)
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private val edges = IntArray(BANDS + 1) { (300.0 * Math.pow(4_000.0 / 300.0, it.toDouble() / BANDS) * n / rate).toInt().coerceIn(1, n / 2) }
    /** Пол громкости полосы: тише (общая громкость около −60 дБ) — рисунок не различается, шум в сравнение не идёт. */
    private val floor = n.toDouble() * n * FLOOR_RMS * FLOOR_RMS / BANDS
    private val minLag = minDelayMs * rate / 1000 / n
    private val maxLag = maxDelayMs * rate / 1000 / n
    private val size = Integer.highestOneBit(maxLag + WINDOW + 64) * 2
    private val cap = Array(BANDS) { FloatArray(size) }
    private val quiet = ln(floor).toFloat()
    private val refF = Array(BANDS) { FloatArray(size) { quiet } }
    private val refPower = FloatArray(size)
    private var capBlocks = 0L
    private var refBlocks = 0L
    private var windowStart = 0L
    private val block = DoubleArray(n)
    private val capSeg = FloatArray(BANDS * WINDOW)
    private val scores = FloatArray(maxLag - minLag + 3)
    /** Последняя оценка: сдвиг в отсчётах (номер во входе минус номер в опоре) и её надёжность 0…1. */
    var estimate = 0L
        private set
    var score = 0.0
        private set
    /** В опоре был звук в те мгновения, эхо от которых может приходить сейчас. */
    var echoPossible = false
        private set
    /** При последней оценке в опоре было что сравнивать (речь, а не тишина). */
    var refActive = false
        private set

    private fun features(samples: DoubleArray, into: Array<FloatArray>, at: Int): Double {
        var total = 0.0
        for (i in 0 until n) { re[i] = samples[i]; total += samples[i] * samples[i] }
        im.fill(0.0)
        fft.forward(re, im)
        for (b in 0 until BANDS) {
            var e = 0.0
            for (i in edges[b] until max(edges[b] + 1, edges[b + 1])) e += re[i] * re[i] + im[i] * im[i]
            into[b][at] = ln(e + floor).toFloat()
        }
        return total / n
    }

    /**
     * Очередной блок входа. true — посчитана новая оценка ([estimate], [score]).
     */
    fun push(capture: DoubleArray): Boolean {
        features(capture, cap, (capBlocks % size).toInt())
        capBlocks++
        val available = ref.total / n
        if (available - refBlocks > size) refBlocks = available - size
        while (refBlocks < available) {
            ref.read(refBlocks * n, block, 0, n)
            val at = (refBlocks % size).toInt()
            refPower[at] = features(block, refF, at).toFloat()
            refBlocks++
        }
        var possible = false
        var i = max(0L, refBlocks - 1 - maxLag - TAIL)
        val last = refBlocks - 1 - minLag
        while (i <= last && !possible) { possible = refPower[(i % size).toInt()] > loudPower; i++ }
        echoPossible = possible
        if (wave) {
            for (i in 0 until n step WAVE_STEP) {
                var acc = 0.0
                for (j in 0 until WAVE_STEP) acc += capture[i + j]
                waveCap[waveAt] = acc / WAVE_STEP
                waveAt = (waveAt + 1) % WAVE_WINDOW
            }
            if (capBlocks % WAVE_EVERY != 0L || (capBlocks - windowStart) * n < WAVE_WINDOW * WAVE_STEP) return false
            return evaluateWave()
        }
        if (capBlocks % EVERY != 0L || capBlocks - windowStart < MIN_WINDOW) return false
        return evaluate()
    }

    private val waveCap = DoubleArray(if (wave) WAVE_WINDOW else 0)
    private var waveAt = 0
    private val waveFft = if (wave) Fft(WAVE_FFT) else null
    private val aRe = DoubleArray(if (wave) WAVE_FFT else 0)
    private val aIm = DoubleArray(if (wave) WAVE_FFT else 0)
    private val bRe = DoubleArray(if (wave) WAVE_FFT else 0)
    private val bIm = DoubleArray(if (wave) WAVE_FFT else 0)
    private val waveRef = DoubleArray(if (wave) n else 0)

    /**
     * Взаимная корреляция последних 2 с входа с опорой за те же 2 с и [maxLag] до них (обобщённая, с выравниванием спектра —
     * пик острый при любой окраске звука). Надёжность — во сколько раз пик выше обычного разброса корреляции по всем сдвигам.
     */
    private fun evaluateWave(): Boolean {
        val fft = waveFft ?: return false
        val far = maxLag * n / WAVE_STEP
        val near = minLag * n / WAVE_STEP
        val length = WAVE_WINDOW + far
        if (length > WAVE_FFT) return false
        val refEnd = ref.total
        aRe.fill(0.0); aIm.fill(0.0); bRe.fill(0.0); bIm.fill(0.0)
        for (i in 0 until WAVE_WINDOW) aRe[i] = waveCap[(waveAt + i) % WAVE_WINDOW]
        // Опора: [length] отсчётов по 4 кГц, конец — «сейчас».
        var loud = 0.0
        var at = 0
        var from = refEnd - length.toLong() * WAVE_STEP
        while (at < length) {
            ref.read(from, waveRef, 0, n)
            var i = 0
            while (i < n && at < length) {
                var acc = 0.0
                for (j in 0 until WAVE_STEP) acc += waveRef[i + j]
                bRe[at] = acc / WAVE_STEP; loud += bRe[at] * bRe[at]
                at++; i += WAVE_STEP
            }
            from += n
        }
        refActive = loud / length > ACTIVE_POWER / 16
        if (!refActive) { score = 0.0; return true }
        fft.forward(aRe, aIm); fft.forward(bRe, bIm)
        for (k in 0 until WAVE_FFT) {
            val re = aRe[k] * bRe[k] + aIm[k] * bIm[k]
            val im = aRe[k] * bIm[k] - aIm[k] * bRe[k]
            val size = sqrt(re * re + im * im) + 1e-9
            aRe[k] = re / size; aIm[k] = im / size
        }
        fft.inverse(aRe, aIm)
        // Сдвиг ℓ (вход позже опоры) стоит на месте far − ℓ.
        val last = far - near
        var mean = 0.0
        for (k in 0..last) mean += aRe[k]
        mean /= last + 1
        var spread = 0.0; var top = 0; var peak = -1e30
        for (k in 0..last) { val v = aRe[k] - mean; spread += v * v; if (v > peak) { peak = v; top = k } }
        spread = sqrt(spread / (last + 1))
        score = if (spread > 0) (peak / spread / WAVE_FULL).coerceIn(0.0, 1.0) else 0.0
        estimate = capBlocks * n - refEnd + (far - top).toLong() * WAVE_STEP
        return true
    }

    /** Сравнивать только то, что придёт после этого мгновения: прежний сдвиг больше не действует, старое мешает. */
    fun restart() { windowStart = capBlocks; score = 0.0 }

    private fun evaluate(): Boolean {
        val window = min(WINDOW.toLong(), capBlocks - windowStart).toInt()
        val lastCap = capBlocks - 1
        // Сдвиг в блоках между номерами: сейчас во входе блок lastCap, в опоре готов блок refBlocks − 1.
        val now = lastCap - (refBlocks - 1)
        // Вход: окно без среднего по каждой полосе.
        var capNorm = 0.0
        for (b in 0 until BANDS) {
            var mean = 0.0
            for (t in 0 until window) mean += cap[b][((lastCap - t) % size).toInt()]
            mean /= window
            for (t in 0 until window) {
                val v = cap[b][((lastCap - t) % size).toInt()] - mean.toFloat()
                capSeg[b * WINDOW + t] = v
                capNorm += v * v
            }
        }
        var best = -1; var bestScore = 0.0
        var anyLoud = false
        for (lag in minLag..maxLag) {
            val refLast = refBlocks - 1 - lag
            var s = 0.0
            // До начала опоры — тишина (ничего не отправлялось); затёртое кольцом не сравниваем.
            if (refLast - window + 1 >= refBlocks - size) {
                var dot = 0.0; var norm = 0.0; var loud = 0
                for (t in 0 until window) { val at = refLast - t; if (at >= 0 && refPower[(at % size).toInt()] > ACTIVE_POWER) loud++ }
                if (loud >= MIN_LOUD) {
                    anyLoud = true
                    for (b in 0 until BANDS) {
                        val r = refF[b]
                        var mean = 0.0
                        for (t in 0 until window) { val at = refLast - t; mean += if (at >= 0) r[(at % size).toInt()] else quiet }
                        mean /= window
                        for (t in 0 until window) {
                            val at = refLast - t
                            val v = (if (at >= 0) r[(at % size).toInt()] else quiet) - mean
                            dot += v * capSeg[b * WINDOW + t]
                            norm += v * v
                        }
                    }
                    if (norm > 0 && capNorm > 0) s = dot / sqrt(norm * capNorm)
                }
            }
            scores[lag - minLag + 1] = s.toFloat()
            if (s > bestScore) { bestScore = s; best = lag }
        }
        refActive = anyLoud
        if (best < 0) { score = 0.0; return true }
        // Уточнение положения максимума параболой по соседям.
        val c = scores[best - minLag + 1].toDouble()
        val l = if (best > minLag) scores[best - minLag].toDouble() else c
        val r = if (best < maxLag) scores[best - minLag + 2].toDouble() else c
        val denom = l - 2 * c + r
        val frac = if (denom < -1e-9) (0.5 * (l - r) / denom).coerceIn(-0.5, 0.5) else 0.0
        estimate = Math.round((now + best + frac) * n)
        score = bestScore
        return true
    }

    companion object {
        private const val BANDS = 8
        /** Окно сравнения: 2,6 с. */
        private const val WINDOW = 160
        private const val MIN_WINDOW = 60L
        private const val EVERY = 4L
        private const val FLOOR_RMS = 30.0
        private const val ACTIVE_POWER = 150f * 150f
        private const val MIN_LOUD = 8
        /** Хвост комнаты после слова, блоков. */
        private const val TAIL = 12L
        /** Поиск по звуку: частота 4 кГц (каждый четвёртый отсчёт), окно входа 2 с, раз в полсекунды. */
        private const val WAVE_STEP = 4
        private const val WAVE_WINDOW = 8_192
        private const val WAVE_FFT = 32_768
        private const val WAVE_EVERY = 32L
        /** Пик взаимной корреляции выше её обычного разброса во столько раз — совпадение 1 ([score] = пик / [WAVE_FULL]). */
        private const val WAVE_FULL = 10.0
    }
}

/**
 * Один контур эхоподавления: принимает вход кусками любой длины, сам находит сдвиг опоры ([DelayFinder]), держит его
 * (главный отклик модели — в начале, сдвиг подправляется целыми блоками без потери модели) и чистит вход движком.
 * Выход отстаёт от входа ровно на 2 блока (32 мс при 16 кГц).
 *
 * Чего движок сам не умеет:
 * - **пока сдвиг не найден** (первые слова), вход приглушается, когда в опоре был звук, эхо от которого может идти
 *   сейчас, — как прежняя защита «говорит кто-то один», но только на секунду-две; если опора звучала, а её рисунка
 *   во входе так и нет, эха нет вовсе — вход открыт;
 * - **сдвиг скакнул** (очередь домофона опустела и набралась заново): модель добавляет ложное эхо или поиск уверенно
 *   показывает другое место — до перезахвата вход снова приглушается;
 * - **часы расходятся** (домофон подстраивает воспроизведение под наш поток, а записывает по своим часам): сдвиг
 *   плавно уезжает на десятки отсчётов в минуту. Скорость ухода видна по тому, как смещается модель; опора читается
 *   с дробным сдвигом, растущим с той же скоростью, — для модели путь эха стоит на месте.
 */
internal class EchoLoop(
    private val name: String,
    private val ref: RefTap,
    private val rate: Int,
    minDelayMs: Int,
    maxDelayMs: Int,
    parts: Int,
    preset: Double,
    /** Следить за расхождением часов (у дальнего контура часы разные; у ближнего динамик и микрофон — одно устройство). */
    private val followClock: Boolean = true,
    /**
     * Громкость опоры, от которой вход глушится, пока сдвиг не найден. У микрофона планшета — только при громком звуке
     * улицы (как у прежней защиты, [StreetAudio.LOUD_RMS]): на записи разговора 20.11.2026 тихий звук улицы срезал
     * первые две секунды голоса хозяина, хотя его эхо в микрофоне было на 15 дБ тише голоса.
     */
    loudRms: Double = 150.0,
    /** Глубина «общего замка» подавителя ([Suppressor]); 1 — без замка. */
    gateFloor: Double = Suppressor.GATE_FLOOR,
    /**
     * Усиление, пока модель потеряна после захвата (сдвиг перепроверяется). У звука с улицы — 1: вход не глушится, остаток эха
     * убирает подавитель по запасу [preset]; иначе при каждой потере модели пропадали слова гостя.
     */
    private val unsureGain: Double = SEARCH_GAIN,
    /**
     * Пока модель потеряна, вход всё равно пропускается, если он громче этой доли (по мощности) недавней опоры: эхо такой
     * громкости не бывает — это собеседник. 0 — не пропускать.
     */
    private val unsureOpen: Double = 0.0,
    /** Усиление, пока сдвиг ещё не найден, а в опоре был звук. 1 — не глушить (контур, у которого эха может не быть вовсе). */
    private val searchGain: Double = SEARCH_GAIN,
    /**
     * При потере модели не глушить вход целиком, а считать остатком всё недавно отправленное по частотам ([EchoEngine.caution]):
     * у звука с улицы так слышен гость, даже когда эхо почти такой же громкости, как отправленное.
     */
    private val spectralCaution: Boolean = false,
    /** Искать сдвиг по самому звуку, а не по рисунку громкости ([DelayFinder]). */
    private val wave: Boolean = false,
    /**
     * Перезахват по слабому, но устойчивому совпадению ([SOFT_SCORE]) — когда рисунок эха смазан голосом собеседника. Только у
     * звука с улицы: у микрофона планшета он на записи 26.11.2026 14:33 захватил ложное место на 12 с.
     */
    private val softRelock: Boolean = false,
    /** Предел ослабления подавителем остатка ([KotlinEcho]). */
    minGain: Double = Suppressor.FLOOR,
    /** Что делает движок WebRTC в этом контуре, если выбран он. */
    profile: WebRtcEcho.Profile = WebRtcEcho.Profile.ECHO,
    private val engine: EchoEngine = EchoCore.engine(BLOCK, parts, rate, preset, gateFloor, minGain, profile)
) {
    private val n = engine.block
    /** Работает ли контур на движке WebRTC — для журнала и тестов. */
    internal val onWebrtc get() = engine is WebRtcEcho
    private val finder = DelayFinder(n, rate, ref, minDelayMs, maxDelayMs, loudRms, wave)
    private val pending = DoubleArray(n)
    private var filled = 0
    private val refBlock = DoubleArray(n)
    private val freshBlock = DoubleArray(n)
    private val outBlock = DoubleArray(n)
    private val history = DoubleArray(engine.taps + n)
    private val fetch = DoubleArray(engine.taps + n + SINC)
    private val taps = DoubleArray(SINC)
    private val model = DoubleArray(engine.taps)
    private val ready = ShortFifo(rate)
    private val one = ShortArray(n)
    private var blocks = 0L
    private var offset = 0L
    private var slip = 0.0
    private var peak = PRE_ROLL * n
    private var votes = 0
    private var candidate = 0L
    private var sinceCheck = 0
    private var gate = 1.0
    private var refRecent = 0.0
    private var coupling = 0.0
    private var echoIn = 0.0
    private var echoRef = 0.0
    private var doubt = false
    private var softVotes = 0
    private var searching = 0
    private var softCandidate = 0L
    private var lostSeen = false
    private var confirmed = false
    private var silentEvals = 0
    private var noEcho = false
    private var inSum = 0.0
    private var outSum = 0.0
    private var activeBlocks = 0L
    internal var log: (String) -> Unit = {}
    /** Сдвиг найден, движок работает. */
    @Volatile var locked = false
        private set
    @Volatile var relocks = 0
        private set
    /** Через сколько эхо возвращается на самом деле, мс (по времени записи опоры); 0 — ещё неизвестно. */
    @Volatile var echoDelayMs = 0
        private set
    @Volatile var echoDominant = false
        private set
    /** Уход часов: на сколько отсчётов сдвиг растёт за один отсчёт (60 миллионных — отсчёт в секунду при 16 кГц). */
    @Volatile var drift = 0.0

    init { ready.push(ShortArray(n), n, Int.MAX_VALUE) }

    /** Насколько вход стал тише в блоках, где слышно только эхо, дБ; 0 — таких блоков почти не было. */
    val suppressionDb: Double get() = if (activeBlocks < 20 || outSum <= 0) 0.0 else 10 * kotlin.math.log10(inSum / outSum)
    val linearDb: Double get() = engine.linearDb
    /** Модель пути эха сошлась — вычитание работает. */
    val converged: Boolean get() = locked && engine.converged
    /** На сколько отсчётов эхо во входе отстаёт от опоры (номер во входе минус номер в опоре); для разбора записей. */
    internal val alignment: Long get() = offset + peak

    /** Очистить [count] отсчётов на месте. Задержка постоянная: 2 блока. */
    fun process(pcm: ShortArray, count: Int) {
        var i = 0
        while (i < count) {
            val take = min(n - filled, count - i)
            for (j in 0 until take) pending[filled + j] = pcm[i + j].toDouble()
            filled += take; i += take
            if (filled == n) { step(); filled = 0 }
        }
        val got = ready.pop(pcm, count)
        if (got < count) pcm.fill(0, got, count)
    }

    private var workNs = 0L

    /** Сколько процессорного времени одного ядра занимает контур, % (время обработки к длительности обработанного звука). */
    val loadPercent: Double get() = if (blocks == 0L) 0.0 else workNs / 1e7 / (blocks * n.toDouble() / rate)

    /** Конец разговора. Поток, который ещё обрабатывает последний кадр, получит звук без очистки. */
    fun release() = engine.release()

    /**
     * Следующий контур на том же входе: получает каждый очищенный блок сразу, без своей очереди, — его задержка только блок
     * движка (16 мс) вместо двух. [between] — блок между контурами (для проверочной записи).
     */
    private var next: EchoLoop? = null
    private var between: ((DoubleArray) -> Unit)? = null
    private var nestedNs = 0L

    fun then(loop: EchoLoop?, between: ((DoubleArray) -> Unit)? = null) { next = loop; this.between = between }

    /** На сколько отсчётов выход отстаёт от входа: два блока, со встроенным контуром — три. */
    val delay: Int get() = (if (next != null) 3 else 2) * n

    private fun step() {
        val began = System.nanoTime()
        nestedNs = 0
        try { work(true) } finally { workNs += System.nanoTime() - began - nestedNs }
    }

    /** Блок от предыдущего контура ([then]): очистить на месте. */
    private fun inline(block: DoubleArray) {
        val began = System.nanoTime()
        System.arraycopy(block, 0, pending, 0, n)
        try { work(false) } finally { workNs += System.nanoTime() - began }
        System.arraycopy(outBlock, 0, block, 0, n)
    }

    private fun work(emit: Boolean) {
        val start = blocks * n
        blocks++
        // Модель потеряна (сдвиг скакнул): искать заново только по тому, что придёт теперь.
        if (locked && engine.lost && !lostSeen) {
            lostSeen = true; confirmed = false; votes = 0
            finder.restart()
            log("Эхо ($name): модель потеряна (${(engine as? KotlinEcho)?.lostWhy.orEmpty()}) — сдвиг ищется заново")
        }
        if (!engine.lost) lostSeen = false
        searching = if (lostSeen) searching + 1 else 0
        if (searching > 0 && searching % SEARCH_LOG_BLOCKS == 0) {
            log("Эхо ($name): %d с без модели — поиск показывает %d мс по отсчётам, совпадение %.2f".format(
                searching * n / rate, finder.estimate * 1000 / rate, finder.score))
        }
        if (finder.push(pending)) follow()
        val before = gate
        if (locked) {
            readAligned(start - offset, refBlock, n)
            if (spectralCaution) {
                ref.read(ref.total - n, freshBlock, 0, n)
                val risky = ((engine.lost && !confirmed) || doubt) && finder.echoPossible
                // Эхо, скорее всего, рядом с прежним местом (домофон часто сдвигает его на десятки миллисекунд); поиск показывает
                // другое место — прежнее уже ни при чём.
                val age = ((ref.total - (start - offset - peak)) / n).toInt()
                engine.caution(freshBlock, if (risky) CAUTION_MARGIN * (if (coupling > 0) coupling else 1.0) else 0.0,
                    age - CAUTION_BEFORE, if (doubt) age - CAUTION_BEFORE - 1 else age + CAUTION_AFTER)
            }
            engine.process(pending, refBlock, outBlock)
            echoDominant = engine.echoDominant
            measure()
            // Модель потеряна или поиск показывает другое место: пока не разобрались, возможное эхо не выпускать.
            val unsure = ((engine.lost && !confirmed) || doubt) && finder.echoPossible
            // Громкость недавней опоры (держится ≈ 2 с: сдвиг сейчас под вопросом) и входа — для [unsureOpen].
            var refNow = 0.0; var inNow = 0.0
            for (j in 0 until n) { refNow += refBlock[j] * refBlock[j]; inNow += pending[j] * pending[j] }
            refRecent = max(refNow, refRecent * REF_HOLD)
            // Какой громкости бывает само эхо относительно опоры — по блокам, где звучит только оно. С подъёмом громкости голоса
            // (26.11.2026) домофон стал возвращать его всего на 3–4 дБ тише отправленного вместо 11–12: порог «это не эхо» —
            // от измеренного, а не от заранее заданного.
            // Считается по суммам за десятки секунд: в отдельном блоке отношение скачет в десятки раз (хвост эха при уже тихой опоре).
            if (engine.echoOnly && refNow > n * ACTIVE_POWER) {
                echoIn = echoIn * COUPLING_HOLD + inNow; echoRef = echoRef * COUPLING_HOLD + refNow
                coupling = echoIn / echoRef
            }
            val louder = unsureOpen > 0 && inNow > max(unsureOpen, COUPLING_MARGIN * coupling) * refRecent
            gate += ((if (unsure && !louder && !spectralCaution) unsureGain else 1.0) - gate) * 0.5
            if (before < 0.999 || gate < 0.999) {
                for (j in 0 until n) outBlock[j] *= before + (gate - before) * j / n
                if (unsure) echoDominant = true
            }
            if (++sinceCheck >= CHECK_BLOCKS) { sinceCheck = 0; check(start + n) }
            slip += drift * n
            while (slip >= 1.0) { slip -= 1.0; offset++ }
            while (slip < 0.0) { slip += 1.0; offset-- }
        } else {
            // Сдвиг ещё неизвестен: когда в опоре недавно был звук, эхо может быть где угодно — приглушить.
            val closed = finder.echoPossible && !noEcho
            gate += ((if (closed) searchGain else 1.0) - gate) * 0.5
            engine.bypass(pending, gate, outBlock)
            echoDominant = closed
        }
        if (!emit) return
        between?.invoke(outBlock)
        next?.let { val began = System.nanoTime(); it.inline(outBlock); nestedNs = System.nanoTime() - began }
        for (j in 0 until n) one[j] = outBlock[j].coerceIn(-32_768.0, 32_767.0).toInt().toShort()
        ready.push(one, n, Int.MAX_VALUE)
    }

    /**
     * Опора с места [from] с дробным сдвигом [slip] назад: интерполяция по [SINC] отсчётам (sinc с окном) — верхние
     * частоты не «дышат» вместе с дробной частью сдвига, как было бы при простой интерполяции.
     */
    private fun readAligned(from: Long, out: DoubleArray, count: Int) {
        if (slip == 0.0) { ref.read(from, out, 0, count); return }
        val half = SINC / 2
        ref.read(from - half, fetch, 0, count + SINC - 1)
        var sum = 0.0
        for (j in 0 until SINC) {
            // Отсчёт fetch[i + j] стоит на (j − half) от места from + i; нужное место — на slip раньше.
            val x = (j - half) + slip
            val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
            val window = 0.5 + 0.5 * cos(PI * x / half).coerceIn(-1.0, 1.0)
            taps[j] = if (abs(x) >= half) 0.0 else sinc * window
            sum += taps[j]
        }
        for (j in 0 until SINC) taps[j] /= sum
        for (i in 0 until count) {
            var acc = 0.0
            for (j in 0 until SINC) acc += taps[j] * fetch[i + j]
            out[i] = acc
        }
    }

    /** Новая оценка сдвига: первая — захват; уверенно расходится с текущей несколько раз подряд — перезахват. */
    private fun follow() {
        val found = finder.estimate
        val searching = !locked || lostSeen
        // Модель потеряна, а собеседник говорит: рисунок громкости эха смазан его голосом и до порога не дотягивает, но
        // показывает одно и то же место секунду подряд — этого достаточно (у чужого голоса место скачет).
        val weak = softRelock && lostSeen && finder.score >= SOFT_SCORE
        if (weak && softVotes > 0 && abs(found - softCandidate) <= n) softVotes++
        else { softVotes = if (weak) 1 else 0; softCandidate = found }
        val soft = softVotes >= SOFT_VOTES
        val sure = soft || finder.score >= if (searching) LOCK_SCORE else MIN_SCORE
        if (!locked && finder.refActive && !sure && ++silentEvals >= NO_ECHO_EVALS && !noEcho) {
            noEcho = true
            log("Эхо ($name): опора звучала, а во входе её нет — эха нет, вход открыт")
        }
        val agrees = locked && abs(found - (offset + peak)) <= TOLERANCE * n
        if (!sure || (agrees && !lostSeen)) { votes = 0; doubt = false; return }
        if (votes > 0 && abs(found - candidate) <= n) votes++ else { votes = 1; candidate = found }
        if (locked && !agrees && votes >= (if (wave) 2 else DOUBT_VOTES)) doubt = true
        // Поиск по звуку оценивает раз в полсекунды, а не 15 раз в секунду: три согласных оценки подряд — те же полторы секунды.
        val need = if (wave) WAVE_VOTES else if (searching) LOCK_VOTES else if (engine.converged) RELOCK_VOTES_GOOD else RELOCK_VOTES
        if (votes < need && !soft) return
        if (soft) candidate = softCandidate
        votes = 0; softVotes = 0; doubt = false
        // Эхо там же, где было: сдвиг не трогаем, модель учится заново (быстрый старт безопасен — совпадение рисунка
        // громкости высокое, значит сейчас во входе в основном эхо).
        if (agrees) {
            confirmed = true; lostSeen = false
            engine.reset()
            log("Эхо ($name): сдвиг прежний, модель учится заново")
            return
        }
        if (locked) relocks++
        offset = candidate - PRE_ROLL.toLong() * n
        slip = 0.0
        peak = PRE_ROLL * n
        engine.reset()
        locked = true
        sinceCheck = 0; lostSeen = false; confirmed = false
        silentEvals = 0; noEcho = false
        log("Эхо ($name): сдвиг найден, ${candidate * 1000 / rate} мс по отсчётам, совпадение %.2f".format(finder.score))
    }

    /**
     * Раз в полсекунды. Где главный отклик модели: он держится в начале (от четверти блока до блока с четвертью) —
     * сдвиг подправляется целыми блоками. И «ошибка времени» от движка: эхо отстаёт от модели — сдвиг чуть больше и
     * уходит чуть быстрее ([drift]), опережает — наоборот; так контур держится за эхо при расходящихся часах.
     */
    private fun check(next: Long) {
        val late = engine.timing()
        // Подстройка — только пока модель жива и поиск с ней согласен: иначе «ошибка времени» — случайное число.
        if (followClock && late != 0.0 && abs(late) < MAX_MOVE && !engine.lost && !doubt) {
            slip += TIME_GAIN * late
            val change = (DRIFT_GAIN * late / (CHECK_BLOCKS * n)).coerceIn(-DRIFT_STEP, DRIFT_STEP)
            drift = (drift + change).coerceIn(-MAX_DRIFT, MAX_DRIFT)
        }
        if (!engine.model(model)) return
        var best = 0; var bestValue = 0.0; var energy = 0.0
        for (i in model.indices) {
            val v = model[i] * model[i]
            energy += v
            if (v > bestValue) { bestValue = v; best = i }
        }
        // Отклик без выраженного пика — модель ещё ничего не значит.
        if (bestValue < PEAK_PART * energy) return
        val shift = when {
            best >= n + n / 4 -> best / n - (if (best % n < n / 4) 1 else 0)
            best < n / 4 -> -1
            else -> 0
        }
        if (shift != 0) {
            offset += shift.toLong() * n
            readAligned(next - offset - history.size, history, history.size)
            engine.realign(shift, history)
        }
        peak = best - shift * n
        val heard = ref.timeOf(next - offset - peak)
        if (heard != 0L) echoDelayMs = ((ref.clock() - heard) / 1_000_000).toInt()
    }

    private fun measure() {
        var x2 = 0.0; var d2 = 0.0; var o2 = 0.0
        for (j in 0 until n) { x2 += refBlock[j] * refBlock[j]; d2 += pending[j] * pending[j]; o2 += outBlock[j] * outBlock[j] }
        // Только блоки, где слышно одно эхо: при голосе собеседника вход и не должен становиться тише.
        if (x2 > n * ACTIVE_POWER && engine.echoOnly) { inSum += d2; outSum += o2; activeBlocks++ }
    }

    /** Состояние контура одной строкой — для разбора в тестах и на стенде. */
    internal fun debug() = "захват $locked, сдвиг $offset+%.2f, отклик $peak, уход %.0f, поиск ${finder.estimate} (%.2f), голосов $votes, потеря ${engine.lost}, сомнение $doubt; "
        .format(slip, drift * 1e6, finder.score) + ((engine as? KotlinEcho)?.debug() ?: "")

    /** Сводка для журнала: что получилось за разговор. */
    fun summary(): String = when {
        locked -> "$name: эхо без собеседника тише на %.0f дБ (вычитанием %.0f дБ), возвращалось через %d мс, уход часов %+.0f млн⁻¹, перезахватов %d"
            .format(suppressionDb, linearDb, echoDelayMs, drift * 1e6, relocks)
        noEcho -> "$name: эха не было"
        else -> "$name: сдвиг не найден (опора молчала)"
    }

    companion object {
        const val BLOCK = 256
        /** Запас перед найденным сдвигом, блоков: оценка по огибающей неточна на блок-полтора. */
        private const val PRE_ROLL = 2
        /**
         * Совпадение рисунка громкости: на модели у эха 0,9 и выше, на стенде и в разговоре — 0,71–0,80 (во входе ещё
         * фон и голос у домофона); у двух разных голосов случайно бывает до 0,55 — и держится несколько оценок подряд
         * (окно сдвигается медленно). Поэтому захват — от 0,65 шесть оценок подряд (0,4 с), спор с текущим сдвигом — от 0,6.
         */
        private const val MIN_SCORE = 0.6
        private const val LOCK_SCORE = 0.65
        private const val LOCK_VOTES = 6
        private const val RELOCK_VOTES = 8
        private const val WAVE_VOTES = 3
        /** Пока модель потеряна, раз в 2 с в журнал — что показывает поиск: по этому видно, почему перезахват затянулся. */
        private const val SEARCH_LOG_BLOCKS = 125
        private const val RELOCK_VOTES_GOOD = 20
        /** Столько раз подряд поиск показал другое место — вход приглушается до выяснения. */
        private const val DOUBT_VOTES = 3
        /** Столько оценок подряд (2,6 с речи в опоре) без её рисунка во входе — эха нет. */
        private const val NO_ECHO_EVALS = 40
        private const val TOLERANCE = 3
        private const val CHECK_BLOCKS = 32
        /** Пока сдвиг ищется, вход при звуке в опоре тише в 30 раз (−30 дБ). */
        private const val SEARCH_GAIN = 0.03
        /** Громкость опоры держится ≈ 2 с (−3 дБ за 0,35 с). */
        private const val REF_HOLD = 0.985
        /** Измеренная громкость эха к опоре забывается за десятки секунд; «громче эха» — вчетверо по мощности (+6 дБ). */
        private const val COUPLING_HOLD = 0.9995
        private const val COUPLING_MARGIN = 4.0
        /** Запас осторожного режима к измеренной громкости эха: +3 дБ. */
        private const val CAUTION_MARGIN = 2.0
        /** «Рядом с прежним местом»: на 160 мс раньше … на 260 мс позже. */
        private const val CAUTION_BEFORE = 10
        private const val CAUTION_AFTER = 16
        /** Захват при говорящем собеседнике: совпадение от 0,4 в одном месте 16 оценок подряд (≈ 1 с). */
        private const val SOFT_SCORE = 0.4
        private const val SOFT_VOTES = 16
        private const val ACTIVE_POWER = 150.0 * 150.0
        /** Главный отклик — не меньше двадцатой доли всей энергии модели. */
        private const val PEAK_PART = 0.05
        /** Подстройка по «ошибке времени»: половина — сразу в сдвиг, четверть — в скорость ухода. */
        private const val MAX_MOVE = 1.5
        private const val DRIFT_STEP = 15e-6
        private const val TIME_GAIN = 0.5
        private const val DRIFT_GAIN = 0.25
        /** Больше 300 миллионных между часами двух устройств не бывает. */
        private const val MAX_DRIFT = 300e-6
        private const val SINC = 8
    }
}

/**
 * Эхоподавление одного разговора: оба контура и их опоры. Работает при 16 кГц с обеих сторон (домофон Reolink по своему
 * протоколу); иначе разговор остаётся с прежней защитой [EchoGate].
 */
internal class DuplexEcho(
    rate: Int = RATE,
    private val key: String = "",
    /**
     * Выбран ли WebRTC для этого разговора. Читается один раз: раньше каждый контур спрашивал общий выбор в момент своего
     * создания, и самопроверка звука, начатая в ту же минуту, могла дать разговору «половину» одного движка и половину другого.
     */
    webrtc: Boolean = EchoCore.webrtcActive(rate)
) {
    /**
     * Микрофон идёт через WebRTC целиком (срез гула, эхо, шум, автоусиление): выбран он. Тогда петля комнаты стоит первой —
     * после автоусиления путь эха для неё «дышал» бы вместе с усилением.
     */
    val webrtcFull = webrtc && rate == RATE && WebRtcApm.available
    /** Что реально ушло в домофон (после кодека) — опора дальнего контура. */
    val sent = RefTap(rate)
    /** Что записано в динамик планшета — опора ближнего контура. */
    val played = RefTap(rate)
    /** Дальний контур: наш голос, вернувшийся в звуке улицы (через 0,3–3 с). */
    val far = EchoLoop("свой голос с улицы", sent, rate, FAR_MIN_MS, FAR_MAX_MS, FAR_PARTS, FAR_PRESET,
        gateFloor = FAR_GATE_FLOOR, unsureOpen = FAR_UNSURE_OPEN, spectralCaution = true, softRelock = true,
        profile = WebRtcEcho.Profile.STREET,
        engine = EchoCore.engine(EchoLoop.BLOCK, FAR_PARTS, rate, FAR_PRESET, FAR_GATE_FLOOR, profile = WebRtcEcho.Profile.STREET,
            webrtc = webrtcFull))
    /** Ближний контур: звук улицы из динамика планшета в его микрофоне (до 0,7 с — запас динамика и микрофона). */
    val near = EchoLoop("улица в микрофоне", played, rate, 0, NEAR_MAX_MS, NEAR_PARTS, NEAR_PRESET, followClock = false,
        loudRms = NEAR_LOUD_RMS, gateFloor = NEAR_GATE_FLOOR, unsureGain = NEAR_UNSURE_GAIN, profile = WebRtcEcho.Profile.MICROPHONE,
        engine = EchoCore.engine(EchoLoop.BLOCK, NEAR_PARTS, rate, NEAR_PRESET, NEAR_GATE_FLOOR, minGain = NEAR_MIN_GAIN, profile = WebRtcEcho.Profile.MICROPHONE,
            webrtc = webrtcFull))
    /**
     * Петля одной комнаты: наш голос из динамика домофона по воздуху возвращается в микрофон планшета и снова уходит в домофон
     * («вот-вот начнётся завязка, звон» — показ 26.11.2026, домофон и планшет в одной комнате; на записи — через 0,44 с). Опора —
     * то же, что ушло в домофон. В доме, где домофон на улице, этой петли нет: контур её не находит и вход не трогает — поэтому
     * он нигде не глушит «на всякий случай» (запас [ROOM_PRESET] нулевой, поиск сдвига вход не закрывает). Движок здесь всегда
     * свой, и при выбранном WebRTC: тот в этом контуре резал голос хозяина (ночная проверка 26.11.2026: проходил на 55 %).
     */
    val room = EchoLoop("свой голос из домофона в микрофоне", sent, rate, ROOM_MIN_MS, FAR_MAX_MS, NEAR_PARTS, ROOM_PRESET,
        gateFloor = 1.0, unsureGain = 1.0, searchGain = 1.0, wave = true, minGain = ROOM_MIN_GAIN, engine = KotlinEcho(EchoLoop.BLOCK, NEAR_PARTS, rate, ROOM_PRESET, 1.0, ROOM_MIN_GAIN))
    /** Звук улицы пошёл с нужной частотой — контуры работают. */
    @Volatile var active = false
    /** Блок микрофона между двумя его контурами — для проверочной записи. */
    @Volatile var afterNear: ((DoubleArray) -> Unit)? = null

    /** Контур, через который идёт микрофон: он отдаёт звук, очищенный обоими (второй встроен в первый). */
    val mic: EchoLoop = if (webrtcFull) room else near

    init {
        far.drift = drifts[key] ?: 0.0
        if (webrtcFull) room.then(near) { afterNear?.invoke(it) } else near.then(room) { afterNear?.invoke(it) }
    }

    /**
     * Запомнить расхождение часов с этой камерой (до перезапуска панели): оно почти не меняется, и следующий разговор
     * начнётся уже с подстройкой, без нескольких секунд привыкания.
     */
    fun remember() {
        if (key.isNotEmpty() && far.converged) drifts[key] = far.drift
    }

    /** Конец разговора: нагрузка контуров — для журнала, движки освобождаются. */
    fun release(): String {
        val text = "нагрузка эхоподавления (одного ядра): улица %.1f %%, микрофон %.1f %%, петля комнаты %.1f %%".format(
            far.loadPercent, near.loadPercent, room.loadPercent)
        far.release(); near.release(); room.release()
        return text
    }

    companion object {
        private val drifts = java.util.concurrent.ConcurrentHashMap<String, Double>()
        const val RATE = 16_000
        /** Задержка микрофона после ближнего контура со встроенной петлёй комнаты ([EchoLoop.delay]): 3 блока, 48 мс. */
        const val NEAR_DELAY = 3 * EchoLoop.BLOCK
        const val FAR_MIN_MS = 250
        const val FAR_MAX_MS = 3_000
        const val NEAR_MAX_MS = 700
        const val ROOM_MIN_MS = 150
        const val ROOM_PRESET = 0.0
        /**
         * Подавитель остатка «улица в микрофоне» ослабляет не больше чем на 10 дБ. Без предела при одновременной речи он вырезал
         * голос хозяина вместе с улицей: у домофона почти пропадало 24–39 % четвертей секунды его речи, а эха гостя убиралось всего
         * на ≈ 4 дБ больше (ночные проверочные записи 27.11.2026, прогон [MicChainReplayTest] 29.11.2026). С пределом — 7–15 %,
         * эхо гостя громче примерно на 1 дБ. Жалоба владельца 29.11: «гость у домофона слышит хозяина крайне хреново».
         */
        const val NEAR_MIN_GAIN = 0.3
        /** Подавитель остатка в петле комнаты ослабляет не больше чем на 4,5 дБ: голос хозяина он задеть не должен. */
        const val ROOM_MIN_GAIN = 0.6
        /** Длина модели: 6 блоков = 96 мс (динамик и микрофон домофона в одном корпусе), 8 блоков = 128 мс (комната). */
        const val FAR_PARTS = 6
        const val NEAR_PARTS = 8
        /** Пока модель не сошлась: эхо не громче опоры (домофон возвращает на 12 дБ тише, с запасом на пики 2–3 кГц). */
        const val FAR_PRESET = 1.0
        /**
         * Звук с улицы не глушится целиком ни «общим замком», ни при потере модели. Разговор 26.11.2026 (у планшета говорили почти
         * всё время, модель сбивалась): из четвертей секунды речи гостя почти пропадало 9–22 %, при одновременной речи — 16–36 %;
         * так — 1–4 % и 2–8 %. Цена — своё эхо без гостя тише на 16 дБ вместо 18 на той же записи и на 17–19 дБ вместо 25 и больше
         * на модели ([EchoReplayTest], [EchoCancelTest]). Слышать гостя важнее: решение по жалобе владельца «пропадают слова».
         */
        const val FAR_GATE_FLOOR = 1.0
        /**
         * При потере модели звук с улицы глушится, только если он не громче −6 дБ от недавно отправленного: домофон возвращает наш
         * голос на 11–12 дБ тише, так что громче — это гость. Без глушения вовсе эхо после скачка задержки 2 с шло целиком.
         */
        const val FAR_UNSURE_OPEN = 0.25
        /**
         * То же у микрофона планшета: голос хозяина не глушится целиком. Разговор 26.11.2026, 16:02 (гость: «слышно тихо и с
         * пропаданиями»): из четвертей секунды речи хозяина почти пропадало 10–22 %, а пока говорит гость — 35–72 %; так — 2–7 % и
         * 9–34 %. Цена — эхо улицы, уходящее обратно в домофон, тише на 20 дБ вместо 21 (прогон той же записи).
         */
        const val NEAR_GATE_FLOOR = 1.0
        const val NEAR_UNSURE_GAIN = 1.0
        /** Динамик планшета рядом с микрофоном: эхо может быть громче записанного в динамик. */
        const val NEAR_PRESET = 4.0
        /** Звук улицы тише этого (−33 дБ от шкалы) — фон, а не речь: до захвата сдвига микрофон из-за него не глушится. */
        const val NEAR_LOUD_RMS = 700.0
    }
}
