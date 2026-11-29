package com.example.smarthomedashboard

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Разбор проверочных записей со стенда (docs/talk-tz.md, «Одновременный разговор»): записи разговора или измерения
 * [TalkProbe], скопированные с планшета в папку, прогоняются через то же эхоподавление, что в приложении, и
 * печатаются цифры — насколько эхо стало тише, какой сдвиг и уход часов. Так настройки проверяются на настоящем
 * звуке без планшета. Запуск: `TALK_REPLAY=<папка> ./gradlew testDebugUnitTest --tests "*EchoReplayTest*" -i`;
 * без переменной тест пропускается. `TALK_GUEST=<файл.pcm>` (16 кГц) — подмешать во вход голос собеседника разной
 * громкости и проверить, проходит ли он. Записи в репозиторий не попадают.
 */
class EchoReplayTest {
    /** [marks] — когда сколько отсчётов дорожки уже было записано (время в наносекундах → число отсчётов), если планшет это записал. */
    private class Track(val pcm: ShortArray, val rate: Int, val startNs: Long, val marks: List<Pair<Long, Long>>? = null)

    private fun pcm(file: File): ShortArray {
        val bytes = file.readBytes()
        return ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
    }

    private fun track(dir: File, name: String): Track? {
        val file = File(dir, "$name.pcm")
        if (!file.exists()) return null
        val rate = File(dir, "$name.rate").takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 16_000
        val start = File(dir, "$name.t0").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0L
        val marks = File(dir, "$name.marks").takeIf { it.exists() }?.readLines()?.mapNotNull { line ->
            val parts = line.trim().split(' ')
            if (parts.size == 2) parts[0].toLongOrNull()?.let { t -> parts[1].toLongOrNull()?.let { t to it } } else null
        }?.takeIf { it.isNotEmpty() }
        return Track(pcm(file), rate, start, marks)
    }

    private fun rms(x: ShortArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from.coerceAtLeast(0) until minOf(to, x.size)) s += x[i].toDouble() * x[i]
        return sqrt(s / (to - from).coerceAtLeast(1))
    }

    private fun coherent(ref: ShortArray, signal: ShortArray, shift: Int, from: Int, to: Int, rate: Int) = TalkSelfCheck.coherent(ref, signal, shift, from, to, rate)

    private class Result(val out: ShortArray, val loop: EchoLoop)

    /** Прогон контура: опора и вход подаются в том же порядке по времени, что на планшете (по началу дорожек). */
    private fun run(loop: EchoLoop, tap: RefTap, ref: Track, cap: ShortArray, lead: Int, rate: Int, log: Boolean, capStartNs: Long = 0): Result {
        var at = 0
        if (log) loop.log = { println("REPLAY   %.1f с: $it".format(at.toDouble() / rate)) }
        val out = ShortArray(cap.size)
        val chunk = rate / 50
        var written = 0
        var markAt = 0
        val buf = ShortArray(chunk)
        while (at + chunk <= cap.size) {
            // К этому мгновению в опоре записано всё до (время входа + lead).
            // К этому мгновению в опоре записано всё до (время входа + lead). Если в записи есть отметки времени опоры
            // ([TalkDebug.mark]) — ровно то, что было записано на планшете к этому мгновению: отправитель выбрасывает паузы
            // (сжатие очереди домофона), и по одному счёту отсчётов опора оказалась бы «раньше времени».
            val marks = ref.marks
            if (marks != null && capStartNs != 0L) {
                val now = capStartNs + (at + chunk) * 1_000_000_000L / rate
                while (markAt < marks.size && marks[markAt].first <= now) {
                    val until = minOf(marks[markAt].second.toInt(), ref.pcm.size)
                    if (until > written) { tap.write(ref.pcm.copyOfRange(written, until), until - written); written = until }
                    markAt++
                }
            } else {
                val refUntil = minOf(ref.pcm.size, at + chunk + lead)
                while (written + 1_024 <= refUntil) { tap.write(ref.pcm.copyOfRange(written, written + 1_024), 1_024); written += 1_024 }
            }
            System.arraycopy(cap, at, buf, 0, chunk)
            loop.process(buf, chunk)
            System.arraycopy(buf, 0, out, at, chunk)
            at += chunk
            if (System.getenv("TALK_TRACE") != null && at % (System.getenv("TALK_TRACE")!!.toInt() * rate) == 0) println("REPLAY     ${at / rate} с: ${loop.debug()}")
        }
        // Выход совмещается со входом: задержка контура — 2 блока.
        val latency = loop.delay
        return Result(ShortArray(out.size) { if (it + latency < out.size) out[it + latency] else 0 }, loop)
    }

    private fun replay(title: String, make: () -> Pair<EchoLoop, RefTap>, ref: Track, cap: Track, onDevice: Track?, guest: ShortArray?) {
        val rate = cap.rate
        val lead = if (ref.startNs != 0L && cap.startNs != 0L) ((cap.startNs - ref.startNs) * rate / 1_000_000_000L).toInt() else 0
        println("REPLAY $title: опора ${ref.pcm.size / rate} с, вход ${cap.pcm.size / rate} с, вход начался на ${lead * 1000L / rate} мс позже опоры")
        val (loop, tap) = make()
        val result = run(loop, tap, ref, cap.pcm, lead, rate, log = true, capStartNs = cap.startNs)
        val out = result.out
        val seconds = cap.pcm.size / rate
        println("REPLAY   итог: ${loop.summary()}")
        println("REPLAY   нагрузка: %.2f %% одного ядра этого компьютера".format(loop.loadPercent))
        if (!loop.locked) return
        val shift = loop.alignment.toInt()
        // По 2 с: громкость опоры (там, откуда сейчас приходит эхо), входа, выхода при разборе и выхода на планшете.
        val line = StringBuilder("REPLAY   по 2 с — опора | вход → выход" + (if (onDevice != null) " / на планшете" else "") + ":")
        var s = 0
        while (s + 2 <= seconds) {
            val a = s * rate; val b = (s + 2) * rate
            line.append("\nREPLAY     %2d с: %5.0f | %5.0f → %5.0f".format(s, rms(ref.pcm, a - shift, b - shift), rms(cap.pcm, a, b), rms(out, a, b)))
            if (onDevice != null) line.append(" / %5.0f".format(rms(onDevice.pcm, a + 2 * EchoLoop.BLOCK, b + 2 * EchoLoop.BLOCK)))
            s += 2
        }
        println(line)
        // Участки (секунды «от-до» через запятую в TALK_SEGMENTS): эхо — то, что повторяет опору; остальное — голос
        // собеседника и фон. Сколько осталось того и другого после очистки.
        System.getenv("TALK_SEGMENTS")?.split(',')?.forEach { range ->
            val (a, b) = range.trim().split('-').map { it.trim().toInt() * rate }
            fun parts(x: ShortArray, extra: Int): Pair<Double, Double> {
                val coh = coherent(ref.pcm, x, shift + extra, a + extra, b + extra, rate)
                return coh to (coherent(x, x, 0, a + extra, b + extra, rate) - coh).coerceAtLeast(1.0)
            }
            val (echoIn, otherIn) = parts(cap.pcm, 0)
            val (echoOut, otherOut) = parts(out, 0)
            val text = StringBuilder("REPLAY   участок $range с: эхо тише на %.1f дБ, остальное (голос, фон) изменилось на %+.1f дБ".format(
                10 * log10(echoIn / echoOut), 10 * log10(otherOut / otherIn)))
            if (onDevice != null) {
                val (echoDev, otherDev) = parts(onDevice.pcm, 2 * EchoLoop.BLOCK)
                text.append("; на планшете: эхо тише на %.1f дБ, остальное %+.1f дБ".format(10 * log10(echoIn / echoDev), 10 * log10(otherDev / otherIn)))
            }
            println(text)
        }
        val from = minOf(12, seconds / 3) * rate
        val to = cap.pcm.size
        val before = coherent(ref.pcm, cap.pcm, shift, from, to, rate)
        println("REPLAY   эхо (то, что повторяет опору) с %d-й секунды: тише на %.1f дБ".format(from / rate, 10 * log10(before / coherent(ref.pcm, out, shift, from, to, rate))))
        if (onDevice != null) println("REPLAY   то же на планшете: тише на %.1f дБ".format(
            10 * log10(before / coherent(ref.pcm, onDevice.pcm, shift + 2 * EchoLoop.BLOCK, from, to, rate))))
        File(System.getenv("TALK_REPLAY"), "replay_${title.substringBefore(' ')}.pcm").writeBytes(
            ByteArray(out.size * 2) { i -> if (i % 2 == 0) out[i / 2].toByte() else (out[i / 2].toInt() shr 8).toByte() })
        if (guest == null) return
        // Одновременная речь на настоящем эхе: во вход подмешан голос собеседника разной громкости (к громкости эха).
        val echoRms = rms(cap.pcm, from, to)
        val guestRms = rms(guest, 0, guest.size)
        for (db in listOf(-6, 0, 6, 12)) {
            val gain = echoRms * Math.pow(10.0, db / 20.0) / guestRms
            val added = ShortArray(cap.pcm.size) { if (it >= from) (guest[(it - from) % guest.size] * gain).toInt().coerceIn(-32_768, 32_767).toShort() else 0 }
            val mixed = ShortArray(cap.pcm.size) { (cap.pcm[it] + added[it]).coerceIn(-32_768, 32_767).toShort() }
            val (l2, t2) = make()
            val r2 = run(l2, t2, ref, mixed, lead, rate, log = false, capStartNs = cap.startNs)
            // У движка может быть своя небольшая задержка (WebRTC — несколько миллисекунд): выход совмещается с подмешанным
            // по наибольшему совпадению, иначе сравнение «отсчёт в отсчёт» показывает пропажу там, где её нет.
            var lag = 0; var bestDot = -1.0
            for (l in 0..320) {
                var d = 0.0
                var i = from
                while (i < to - 320) { d += r2.out[i + l].toDouble() * added[i]; i += 3 }
                if (d > bestDot) { bestDot = d; lag = l }
            }
            val moved = if (lag == 0) r2.out else ShortArray(r2.out.size) { if (it + lag < r2.out.size) r2.out[it + lag] else 0 }
            var dot = 0.0; var energy = 0.0
            for (i in from until to) { dot += moved[i].toDouble() * added[i]; energy += added[i].toDouble() * added[i] }
            if (lag != 0) println("REPLAY     задержка движка сверх обычной: $lag отсчётов")
            println("REPLAY   собеседник %+d дБ к эху: проходит на %.0f %%, эхо под ним тише на %.1f дБ; %s".format(db, 100 * dot / energy,
                10 * log10(before / coherent(ref.pcm, r2.out, shift, from, to, rate)), l2.summary().substringAfter(": ")))
            println("REPLAY     " + words(added, moved, ref.pcm, from, to, shift, rate))
        }
    }

    /**
     * «Пропадают слова»: подмешанная речь по четвертям секунды — в какой доле четвертей от неё осталось меньше 30 % (почти
     * пропала) и 30–60 % (ослаблена); отдельно — четверти, где в опоре в это время тихо и где громко (одновременная речь).
     * Среднее «проходит на N %» таких провалов не показывает (разговор 26.11.2026).
     */
    private fun words(added: ShortArray, out: ShortArray, ref: ShortArray, from: Int, to: Int, shift: Int, rate: Int): String {
        val w = rate / 4
        val map = StringBuilder()
        var all = 0; var lost = 0; var weak = 0; var calm = 0; var calmLost = 0; var both = 0; var bothLost = 0
        var i = from
        while (i + w <= to) {
            var energy = 0.0; var dot = 0.0
            for (j in i until i + w) { energy += added[j].toDouble() * added[j]; dot += out[j].toDouble() * added[j] }
            if (energy / w >= 150.0 * 150.0) {
                val pass = dot / energy
                val refRms = rms(ref, i - shift, i - shift + w)
                all++
                if (pass < 0.3) lost++ else if (pass < 0.6) weak++
                if (refRms < 300) { calm++; if (pass < 0.3) calmLost++ } else if (refRms >= 1_000) { both++; if (pass < 0.3) bothLost++ }
                map.append(if (pass < 0.3) 'X' else if (pass < 0.6) 'w' else '.')
            } else map.append(' ')
            if (map.length % 41 == 40) map.append('|')
            i += w
        }
        fun pct(a: Int, b: Int) = if (b == 0) 0 else 100 * a / b
        if (System.getenv("TALK_TRACE") != null) println("REPLAY     карта с ${from / rate}-й с, по 10 с: $map")
        return "слова: почти пропало ${pct(lost, all)} %, ослаблено ${pct(weak, all)} %; при тихой опоре пропало ${pct(calmLost, calm)} % из $calm, при громкой — ${pct(bothLost, both)} % из $both"
    }

    @Test fun replayRecordedTracks() {
        hostLibrary()
        val path = System.getenv("TALK_REPLAY")
        assumeTrue("нет папки с записями (TALK_REPLAY)", !path.isNullOrBlank() && File(path).isDirectory)
        val dir = File(path!!)
        val guest = System.getenv("TALK_GUEST")?.let { File(it) }?.takeIf { it.isFile }?.let { pcm(it) }
        val sent = track(dir, "sent_ref")
        val street = track(dir, "street_rx")
        if (sent != null && street != null && street.rate == DuplexEcho.RATE) {
            replay("дальний контур (свой голос в звуке улицы)", { DuplexEcho().let { it.far to it.sent } }, sent, street, track(dir, "street_aec"), guest)
        }
        // Домофон в одной комнате с планшетом: то, что сыграл динамик планшета, снова в микрофоне домофона (`TALK_STREET_LOOP`).
        val playedOut = track(dir, "street")
        if (System.getenv("TALK_STREET_LOOP") != null && playedOut != null && street != null && street.rate == DuplexEcho.RATE) {
            replay("уличная петля (сыгранное планшетом в микрофоне домофона)", {
                val tap = RefTap(DuplexEcho.RATE)
                EchoLoop("уличная петля", tap, DuplexEcho.RATE, 100, DuplexEcho.FAR_MAX_MS, DuplexEcho.NEAR_PARTS, 0.0,
                    gateFloor = 1.0, unsureGain = 1.0, searchGain = 1.0, wave = true, minGain = DuplexEcho.ROOM_MIN_GAIN,
                    engine = KotlinEcho(EchoLoop.BLOCK, DuplexEcho.NEAR_PARTS, DuplexEcho.RATE, 0.0, 1.0, DuplexEcho.ROOM_MIN_GAIN)) to tap
            }, playedOut, street, null, null)
        }
        val cleaned = track(dir, "mic_aec")
        if (sent != null && cleaned != null && cleaned.rate == DuplexEcho.RATE) {
            replay("петля комнаты (свой голос из домофона в микрофоне)", { DuplexEcho().let { it.room to it.sent } }, sent, cleaned, track(dir, "mic_room"), null)
        }
        val played = track(dir, "street")
        val mic = track(dir, "mic")
        if (played != null && mic != null && mic.rate == DuplexEcho.RATE && played.rate == DuplexEcho.RATE) {
            replay("ближний контур (улица в микрофоне)", { DuplexEcho().let { it.near.then(null); it.near to it.played } }, played, mic, track(dir, "mic_aec"), guest)
        }
    }
}
