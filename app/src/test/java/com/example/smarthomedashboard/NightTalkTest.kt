package com.example.smarthomedashboard

import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Разбор проверочного разговора без людей (`TALK_NIGHT=<папка записи>`, `TALK_OWNER`, `TALK_GUEST` — файлы, из которых планшет
 * подмешивал «хозяина» и «гостя», [TalkDebug.injected]). Подмешанное известно точно, поэтому по дорожкам с планшета видно, сколько
 * речи каждого дошло до другого и сколько эха осталось. Без переменных пропускается.
 */
class NightTalkTest {
    private val r = 16_000

    private fun pcm(file: File): ShortArray {
        val bytes = file.readBytes()
        return ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
    }

    private fun looped(source: ShortArray, rms: Double, size: Int): ShortArray {
        var sum = 0.0
        for (v in source) sum += v.toDouble() * v
        val gain = rms / sqrt(sum / source.size)
        return ShortArray(size) { (source[it % source.size] * gain).toInt().coerceIn(-32_767, 32_767).toShort() }
    }

    private fun rms(x: ShortArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from.coerceAtLeast(0) until minOf(to, x.size)) s += x[i].toDouble() * x[i]
        return sqrt(s / (to - from).coerceAtLeast(1))
    }

    /** Сдвиг (отсчётов), при котором [signal] больше всего повторяет [ref]; поиск от [fromMs] до [toMs] с шагом 4 мс, затем точнее. */
    private fun lag(ref: ShortArray, signal: ShortArray, fromMs: Int, toMs: Int, a: Int, b: Int): Int {
        var best = 0; var top = -1.0
        var ms = fromMs
        while (ms <= toMs) {
            val shift = ms * r / 1000
            val c = TalkSelfCheck.coherent(ref, signal, shift, a, b, r)
            if (c > top) { top = c; best = shift }
            ms += 4
        }
        return best
    }

    /** Прямое совпадение отсчёт в отсчёт: сдвиг от [from] до [to], при котором проекция [out] на [added] наибольшая. */
    private fun exact(added: ShortArray, out: ShortArray, from: Int, to: Int, a: Int, b: Int): Int {
        var best = from; var top = -1e30
        for (l in from..to) {
            var d = 0.0
            var i = a
            while (i < b && i + l < out.size) { d += out[i + l].toDouble() * added[i]; i += 5 }
            if (d > top) { top = d; best = l }
        }
        return best
    }

    /** По четвертям секунды: в какой доле от [added] в [out] осталось меньше 30 % (всего / пока говорит другой — [other] громкий). */
    private fun words(added: ShortArray, out: ShortArray, lag: Int, other: ShortArray?, a: Int, b: Int): String {
        val w = r / 4
        var all = 0; var lost = 0; var both = 0; var bothLost = 0
        var dotAll = 0.0; var energyAll = 0.0
        // С автоусилением (WebRTC) речь на выходе громче, чем на входе: «полностью прошла» — как в лучшей десятой доле четвертей.
        val level = rms(added, a, b)
        val ratios = ArrayList<Double>()
        var k = a
        while (k + w <= b && k + w + lag <= out.size) {
            var energy = 0.0; var dot = 0.0
            for (j in k until k + w) { energy += added[j].toDouble() * added[j]; dot += out[j + lag].toDouble() * added[j] }
            if (energy / w >= 0.04 * level * level) ratios.add(dot / energy)
            k += w
        }
        ratios.sort()
        val best = if (ratios.isEmpty()) 1.0 else ratios[(ratios.size * 9) / 10]
        val scale = if (best > 1.2) best else 1.0
        var i = a
        while (i + w <= b && i + w + lag <= out.size) {
            var energy = 0.0; var dot = 0.0
            for (j in i until i + w) { energy += added[j].toDouble() * added[j]; dot += out[j + lag].toDouble() * added[j] / scale }
            if (energy / w >= 0.04 * level * level) {
                all++; dotAll += dot; energyAll += energy
                val gone = dot / energy < 0.3
                if (gone) lost++
                if (other != null && rms(other, i, i + w) > 0.3 * rms(other, a, b)) { both++; if (gone) bothLost++ }
            }
            i += w
        }
        fun pct(x: Int, y: Int) = if (y == 0) 0 else 100 * x / y
        return "проходит на %.0f %%; почти пропало %d %% четвертей секунды, при одновременной речи — %d %% из %d".format(
            100 * dotAll / energyAll, pct(lost, all), pct(bothLost, both), both) + (if (scale > 1.0) "; усилена в %.1f раза".format(scale) else "")
    }

    @Test fun analyse() {
        val path = System.getenv("TALK_NIGHT")
        assumeTrue("нет папки (TALK_NIGHT)", !path.isNullOrBlank() && File(path).isDirectory)
        val dir = File(path)
        fun track(name: String) = File(dir, "$name.pcm").takeIf { it.isFile }?.let { pcm(it) }
        fun t0(name: String) = File(dir, "$name.t0").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
        val mic = track("mic")!!; val micRoom = track("mic_room") ?: track("mic_aec")!!; val sent = track("sent")!!; val sentRef = track("sent_ref")!!
        val rx = track("street_rx")!!; val aec = track("street_aec")!!; val played = track("street")
        val a = 12 * r; val b = minOf(mic.size, rx.size, sentRef.size, aec.size) - r
        println("NIGHT запись ${dir.name}: ${b / r} с; отправлено RMS %.0f, пик %d; улица принята RMS %.0f".format(rms(sent, a, b), sent.maxOf { kotlin.math.abs(it.toInt()) }, rms(rx, a, b)))
        // Своё эхо в звуке улицы.
        val far = lag(sentRef, rx, 150, 3_000, a, b)
        val farIn = TalkSelfCheck.coherent(sentRef, rx, far, a, b, r)
        val farOut = (0..3).maxOf { TalkSelfCheck.coherent(sentRef, aec, far + (2 + it) * EchoLoop.BLOCK / 2, a, b, r) }
        println("NIGHT своё эхо в звуке улицы: возвращается через %d мс, громкость к отправленному %.1f дБ; после очистки тише на %.1f дБ".format(
            far * 1000 / r, 10 * log10(farIn / TalkSelfCheck.coherent(sentRef, sentRef, 0, a, b, r)), 10 * log10(farIn / farOut)))
        // Петля комнаты: отправленное в микрофоне планшета.
        val room = lag(sentRef, mic, 150, 3_000, a, b)
        val roomIn = TalkSelfCheck.coherent(sentRef, mic, room, a, b, r)
        val roomOut = (0..4).maxOf { TalkSelfCheck.coherent(sentRef, micRoom, room + (2 + it) * EchoLoop.BLOCK / 2, a, b, r) }
        println("NIGHT петля комнаты: голос из домофона в микрофоне планшета через %d мс, к отправленному %.1f дБ; после очистки тише на %.1f дБ".format(
            room * 1000 / r, 10 * log10(roomIn / TalkSelfCheck.coherent(sentRef, sentRef, 0, a, b, r)), 10 * log10(roomIn / roomOut)))
        // Улица из динамика планшета в его микрофоне.
        if (played != null) {
            val lead = ((t0("mic") - t0("street")) * r / 1_000_000_000L).toInt()
            val near = lag(played, mic, lead * 1000 / r - 100, lead * 1000 / r + 700, a + lead.coerceAtLeast(0), b - r)
            val nearIn = TalkSelfCheck.coherent(played, mic, near, a + r, b - r, r)
            val nearOut = (0..4).maxOf { TalkSelfCheck.coherent(played, micRoom, near + (2 + it) * EchoLoop.BLOCK / 2, a + r, b - r, r) }
            println("NIGHT улица в микрофоне планшета: через %d мс после записи в динамик; после очистки тише на %.1f дБ".format(
                (near - lead) * 1000 / r, 10 * log10(nearIn / nearOut)))
        }
        val ownerFile = System.getenv("TALK_OWNER")?.let { File(it) }?.takeIf { it.isFile }
        val guestFile = System.getenv("TALK_GUEST")?.let { File(it) }?.takeIf { it.isFile }
        val owner = ownerFile?.let { f -> looped(pcm(f), TalkDebug.OWNER_RMS, mic.size).also { SpeechFilter(r).apply(it, it.size) } }
        val guest = guestFile?.let { looped(pcm(it), TalkDebug.GUEST_RMS, rx.size) }
        // «Гость» → хозяин: что осталось от подмешанного в звуке улицы после очистки.
        if (guest != null) {
            val l = exact(guest, aec, 400, 900, a, b)
            // «Хозяин говорит» — по отправленному, с поправкой на начало дорожек.
            val shift = ((t0("street_rx") - t0("sent")) * r / 1_000_000_000L).toInt()
            val ownerNow = ShortArray(rx.size) { val k = it + shift; if (k >= 0 && k < sent.size) sent[k] else 0 }
            println("NIGHT гость → хозяин (задержка очистки ${l * 1000 / r} мс): " + words(guest, aec, l, ownerNow, a, b))
        }
        // «Хозяин» → гость: что осталось от подмешанного в микрофоне после обоих контуров.
        if (owner != null) {
            val l = exact(owner, micRoom, 500, 1_100, a, b)
            val shift = ((t0("mic") - t0("street_rx")) * r / 1_000_000_000L).toInt()
            val guestNow = guest?.let { g -> ShortArray(mic.size) { val k = it + shift; if (k >= 0 && k < g.size) g[k] else 0 } }
            println("NIGHT хозяин → гость (задержка очистки ${l * 1000 / r} мс): " + words(owner, micRoom, l, guestNow, a, b))
            track("mic_aec")?.let { between ->
                // Дорожка между контурами пишется блоками и начинается позже: сдвиг ищется шире.
                val l2 = exact(owner, between, 0, 1_400, a, b)
                println("NIGHT   из них после первого контура (улица из динамика; сдвиг ${l2 * 1000 / r} мс): " + words(owner, between, l2, guestNow, a, b))
            }
            val l0 = exact(owner, mic, 0, 64, a, b)
            println("NIGHT   в самом микрофоне до очистки (сдвиг $l0): " + words(owner, mic, l0, guestNow, a, b))
            println("NIGHT   громкость в микрофоне: всего %.0f, подмешанный хозяин %.0f".format(rms(mic, a, b), rms(owner, a, b)))
        }
        // Пересчёт нынешним кодом: те же дорожки с планшета через контуры на этом компьютере (петля не замкнута — вход прежний).
        hostLibrary()
        val duplex = DuplexEcho()
        var roomLost = 0
        duplex.room.log = { if (it.contains("потеряна")) roomLost++ }
        val playedTrack = played
        if (playedTrack != null) {
            val input = mic.copyOf().also { if (!duplex.webrtcFull) SpeechFilter(r).apply(it, it.size) }
            val out = ShortArray(input.size)
            val leadPlayed = ((t0("mic") - t0("street")) * r / 1_000_000_000L).toInt()
            val leadSent = ((t0("mic") - t0("sent_ref")) * r / 1_000_000_000L).toInt()
            var wroteP = 0; var wroteS = 0; var at = 0
            val buf = ShortArray(320)
            while (at + 320 <= input.size) {
                val untilP = minOf(playedTrack.size, at + 320 + leadPlayed)
                while (wroteP + 1_024 <= untilP) { duplex.played.write(playedTrack.copyOfRange(wroteP, wroteP + 1_024), 1_024); wroteP += 1_024 }
                val untilS = minOf(sentRef.size, at + 320 + leadSent)
                while (wroteS + 1_024 <= untilS) { duplex.sent.write(sentRef.copyOfRange(wroteS, wroteS + 1_024), 1_024); wroteS += 1_024 }
                System.arraycopy(input, at, buf, 0, 320); duplex.mic.process(buf, 320); System.arraycopy(buf, 0, out, at, 320)
                at += 320
            }
            println("NIGHT пересчёт: " + duplex.near.summary().substringBefore(", возвращалось") + "; " + duplex.room.summary().substringBefore(", возвращалось"))
            println("NIGHT пересчёт хозяин → гость: потерь модели петли $roomLost")
            // При полном тракте WebRTC срез басов идёт после него: сравнивать нужно с речью без нашего среза.
            val said = if (duplex.webrtcFull) ownerFile?.let { looped(pcm(it), TalkDebug.OWNER_RMS, mic.size) } else owner
            if (said != null) {
                val l = exact(said, out, 500, 1_300, a, b)
                println("NIGHT пересчёт хозяин → гость: " + words(said, out, l, null, a, b))
            }
            val nearLag = lag(playedTrack, mic, leadPlayed * 1000 / r - 100, leadPlayed * 1000 / r + 700, a + r, b - r)
            println("NIGHT пересчёт: улица в микрофоне тише на %.1f дБ, петля комнаты — на %.1f дБ".format(
                10 * log10(TalkSelfCheck.coherent(playedTrack, mic, nearLag, a + r, b - r, r) / (0..5).maxOf { TalkSelfCheck.coherent(playedTrack, out, nearLag + (2 + it) * EchoLoop.BLOCK / 2, a + r, b - r, r) }),
                10 * log10(roomIn / (0..5).maxOf { TalkSelfCheck.coherent(sentRef, out, room + (2 + it) * EchoLoop.BLOCK / 2, a, b, r) })))
        }
        run {
            val out = ShortArray(rx.size)
            val lead = ((t0("street_rx") - t0("sent_ref")) * r / 1_000_000_000L).toInt()
            var wrote = 0; var at = 0
            val buf = ShortArray(320)
            while (at + 320 <= rx.size) {
                val until = minOf(sentRef.size, at + 320 + lead)
                while (wrote + 1_024 <= until) { duplex.sent.write(sentRef.copyOfRange(wrote, wrote + 1_024), 1_024); wrote += 1_024 }
                System.arraycopy(rx, at, buf, 0, 320); duplex.far.process(buf, 320); System.arraycopy(buf, 0, out, at, 320)
                at += 320
            }
            println("NIGHT пересчёт: " + duplex.far.summary().substringBefore(", возвращалось"))
            if (guest != null) println("NIGHT пересчёт гость → хозяин: " + words(guest, out, exact(guest, out, 400, 900, a, b), null, a, b))
            println("NIGHT пересчёт: своё эхо в звуке улицы тише на %.1f дБ".format(
                10 * log10(farIn / (0..3).maxOf { TalkSelfCheck.coherent(sentRef, out, far + (2 + it) * EchoLoop.BLOCK / 2, a, b, r) })))
        }
    }
}
