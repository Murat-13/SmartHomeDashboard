package com.example.smarthomedashboard

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Проверочная запись звука последнего разговора — только если на планшете создан файл
 * `Android/data/<пакет>/files/talk_debug/on` (через adb, для разбора хрипа и эха). Без него ничего не пишется.
 *
 * Дорожки (16 бит, моно, без заголовка): `mic.pcm` — микрофон до обработки, `mic_aec.pcm` — после эхоподавления,
 * `sent.pcm` — что отдано каналу, `sent_ref.pcm` — что реально ушло в домофон (после кодека, без пропущенных
 * блоков), `street_rx.pcm` — звук с улицы как пришёл, `street_aec.pcm` — после эхоподавления, `street.pcm` — как он
 * прозвучал в динамике планшета. Каждый разговор перезаписывает прежние; не длиннее [MAX_SECONDS] с. В резервные
 * копии и на GitHub не попадает. Файл `no_aec` в той же папке выключает эхоподавление (сравнение со старой защитой),
 * файл `no_ns` — шумоподавление голоса хозяина и защиту от завязки; файлы `inject` и `inject_guest` подмешивают речь
 * «хозяина» и «гостя» (проверка разговора без людей), `engine_own` и `engine_webrtc` выбирают движок на время проверки,
 * `stall_talk` — заминка отправки голоса на 0,9 с через 30 с разговора (проверка перезахвата эха).
 */
internal object TalkDebug {
    private const val MAX_SECONDS = 90
    @Volatile private var dir: File? = null
    /** Для проверки «Проверочного режима» при каждой записи: он гаснет сам (через сутки или кнопкой), посреди разговора тоже. */
    @Volatile private var allowed: (() -> Boolean)? = null
    private val files = HashMap<String, FileOutputStream>()
    private val written = HashMap<String, Long>()

    /** Начать новую запись (прежняя затирается), если проверочная запись включена. */
    @Synchronized fun begin(context: Context) {
        end()
        val d = context.getExternalFilesDir(null)?.takeIf { DebugSwitches.allowed(context) }?.let { File(it, "talk_debug") } ?: return
        dir = if (File(d, "on").exists()) d else null
        val app = context.applicationContext
        allowed = { DebugSwitches.allowed(app) }
    }

    /** Пишем, только пока запись начата и «Проверочный режим» не погас: иначе запись кончается (аудит 02.12.2026). */
    private fun open(): File? {
        val d = dir ?: return null
        if (allowed?.invoke() != true) { end(); return null }
        return d
    }

    @Synchronized fun write(track: String, pcm: ShortArray, count: Int, rate: Int) {
        val d = open() ?: return
        val done = written[track] ?: 0L
        if (count <= 0 || done > MAX_SECONDS.toLong() * rate * 2) return
        val out = files.getOrPut(track) {
            File(d, "$track.rate").writeText(rate.toString())
            // Когда дорожка началась (по общим часам): по этому записи разных дорожек совмещаются при разборе.
            File(d, "$track.t0").writeText(System.nanoTime().toString())
            FileOutputStream(File(d, "$track.pcm"))
        }
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) { bytes[2 * i] = pcm[i].toByte(); bytes[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() }
        runCatching { out.write(bytes) }
        written[track] = done + bytes.size
    }

    /**
     * Отметка времени дорожки: сколько отсчётов в неё записано к этому мгновению (файл `<дорожка>.marks`, строки «время число»).
     * Нужна опоре эхоподавления: отправитель выбрасывает паузы, и по одному счёту отсчётов не восстановить, когда что ушло, —
     * без этого разбор записи после сжатия очереди домофона расходился с тем, что было на планшете (27.11.2026).
     */
    @Synchronized fun mark(track: String) {
        val d = open() ?: return
        val done = written[track] ?: return
        if (done > MAX_SECONDS.toLong() * 16_000 * 2) return
        val out = files.getOrPut("$track.marks") { FileOutputStream(File(d, "$track.marks")) }
        runCatching { out.write("${System.nanoTime()} ${done / 2}\n".toByteArray()) }
    }

    /** Есть ли в папке проверочных записей файл-переключатель [name] (создаётся через adb для измерений). */
    fun flag(context: Context, name: String): Boolean =
        DebugSwitches.allowed(context) && context.getExternalFilesDir(null)?.let { File(File(it, "talk_debug"), name).exists() } == true

    /**
     * «Подставные собеседники» для проверок без людей. При файле `inject` рядом с `on` в микрофон подмешивается речь из
     * `speech.pcm` (как будто говорят у планшета), при файле `inject_guest` в принятый звук улицы — речь из `guest.pcm` (как
     * будто говорят у домофона; она по-настоящему играет из динамика планшета). Файлы — 16 кГц, 16 бит; громкость приводится к
     * [rms]. Дальше всё настоящее: домофон, комната, оба микрофона. Без «Проверочного режима» и файлов — null.
     */
    fun injected(context: Context, flag: String, file: String, rms: Double): ShortArray? {
        if (!flag(context, flag)) return null
        val source = context.getExternalFilesDir(null)?.let { File(File(it, "talk_debug"), file) }?.takeIf { it.isFile } ?: return null
        val bytes = runCatching { source.readBytes() }.getOrNull() ?: return null
        val pcm = ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
        var sum = 0.0
        for (v in pcm) sum += v.toDouble() * v
        val now = kotlin.math.sqrt(sum / pcm.size.coerceAtLeast(1))
        if (now < 1.0) return null
        val gain = rms / now
        return ShortArray(pcm.size) { (pcm[it] * gain).toInt().coerceIn(-32_767, 32_767).toShort() }
    }

    /** Голос с метра в микрофоне этого планшета до обработки — RMS около 900 вместе с паузами; голос у домофона в принятом звуке — около 1100 (записи 26.11.2026). */
    const val OWNER_RMS = 900.0
    const val GUEST_RMS = 1_100.0

    /** Речь «гостя» на время разговора ([injected]); null — обычная работа. */
    @Volatile var guest: ShortArray? = null
    @Volatile var guestAt = 0

    @Synchronized fun end() {
        files.values.forEach { runCatching { it.close() } }
        files.clear()
        written.clear()
        dir = null
        allowed = null
    }
}
