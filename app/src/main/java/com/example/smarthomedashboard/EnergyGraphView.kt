package com.example.smarthomedashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * График «Энергоцентра»: несколько рядов на общей шкале, полоса «минимум–максимум» у усреднённых точек, разрывы там,
 * где данных не было (линия через пробел не проводится), курсор по касанию. Пути строятся при смене данных или размера,
 * в кадре только рисуются.
 */
internal class EnergyGraphView(context: Context) : View(context) {
    class Line(val title: String, val color: Int, val points: List<EnergyStore.Point>)

    private var lines: List<Line> = emptyList()
    private var from = 0L
    private var to = 1L
    private var unit = ""
    private var kilo = false
    private var low = 0.0
    private var high = 1.0
    private var note = ""
    private val paths = ArrayList<Path>()
    private val bands = ArrayList<FloatArray>()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val gridPaint = Paint().apply { color = DuskTile.DIVIDER; strokeWidth = 1f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = EnergyFlowView.SECONDARY; typeface = DuskTile.font(context, 400) }
    private val cursorPaint = Paint().apply { color = Color.argb(160, 255, 255, 255); strokeWidth = 2f }
    private val density = resources.displayMetrics.density
    private var cursor = -1f
    /** Касание графика: раскрытая карточка продлевает свой таймер. */
    var onTouch: (() -> Unit)? = null
    /** Подпись под курсором (время и значения рядов); пусто — курсора нет. */
    var cursorText = ""
        private set
    private val xLabels = ArrayList<Pair<Float, String>>()
    private val yLabels = ArrayList<Pair<Float, String>>()

    private val left get() = 54f * density
    private val right get() = width - 10f * density
    private val top get() = 30f * density
    private val bottom get() = height - 24f * density

    fun show(lines: List<Line>, from: Long, to: Long, unit: String, includeZero: Boolean, note: String = "") {
        this.lines = lines
        this.from = from
        this.to = maxOf(to, from + 1)
        this.unit = unit
        this.note = note
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        lines.forEach { line -> line.points.forEach { p -> if (p.min < min) min = p.min; if (p.max > max) max = p.max } }
        if (!min.isFinite() || !max.isFinite()) { min = 0.0; max = 1.0 }
        if (includeZero) { min = minOf(min, 0.0); max = maxOf(max, 0.0) }
        if (max - min < 1e-6) { max += 1.0; min -= if (includeZero && min >= 0) 0.0 else 1.0 }
        val pad = (max - min) * 0.08
        low = if (includeZero && min >= 0) 0.0 else min - pad
        high = max + pad
        kilo = unit == "Вт" && maxOf(kotlin.math.abs(low), kotlin.math.abs(high)) >= 2_000
        cursor = -1f
        cursorText = ""
        contentDescription = if (lines.all { it.points.isEmpty() }) "График: данных за период нет" else "График: " + lines.filter { it.points.isNotEmpty() }
            .joinToString(", ") { line -> "${line.title} от ${number(line.points.minOf { it.min })} до ${number(line.points.maxOf { it.max })} ${if (kilo) "кВт" else unit}" }
        rebuild()
        invalidate()
    }

    val isEmpty get() = lines.all { it.points.isEmpty() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); rebuild() }

    private fun x(ts: Long) = left + (right - left) * ((ts - from).toFloat() / (to - from).toFloat())
    private fun y(value: Double) = bottom - (bottom - top) * ((value - low) / (high - low)).toFloat()

    private fun rebuild() {
        paths.clear(); bands.clear(); xLabels.clear(); yLabels.clear()
        if (width <= 0 || height <= 0) return
        lines.forEach { line ->
            val path = Path()
            val band = FloatArray(line.points.size * 4)
            // Пробел: соседние точки дальше друг от друга, чем три обычных шага ряда.
            val steps = line.points.zipWithNext { a, b -> b.ts - a.ts }.sorted()
            val usual = steps.getOrNull(steps.size / 2) ?: 0L
            var previous: EnergyStore.Point? = null
            line.points.forEachIndexed { i, p ->
                val px = x(p.ts)
                val gap = previous == null || (usual > 0 && p.ts - previous!!.ts > usual * 3 + 60_000L)
                if (gap) path.moveTo(px, y(p.avg)) else path.lineTo(px, y(p.avg))
                band[i * 4] = px; band[i * 4 + 1] = y(p.min); band[i * 4 + 2] = px; band[i * 4 + 3] = y(p.max)
                previous = p
            }
            paths += path
            bands += band
        }
        val span = to - from
        val format = SimpleDateFormat(if (span <= 2 * EnergyStore.DAY_MS) "HH:mm" else if (span <= 90 * EnergyStore.DAY_MS) "dd.MM" else "MM.yy", Locale("ru"))
        for (i in 0..4) xLabels += (left + (right - left) * i / 4f) to format.format(Date(from + span * i / 4))
        for (i in 0..3) {
            val value = low + (high - low) * i / 3.0
            yLabels += y(value) to number(value)
        }
    }

    private fun number(value: Double): String = if (kilo) EnergyText.number(value / 1_000, 1) else EnergyText.number(value, if (kotlin.math.abs(high - low) < 20) 1 else 0)

    override fun onDraw(canvas: Canvas) {
        if (width <= 0) return
        textPaint.textSize = 12f * density
        textPaint.textAlign = Paint.Align.RIGHT
        yLabels.forEach { (py, label) ->
            canvas.drawLine(left, py, right, py, gridPaint)
            canvas.drawText(label, left - 6f * density, py + 4f * density, textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(if (kilo) "кВт" else unit, 4f * density, top - 12f * density, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
        xLabels.forEachIndexed { i, (px, label) ->
            textPaint.textAlign = if (i == 0) Paint.Align.LEFT else if (i == xLabels.lastIndex) Paint.Align.RIGHT else Paint.Align.CENTER
            canvas.drawText(label, px, height - 6f * density, textPaint)
        }
        lines.forEachIndexed { i, line ->
            bandPaint.color = EnergyFlowView.alpha(line.color, 50)
            bandPaint.strokeWidth = 2f * density
            bands.getOrNull(i)?.let { if (it.isNotEmpty()) canvas.drawLines(it, bandPaint) }
            linePaint.color = line.color
            linePaint.strokeWidth = 2.2f * density
            paths.getOrNull(i)?.let { canvas.drawPath(it, linePaint) }
        }
        textPaint.textAlign = Paint.Align.LEFT
        if (isEmpty) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 15f * density
            canvas.drawText(note.ifBlank { "За этот период данных ещё нет" }, width / 2f, height / 2f, textPaint)
        } else if (cursor >= 0f) {
            canvas.drawLine(cursor, top, cursor, bottom, cursorPaint)
            textPaint.color = DuskTile.TEXT
            textPaint.textSize = 13f * density
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(cursorText, right, top - 12f * density, textPaint)
            textPaint.color = EnergyFlowView.SECONDARY
        } else {
            // Легенда: названия рядов их цветом.
            var lx = left + 40f * density
            textPaint.textSize = 13f * density
            lines.forEach { line ->
                textPaint.color = line.color
                canvas.drawText(line.title, lx, top - 12f * density, textPaint)
                lx += textPaint.measureText(line.title) + 16f * density
            }
            textPaint.color = EnergyFlowView.SECONDARY
        }
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onTouch?.invoke()
                setCursor(event.x)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    internal fun setCursor(px: Float) {
        if (isEmpty) return
        cursor = px.coerceIn(left, right)
        val ts = from + ((cursor - left) / (right - left) * (to - from)).toLong()
        val time = SimpleDateFormat(if (to - from <= 2 * EnergyStore.DAY_MS) "HH:mm" else "dd.MM HH:mm", Locale("ru")).format(Date(ts))
        val limit = (to - from) / 40
        cursorText = time + lines.mapNotNull { line ->
            line.points.minByOrNull { kotlin.math.abs(it.ts - ts) }?.takeIf { kotlin.math.abs(it.ts - ts) <= maxOf(limit, 120_000L) }
                ?.let { " · ${line.title} ${if (unit == "Вт") EnergyText.power(it.avg, signed = it.avg < 0) else EnergyText.number(it.avg, 1) + " " + unit}" }
        }.joinToString("").ifEmpty { " · нет данных" }
        invalidate()
    }
}
