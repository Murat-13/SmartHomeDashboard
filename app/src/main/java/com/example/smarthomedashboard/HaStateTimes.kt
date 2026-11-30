package com.example.smarthomedashboard

import java.util.Calendar
import java.util.TimeZone

/**
 * Метки времени состояния Home Assistant, мс UTC по часам сервера HA. [updated] — когда изменилось значение или атрибуты;
 * [reported] — когда интеграция в последний раз записала состояние (HA 2024.3+), даже без изменения. Ни одна из них сама по
 * себе не доказывает, что устройство измерило значение недавно (docs/energy-center.md, «Свежесть показаний»).
 */
data class HaStateTimes(val changed: Long? = null, val updated: Long? = null, val reported: Long? = null) {
    companion object {
        /** Из полного состояния (`get_states`, `new_state` события): ISO-строки. */
        fun fromState(json: org.json.JSONObject): HaStateTimes? {
            val changed = HaTime.parse(json.optString("last_changed").takeIf { it.isNotBlank() })
            val updated = HaTime.parse(json.optString("last_updated").takeIf { it.isNotBlank() }) ?: changed
            val reported = HaTime.parse(json.optString("last_reported").takeIf { it.isNotBlank() })
            return if (changed == null && updated == null && reported == null) null else HaStateTimes(changed, updated, reported)
        }

        /** Из сжатого состояния `subscribe_entities`: секунды с дробью («lc», «lu», «lr»). */
        fun fromCompressed(json: org.json.JSONObject): HaStateTimes? {
            fun seconds(key: String) = json.optDouble(key).takeIf { it.isFinite() && it > 0 }?.let { (it * 1_000).toLong() }
            val changed = seconds("lc")
            val updated = seconds("lu") ?: changed
            val reported = seconds("lr")
            return if (changed == null && updated == null && reported == null) null else HaStateTimes(changed, updated, reported)
        }
    }
}

/** Разбор времени HA без java.time (minSdk 24): «2026-12-01T10:00:00.123456+00:00», «…Z», без дробной части. */
internal object HaTime {
    fun parse(text: String?): Long? {
        val s = text?.trim().orEmpty()
        if (s.length < 19 || s[4] != '-' || s[7] != '-' || (s[10] != 'T' && s[10] != ' ') || s[13] != ':' || s[16] != ':') return null
        fun int(from: Int, to: Int) = s.substring(from, to).toIntOrNull()
        val year = int(0, 4) ?: return null
        val month = int(5, 7) ?: return null
        val day = int(8, 10) ?: return null
        val hour = int(11, 13) ?: return null
        val minute = int(14, 16) ?: return null
        val second = int(17, 19) ?: return null
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null
        var i = 19
        var millis = 0
        if (i < s.length && s[i] == '.') {
            i++
            val start = i
            while (i < s.length && s[i].isDigit()) i++
            val digits = s.substring(start, i)
            if (digits.isEmpty()) return null
            millis = (digits + "000").substring(0, 3).toInt()
        }
        var offsetMin = 0
        if (i < s.length) {
            val zone = s.substring(i)
            if (zone == "Z" || zone == "z") offsetMin = 0
            else {
                if (zone.length != 6 || (zone[0] != '+' && zone[0] != '-') || zone[3] != ':') return null
                val h = zone.substring(1, 3).toIntOrNull() ?: return null
                val m = zone.substring(4, 6).toIntOrNull() ?: return null
                offsetMin = (h * 60 + m) * if (zone[0] == '-') -1 else 1
            }
        }
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            isLenient = false
            set(year, month - 1, day, hour, minute, second.coerceAtMost(59))
            set(Calendar.MILLISECOND, millis)
        }
        val utc = try { calendar.timeInMillis } catch (_: IllegalArgumentException) { return null }
        return utc - offsetMin * 60_000L
    }

    /** Метка устройства в атрибуте или состоянии: ISO-время или секунды/миллисекунды с 1970 года. */
    fun parseAny(text: String?): Long? {
        val s = text?.trim().orEmpty()
        if (s.isEmpty()) return null
        parse(s)?.let { return it }
        val number = s.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: return null
        return when {
            number > 1e14 -> null                       // микросекунды и мусор
            number > 1e11 -> number.toLong()            // миллисекунды
            number > 1e8 -> (number * 1_000).toLong()   // секунды
            else -> null
        }
    }
}

/**
 * Сдвиг часов планшета относительно HA: (время приёма − `time_fired` события). Задержка сети только увеличивает
 * разницу, поэтому берётся наименьшая из последних [WINDOW]; без событий — 0 (часы считаются согласованными).
 */
internal class HaClockOffset {
    private val samples = ArrayDeque<Long>()
    @Volatile var offsetMs: Long = 0L
        private set
    var known = false
        private set

    fun observe(firedMs: Long, receivedMs: Long) {
        val sample = receivedMs - firedMs
        if (kotlin.math.abs(sample) > MAX_SKEW_MS) return
        samples.addLast(sample)
        while (samples.size > WINDOW) samples.removeFirst()
        offsetMs = samples.min()
        known = true
    }

    fun reset() { samples.clear(); offsetMs = 0L; known = false }

    private companion object {
        const val WINDOW = 32
        /** Больше суток расхождения — испорченная метка, а не сдвиг часов. */
        const val MAX_SKEW_MS = 24 * 3_600_000L
    }
}
