package com.example.smarthomedashboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.withClip
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin

/**
 * Схема «Энергоцентра» (docs/energy-center.md): статус сети сверху, солнце и сеть слева, инвертор в центре, дом справа,
 * АКБ — длинная «батарейка» снизу. По проводам бегут светящиеся точки (скорость и густота — по мощности, 0–10 кВт),
 * на проводах переменного тока — синусоида. Всё рисуется на Canvas заранее созданными объектами; кадры идут только у
 * видимой схемы, с пределом частоты ([EnergyConfig.Fps]). Неподтверждённый поток не рисуется.
 *
 * Два слоя (замер на планшете 30.11.2026: одним слоем плитка занимала ≈ 17 % ядра при 30 кадрах/с): неподвижный — фон,
 * блоки, значки, подписи, АКБ — рисуется только при смене данных и держится готовой текстурой; подвижный — провода, точки,
 * волны, осадки и пульс отключения — перерисовывается в кадре анимации.
 */
internal class EnergyFlowView(context: Context) : FrameLayout(context), ModernHideAware, PanelMotion.Listener {
    enum class Detail { FULL, MEDIUM, MINI }
    enum class Zone { STATUS, PV, GRID, INVERTER, HOUSE, BATTERY }

    /** Подпись на схеме: положение считается при привязке данных, в кадре только рисуется. */
    class Label(val zone: Zone, val text: String, val x: Float, val baseline: Float, val size: Float, val color: Int,
                val align: Paint.Align, val bold: Boolean, val left: Float, val right: Float, val top: Float, val bottom: Float)

    private class Wire {
        val path = Path()
        val measure = PathMeasure()
        var length = 0f
        // Прямой участок для синусоиды (переменный ток).
        var sx = 0f; var sy = 0f; var ex = 0f; var ey = 0f
        var ac = false
        var color = 0
        // Движение точек: фаза вдоль провода, скорость со знаком, видимость 0..1.
        var phase = 0f
        var speed = 0f
        var level = 0f
        var wave = 0f
        var gap = 0f
        var targetActive = false
        var targetInward = true
        var watts = 0.0
        var wantWave = false
        var known = true
    }

    private inner class Layer(private val motion: Boolean) : View(context) {
        override fun onDraw(canvas: Canvas) = if (motion) drawMotion(canvas) else drawStill(canvas)
    }
    private val still = Layer(false).apply { setLayerType(LAYER_TYPE_HARDWARE, null) }
    private val moving = Layer(true)

    init {
        addView(still, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(moving, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** Перерисовать оба слоя (данные или размер изменились). */
    private fun redraw() { still.invalidate(); moving.invalidate() }

    private val density = resources.displayMetrics.density
    private var state: EnergyState? = null
    private var fps = EnergyConfig.Fps.AUTO
    private var weatherOn = true
    private var hintOn = true
    /** Рисовать ли на схеме пометку «ДЕМО». В раскрытой карточке она уже есть в заголовке — второй не нужно. */
    var demoMark = true

    var detail = Detail.FULL
        private set
    var tall = false
        private set

    // ---- Краски и фигуры: создаются один раз ----
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    // Без скруглённых концов: 95 коротких отрезков со скруглением графический процессор рисует как 95 отдельных фигур.
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val regular: Typeface = DuskTile.font(context, 400)
    private val bold: Typeface = DuskTile.font(context, 600)
    /** Тело «Сумерки» плитки; свет снизу — только при аварии и предупреждении сети или инвертора. */
    private val painter = DuskTile.Painter(resources.displayMetrics.density)

    /** false — схема внутри раскрытой карточки: своё тело — лёгкий внутренний блок, без свечения. */
    var framed = true
        set(value) { if (field != value) { field = value; invalidate() } }
    private val rect = RectF()
    private val tmp = RectF()
    private val path = Path()
    private val pos = FloatArray(2)
    private val wavePoints = FloatArray(4 * 96)
    private val wavePos = FloatArray(2)
    private val waveTan = FloatArray(2)

    private val rStatus = RectF()
    private val rPv = RectF()
    private val rGrid = RectF()
    private val rInv = RectF()
    private val rHouse = RectF()
    private val rBat = RectF()
    private val rBody = RectF()
    private val rInner = RectF()
    private val pvWire = Wire()
    private val gridWire = Wire()
    private val houseWire = Wire()
    private val batWire = Wire()
    private val bypassWire = Wire()
    private val wires = arrayOf(pvWire, gridWire, houseWire, batWire, bypassWire)
    private var unit = 1f

    internal val labels = ArrayList<Label>()

    // ---- Плавные величины ----
    private var socShown = -1f
    private var socTarget = -1f
    private var lightShown = 0f
    private var lightTarget = 0f
    private var clock = 0f
    private var pulse = 0f

    private var running = false
    private val frameHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val windowFrame = android.view.ViewTreeObserver.OnPreDrawListener { onWindowFrame(); true }
    private var lastFrameMs = 0L
    private var lastDrawMs = 0L
    private var hiddenBySource = false
    internal var coveredByBackdrop = false
        set(value) {
            if (field == value) return
            field = value
            updateAnimation()
        }
    private var windowShown = true
    /** Сколько кадров нарисовано анимацией (для проверок предела частоты и остановки). */
    internal var frames = 0
        private set
    /** Часы кадров (в проверках — подмена). */
    internal var uptime: () -> Long = { android.os.SystemClock.uptimeMillis() }
    internal fun wantsFramesNow() = wantsFrames()
    internal var ticks = 0

    fun configure(fps: EnergyConfig.Fps, weather: Boolean, hint: Boolean) {
        if (this.fps == fps && weatherOn == weather && hintOn == hint) return
        if (this.fps != fps) stopAnimation()
        this.fps = fps; weatherOn = weather; hintOn = hint
        relayout()
        redraw()
        updateAnimation()
    }

    fun bind(next: EnergyState) {
        if (next == state) return
        val first = state == null
        state = next
        target(pvWire, next.flows.pv, next.pv.power.shown)
        target(gridWire, next.flows.grid, next.grid.power.shown)
        target(houseWire, next.flows.house, next.house.power.shown)
        target(batWire, next.flows.battery, next.battery.power.shown)
        target(bypassWire, next.flows.bypass, true)
        gridWire.wantWave = next.flows.gridWave && !next.house.bypass
        houseWire.wantWave = next.flows.houseWave && !next.house.bypass
        bypassWire.wantWave = next.house.bypass && next.flows.gridWave
        gridWire.known = next.grid.ac != null
        houseWire.known = next.house.powered != null
        socTarget = next.battery.soc.takeIf { it.shown }?.value?.let { (it / 100.0).toFloat() } ?: -1f
        lightTarget = when {
            next.house.powered == false -> 0f
            next.house.light == EnergyState.Light.ON || next.house.light == EnergyState.Light.UNSET -> 1f
            next.house.light == EnergyState.Light.UNKNOWN -> 0.35f
            else -> 0f
        }
        if (first || !mayAnimate()) settle()
        contentDescription = describe(next)
        relayout()
        updateAnimation()
        redraw()
    }

    val boundState get() = state
    internal val animating get() = running

    private fun target(wire: Wire, flow: EnergyState.Flow, known: Boolean) {
        // Данные потеряны — движение убирается сразу, без «дотекания» ложного потока.
        if (!flow.active && !known) { wire.level = 0f; wire.speed = 0f }
        wire.targetActive = flow.active
        if (flow.active) { wire.targetInward = flow.inward; wire.watts = flow.watts }
    }

    /** Все плавные величины — сразу в конечное положение (первый показ, отключённые анимации, снимки для проверок). */
    fun settle() {
        socShown = socTarget
        lightShown = lightTarget
        wires.forEach { w ->
            w.level = if (w.targetActive) 1f else 0f
            w.wave = if (w.wantWave) 1f else 0f
            w.speed = if (w.targetActive) speedFor(w.watts) * (if (w.targetInward) 1f else -1f) else 0f
            w.gap = gapFor(w.watts)
        }
        redraw()
    }

    /** Сдвинуть время анимации вручную (проверки и снимки без реальных кадров). */
    internal fun step(seconds: Float) { advance(seconds); redraw() }

    internal fun wireActive(zone: Zone) = wireOf(zone).let { it.level > 0.01f && it.targetActive }
    internal fun wireInward(zone: Zone) = wireOf(zone).speed >= 0f
    internal fun wireSpeed(zone: Zone) = abs(wireOf(zone).speed)
    internal fun wireGap(zone: Zone) = wireOf(zone).gap
    /** Точка, к которой сейчас бегут точки провода (конец пути при движении вперёд, иначе начало). */
    internal fun wireHeading(zone: Zone): FloatArray = wireOf(zone).let { w ->
        FloatArray(2).also { w.measure.getPosTan(if (w.speed >= 0f) w.length else 0f, it, null) }
    }
    internal fun waveShown(zone: Zone) = wireOf(zone).wave > 0.01f
    internal val bypassShown get() = bypassWire.level > 0.01f || bypassWire.wave > 0.01f
    internal val socFill get() = socShown
    internal val windowLight get() = lightShown

    private fun wireOf(zone: Zone) = when (zone) {
        Zone.PV -> pvWire; Zone.GRID -> gridWire; Zone.HOUSE -> houseWire; Zone.BATTERY -> batWire; else -> bypassWire
    }

    /** Касание схемы обрабатывает её владелец (редактор, раскрытая карточка); для спецвозможностей — обычное нажатие. */
    override fun performClick(): Boolean = super.performClick()

    /** Узел схемы под точкой (координаты View): раскрытая карточка ведёт по касанию к его подробностям. */
    fun zoneAt(x: Float, y: Float): Zone? = when {
        rStatus.contains(x, y) -> Zone.STATUS
        rPv.contains(x, y) -> Zone.PV
        rGrid.contains(x, y) -> Zone.GRID
        rInv.contains(x, y) -> Zone.INVERTER
        rHouse.contains(x, y) -> Zone.HOUSE
        rBat.contains(x, y) -> Zone.BATTERY
        else -> null
    }

    internal fun zoneRect(zone: Zone): RectF = when (zone) {
        Zone.STATUS -> rStatus; Zone.PV -> rPv; Zone.GRID -> rGrid; Zone.INVERTER -> rInv; Zone.HOUSE -> rHouse; Zone.BATTERY -> rBat
    }

    // ---- Геометрия ----

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout()
    }

    private fun relayout() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val wDp = w / density
        val hDp = h / density
        tall = h > w * 1.05f
        detail = when {
            (if (tall) wDp >= 360 && hDp >= 520 else wDp >= 540 && hDp >= 300) -> Detail.FULL
            (if (tall) wDp >= 260 && hDp >= 380 else wDp >= 380 && hDp >= 215) -> Detail.MEDIUM
            else -> Detail.MINI
        }
        unit = min(w / 16f, h / 9f) * if (tall) 1.25f else 1f
        fun set(r: RectF, l: Float, t: Float, rr: Float, b: Float) = r.set(w * l, h * t, w * rr, h * b)
        when {
            // Узкая высокая мини-плитка: блоки строками на всю ширину — главные числа и статус целиком (EC-AUD-032).
            detail == Detail.MINI && tall -> {
                set(rStatus, 0.05f, 0.03f, 0.95f, 0.15f)
                set(rPv, 0.05f, 0.17f, 0.95f, 0.33f)
                set(rHouse, 0.05f, 0.35f, 0.95f, 0.51f)
                set(rGrid, 0.05f, 0.53f, 0.95f, 0.69f)
                set(rBat, 0.04f, 0.73f, 0.96f, 0.96f)
                rInv.setEmpty()
            }
            detail == Detail.MINI -> {
                set(rStatus, 0.04f, 0.05f, 0.96f, 0.30f)
                set(rPv, 0.04f, 0.34f, 0.34f, 0.62f)
                set(rHouse, 0.36f, 0.34f, 0.66f, 0.62f)
                set(rGrid, 0.68f, 0.34f, 0.96f, 0.62f)
                set(rBat, 0.04f, 0.67f, 0.96f, 0.95f)
                rInv.setEmpty()
            }
            tall -> {
                set(rStatus, 0.06f, 0.015f, 0.94f, 0.085f)
                set(rPv, 0.03f, 0.13f, 0.49f, 0.31f)
                set(rGrid, 0.51f, 0.13f, 0.97f, 0.31f)
                set(rInv, 0.36f, 0.365f, 0.64f, 0.525f)
                set(rHouse, 0.16f, 0.585f, 0.84f, 0.745f)
                set(rBat, 0.03f, 0.80f, 0.97f, 0.975f)
            }
            else -> {
                // Статус сети — в правом верхнем углу, по центру сверху — пометка «ДЕМО» (слово владельца 30.11).
                set(rStatus, 0.63f, 0.02f, 0.98f, 0.135f)
                set(rPv, 0.02f, 0.10f, 0.335f, 0.355f)
                set(rGrid, 0.02f, 0.375f, 0.335f, 0.63f)
                set(rInv, 0.43f, 0.245f, 0.57f, 0.55f)
                set(rHouse, 0.67f, 0.20f, 0.98f, 0.57f)
                set(rBat, 0.02f, 0.655f, 0.98f, 0.965f)
            }
        }
        // «Батарейка»: корпус и контакт справа.
        val nub = rBat.width() * 0.014f
        rBody.set(rBat.left, rBat.top, rBat.right - nub, rBat.bottom)
        val inset = rBody.height() * 0.07f
        rInner.set(rBody.left + inset, rBody.top + inset, rBody.right - inset, rBody.bottom - inset)
        buildWires(w, h)
        buildLabels()
    }

    private fun buildWires(w: Float, h: Float) {
        wires.forEach { it.path.reset(); it.length = 0f; it.ac = false }
        if (detail == Detail.MINI) return
        val c = unit * 0.45f
        if (tall) {
            val y = rInv.centerY() - rInv.height() * 0.2f
            pvWire.path.apply { moveTo(rPv.centerX(), rPv.bottom); lineTo(rPv.centerX(), y - c); quadTo(rPv.centerX(), y, rPv.centerX() + c, y); lineTo(rInv.left, y) }
            gridWire.path.apply { moveTo(rGrid.centerX(), rGrid.bottom); lineTo(rGrid.centerX(), y - c); quadTo(rGrid.centerX(), y, rGrid.centerX() - c, y); lineTo(rInv.right, y) }
            segment(gridWire, rGrid.centerX() - c, y, rInv.right, y)
            houseWire.path.apply { moveTo(rInv.centerX(), rInv.bottom); lineTo(rHouse.centerX(), rHouse.top) }
            segment(houseWire, rInv.centerX(), rInv.bottom, rHouse.centerX(), rHouse.top)
            val by = rInv.bottom - rInv.height() * 0.2f
            val bx = w * 0.085f
            // Провод АКБ идёт от батареи к инвертору: «к инвертору» (разряд) — вперёд по пути, как у солнца и сети.
            batWire.path.apply { moveTo(bx, rBat.top); lineTo(bx, by + c); quadTo(bx, by, bx + c, by); lineTo(rInv.left, by) }
            val px = w * 0.915f
            bypassWire.path.apply { moveTo(rGrid.right - c, rGrid.bottom); lineTo(px, rGrid.bottom + c); lineTo(px, rHouse.centerY() - c); quadTo(px, rHouse.centerY(), px - c, rHouse.centerY()); lineTo(rHouse.right, rHouse.centerY()) }
            segment(bypassWire, px, rGrid.bottom + c, px, rHouse.centerY() - c)
        } else {
            val gy = rGrid.centerY().coerceIn(rInv.top + c, rInv.bottom - c)
            val py = rInv.top + rInv.height() * 0.27f
            val mid = (rPv.right + rInv.left) / 2f
            pvWire.path.apply {
                moveTo(rPv.right, rPv.centerY()); lineTo(mid - c, rPv.centerY()); quadTo(mid, rPv.centerY(), mid, rPv.centerY() + c)
                lineTo(mid, py - c); quadTo(mid, py, mid + c, py); lineTo(rInv.left, py)
            }
            gridWire.path.apply { moveTo(rGrid.right, gy); lineTo(rInv.left, gy) }
            segment(gridWire, rGrid.right, gy, rInv.left, gy)
            val hy = rHouse.centerY().coerceIn(rInv.top + c, rInv.bottom - c)
            houseWire.path.apply { moveTo(rInv.right, hy); lineTo(rHouse.left, hy) }
            segment(houseWire, rInv.right, hy, rHouse.left, hy)
            val my = (rInv.bottom + rBat.top) / 2f
            // Спуск к батарее — правее блока «Внешняя сеть», чтобы провод не казался идущим от неё.
            val bx = w * 0.39f
            // От батареи к инвертору: «к инвертору» (разряд) — вперёд по пути, как у солнца и сети.
            batWire.path.apply {
                moveTo(bx, rBat.top); lineTo(bx, my + c * 0.6f); quadTo(bx, my, bx + c * 0.6f, my)
                lineTo(rInv.centerX() - c * 0.6f, my); quadTo(rInv.centerX(), my, rInv.centerX(), my - c * 0.6f); lineTo(rInv.centerX(), rInv.bottom)
            }
            // Ручной байпас: от провода сети под инвертором к проводу дома — мимо корпуса.
            val sx = rGrid.right + (rInv.left - rGrid.right) * 0.35f
            val exx = rInv.right + (rHouse.left - rInv.right) * 0.65f
            val under = rInv.bottom + (my - rInv.bottom) * 0.45f
            bypassWire.path.apply {
                moveTo(rGrid.right, gy); lineTo(sx - c, gy); quadTo(sx, gy, sx, gy + c); lineTo(sx, under - c); quadTo(sx, under, sx + c, under)
                lineTo(exx - c, under); quadTo(exx, under, exx, under - c); lineTo(exx, hy + c); quadTo(exx, hy, exx + c, hy); lineTo(rHouse.left, hy)
            }
            segment(bypassWire, sx + c, under, exx - c, under)
        }
        pvWire.color = SUN; gridWire.color = GRID; houseWire.color = HOME; batWire.color = BATTERY; bypassWire.color = GRID
        wires.forEach { wire ->
            wire.measure.setPath(wire.path, false)
            wire.length = wire.measure.length
            if (wire.gap <= 0f) wire.gap = gapFor(wire.watts)
        }
    }

    private fun segment(wire: Wire, x1: Float, y1: Float, x2: Float, y2: Float) {
        wire.sx = x1; wire.sy = y1; wire.ex = x2; wire.ey = y2; wire.ac = true
    }

    // ---- Подписи ----

    private fun textScale() = resources.configuration.fontScale.coerceIn(0.85f, 1.3f)

    /** Подпись, ужатая под [maxWidth]: размер уменьшается до 62 %, дальше текст обрезается с «…». */
    private fun put(zone: Zone, text: String, x: Float, baseline: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT,
                    bold: Boolean = false, maxWidth: Float = Float.MAX_VALUE, minScale: Float = 0.62f) {
        if (text.isEmpty() || size < MIN_TEXT_DP * density * 0.75f) return
        textPaint.typeface = if (bold) this.bold else regular
        var s = size
        textPaint.textSize = s
        var shown = text
        var width = textPaint.measureText(shown)
        if (width > maxWidth) {
            s = (size * maxWidth / width * 0.97f).coerceAtLeast(size * minScale)
            textPaint.textSize = s
            width = textPaint.measureText(shown)
            while (width > maxWidth && shown.length > 2) {
                shown = shown.dropLast(2) + "…"
                width = textPaint.measureText(shown)
            }
        }
        val left = when (align) { Paint.Align.LEFT -> x; Paint.Align.CENTER -> x - width / 2; else -> x - width }
        labels += Label(zone, shown, x, baseline, s, color, align, bold, left, left + width, baseline - s * 0.80f, baseline + s * 0.22f)
    }

    /**
     * Доля ширины блока под значок слева. В вытянутом блоке — [max]; в почти квадратном (раскрытая карточка) значок уже,
     * чтобы числу хватило места и оно не обрезалось.
     */
    private fun iconColumn(r: RectF, max: Float) = (max * (r.width() / r.height() / 1.9f).coerceAtMost(1f)).coerceAtLeast(max * 0.65f)
    private fun pvColumn() = iconColumn(rPv, 0.31f)
    private fun gridColumn() = iconColumn(rGrid, 0.28f)
    private fun houseColumn() = if (tall) 0.34f else iconColumn(rHouse, 0.30f)

    private fun gridIconSize() = min(rGrid.height() * 0.50f, rGrid.width() * (gridColumn() - 0.04f))
    /** Правый край вышки в блоке «Внешняя сеть» (для проверок). */
    internal fun gridIconRight() = rGrid.left + rGrid.width() * 0.06f + gridIconSize()

    /**
     * Строка-подсказка над инвертором: размером как подписи «Солнце», «Дом», в две строки (по « · » или по словам), чтобы
     * читалась с расстояния (слово владельца 30.11). Помещается между статусом сети и инвертором.
     */
    private fun hintLines(text: String, k: Float) {
        if (text.isBlank()) return
        val limit = (rHouse.left - rPv.right) * 0.92f
        val x = (rPv.right + rHouse.left) / 2f
        val room = rInv.top - rStatus.bottom
        var size = min(rPv.height() * 0.15f * k, room / 2.6f)
        textPaint.typeface = regular; textPaint.textSize = size
        val parts = text.split(" · ")
        val lines = when {
            parts.size >= 2 -> listOf(parts[0], parts.drop(1).joinToString(" · "))
            textPaint.measureText(text) <= limit -> listOf(text)
            else -> {
                val spaces = text.indices.filter { text[it] == ' ' }
                val cut = spaces.minByOrNull { abs(it - text.length / 2) }
                if (cut == null) listOf(text) else listOf(text.substring(0, cut), text.substring(cut + 1))
            }
        }.mapIndexed { i, line -> line.trim().let { if (i == 0 || parts.size >= 2) it.replaceFirstChar { c -> c.uppercase() } else it } }
        // Обе строки — одного размера: по более длинной.
        size = lines.minOf { fitted(it, size, limit, heavy = false) }
        val step = size * 1.2f
        var baseline = rStatus.bottom + (room - step * (lines.size - 1) - size) * 0.4f + size * 0.85f
        lines.forEach { put(Zone.STATUS, it, x, baseline, size, SECONDARY, Paint.Align.CENTER, false, limit); baseline += step }
    }

    /** Размер жирной подписи, при котором [text] помещается в [maxWidth] (не больше [size]). */
    private fun fitted(text: String, size: Float, maxWidth: Float, heavy: Boolean = true): Float {
        if (text.isEmpty()) return size
        textPaint.typeface = if (heavy) bold else regular; textPaint.textSize = size
        var s = size
        var width = textPaint.measureText(text)
        // Ширина растёт с размером не строго пропорционально (подгонка шрифта под пиксели) — проверяем результат.
        repeat(4) {
            if (width <= maxWidth) return s
            s *= maxWidth / width * 0.99f
            textPaint.textSize = s
            width = textPaint.measureText(text)
        }
        return s
    }

    private fun buildLabels() {
        labels.clear()
        val s = state ?: return
        if (width <= 0) return
        val k = textScale()
        val statusColor = statusColor(s)
        val full = detail == Detail.FULL
        // Статус сети — самый крупный и всегда текстом, не только цветом.
        run {
            val r = rStatus
            val iconW = r.height() * 0.9f
            // В мини-демонстрации справа — пометка «ДЕМО»: статус занимает место между значком и ней.
            val demoW = if (detail == Detail.MINI && s.demo) textPaint.apply { typeface = bold; textSize = r.height() * 0.22f }.measureText("ДЕМО") + r.height() * 0.35f else 0f
            val room = r.width() - iconW * 1.5f - demoW
            put(Zone.STATUS, s.grid.title, if (demoW > 0f) r.left + iconW * 1.2f + room / 2f else r.centerX() + iconW * 0.35f,
                r.centerY() + r.height() * 0.19f, r.height() * 0.50f, statusColor, Paint.Align.CENTER, true, room,
                minScale = if (detail == Detail.MINI) MINI_MIN_SCALE else 0.62f)
            if (detail != Detail.MINI && hintOn) {
                val line = when {
                    s.grid.status == EnergyState.GridStatus.FAULTY || s.grid.status == EnergyState.GridStatus.UNKNOWN -> s.grid.reason.ifBlank { s.hint }
                    s.grid.status == EnergyState.GridStatus.ABSENT && s.grid.outageText.isNotEmpty() && !tall -> s.hint.ifBlank { s.grid.outageText }
                    else -> s.hint
                }
                if (tall) put(Zone.STATUS, line, r.centerX(), r.bottom + r.height() * 0.48f, r.height() * 0.24f * k, SECONDARY, Paint.Align.CENTER, false, width * 0.92f)
                else hintLines(line, k)
            }
        }
        if (detail == Detail.MINI) { miniLabels(s); return }
        // Мощность у солнца, сети и дома — одного размера: как в блоке «Внешняя сеть» (слово владельца 30.11).
        // В книжной раскладке «Дом» ниже блока сети — тогда общий размер берётся по самому низкому блоку.
        val baseSize = minOf(rGrid.height(), rPv.height(), if (tall) rHouse.height() else rHouse.height() * 0.72f) * 0.36f
        // Длинное число («2,84 кВт») ужалось бы под свою ширину и стало мельче короткого («0 Вт») — поэтому все три
        // берут размер самого тесного, всегда одним размером.
        val gridText = if (s.grid.status == EnergyState.GridStatus.ABSENT) "нет" else power(s.grid.power, signed = (s.grid.power.number ?: 0.0) < 0)
        val pvX = rPv.left + rPv.width() * (0.035f + pvColumn() + 0.025f)
        val gridX = rGrid.left + rGrid.width() * (0.06f + gridColumn())
        val houseX = rHouse.left + rHouse.width() * (if (tall) 0.42f else 0.05f + houseColumn() + 0.03f)
        val valueSize = minOf(
            fitted(power(s.pv.power), baseSize, rPv.right - pvX - rPv.width() * 0.04f),
            fitted(gridText, baseSize, rGrid.right - gridX - rGrid.width() * 0.04f),
            fitted(power(s.house.power), baseSize, rHouse.right - houseX - rHouse.width() * 0.04f),
        ).coerceAtLeast(baseSize * 0.4f)

        // Солнце.
        run {
            val r = rPv
            val x = pvX
            val maxW = r.right - x - r.width() * 0.04f
            put(Zone.PV, "Солнце", x, r.top + r.height() * 0.27f, r.height() * 0.15f * k, SECONDARY, maxWidth = maxW)
            val partial = s.pv.power.quality == EnergyQuality.PARTIAL
            put(Zone.PV, power(s.pv.power), x, r.top + r.height() * 0.62f, valueSize, valueColor(s.pv.power, SUN), bold = true, maxWidth = maxW, minScale = 0.4f)
            if (full || partial) {
                val line = if (partial) "из ${s.pv.covered} входов из ${s.pv.total}" else channelLine(s.pv)
                put(Zone.PV, line, x, r.top + r.height() * 0.88f, r.height() * 0.17f * k.coerceAtMost(1.1f), TEXT, maxWidth = maxW)
            }
        }
        // Внешняя сеть.
        run {
            val r = rGrid
            val x = gridX
            val maxW = r.right - x - r.width() * 0.04f
            val tint = if (s.grid.status == EnergyState.GridStatus.ABSENT) RED else SECONDARY
            put(Zone.GRID, "Внешняя сеть", x, r.top + r.height() * 0.27f, r.height() * 0.15f * k, tint, maxWidth = maxW)
            val text = gridText
            put(Zone.GRID, text, x, r.top + r.height() * 0.62f, valueSize, if (s.grid.status == EnergyState.GridStatus.ABSENT) RED else valueColor(s.grid.power, statusColor),
                bold = true, maxWidth = maxW, minScale = 0.4f)
            val second = when {
                s.grid.status == EnergyState.GridStatus.ABSENT -> s.grid.outageText
                (s.grid.power.number ?: 0.0) < 0 && full -> "отдаём · ${s.grid.voltageLabel}"
                else -> s.grid.voltageLabel
            }
            if (full || s.grid.status == EnergyState.GridStatus.ABSENT) put(Zone.GRID, second, x, r.top + r.height() * 0.88f, r.height() * 0.18f * k.coerceAtMost(1.1f), TEXT, maxWidth = maxW)
        }
        // Дом.
        run {
            val r = rHouse
            val x = houseX
            val maxW = r.right - x - r.width() * 0.04f
            val top = if (tall) r.top else r.top + r.height() * 0.14f
            val hgt = if (tall) r.height() else r.height() * 0.72f
            put(Zone.HOUSE, "Дом", x, top + hgt * 0.27f, hgt * 0.15f * k, SECONDARY, maxWidth = maxW)
            // Мощность и напряжение дома — на ступень крупнее, чем у солнца и сети: места в блоке хватает (слово владельца 01.12).
            val houseSize = fitted(power(s.house.power), valueSize * 1.15f, maxW).coerceAtLeast(valueSize)
            put(Zone.HOUSE, power(s.house.power), x, top + hgt * 0.64f, houseSize, valueColor(s.house.power, HOME), bold = true, maxWidth = maxW, minScale = 0.4f)
            val second = when {
                s.house.powered == false -> "без питания"
                else -> EnergyText.volts(shown(s.house.voltage))
            }
            if (full || s.house.powered == false) put(Zone.HOUSE, second, x, top + hgt * 0.90f, hgt * 0.21f * k.coerceAtMost(1.1f), if (s.house.powered == false) RED else TEXT, maxWidth = maxW)
        }
        // Инвертор: название на корпусе, режим и (мелко) модель.
        run {
            val r = rInv
            put(Zone.INVERTER, s.inverter.name, r.centerX(), r.top + r.height() * 0.50f, r.width() * 0.155f * k, TEXT, Paint.Align.CENTER, true, r.width() * 0.86f)
            modeDotX = 0f
            if (s.inverter.mode.isNotEmpty()) {
                put(Zone.INVERTER, s.inverter.mode, r.centerX() + r.width() * 0.05f, r.top + r.height() * 0.70f,
                    r.width() * 0.115f * k, inverterColor(s), Paint.Align.CENTER, false, r.width() * 0.70f)
                modeDotX = (labels.lastOrNull()?.left ?: r.centerX()) - r.width() * 0.07f
            }
            if (full && s.inverter.model.isNotBlank() && !tall) put(Zone.INVERTER, s.inverter.model, r.centerX(), r.top + r.height() * 0.88f,
                r.width() * 0.095f * k, SECONDARY, Paint.Align.CENTER, false, r.width() * 0.86f)
        }
        // Частота — на проводе переменного тока, сразу у блока. В книжной раскладке — справа от спуска провода
        // (сеть: от блока «Внешняя сеть» вниз к инвертору; дом: от инвертора вниз к дому), как в широкой.
        if (full && tall) {
            // Крупно, как вторая строка блоков: частота должна читаться с 1,5–2 м.
            val size = unit * 0.34f * k
            val gy = (rGrid.bottom + rInv.centerY() - rInv.height() * 0.2f) / 2f
            if (s.grid.frequency.shown && s.grid.ac == true) put(Zone.GRID, EnergyText.hertz(s.grid.frequency.value),
                rGrid.centerX() + unit * 0.3f, gy + size * 0.35f, size, TEXT, maxWidth = width - rGrid.centerX() - unit * 0.4f)
            val hy = (rInv.bottom + rHouse.top) / 2f
            if (s.house.frequency.shown && s.house.powered == true) put(Zone.HOUSE, EnergyText.hertz(s.house.frequency.value),
                (rInv.centerX() + rHouse.centerX()) / 2f + unit * 0.35f, hy + size * 0.35f, size, TEXT)
        }
        if (full && !tall) {
            val size = unit * 0.24f * k
            if (s.grid.frequency.shown && s.grid.ac == true) put(Zone.GRID, EnergyText.hertz(s.grid.frequency.value), gridWire.sx + unit * 0.12f, gridWire.sy - unit * 0.26f, size, SECONDARY)
            if (s.house.frequency.shown && s.house.powered == true) put(Zone.HOUSE, EnergyText.hertz(s.house.frequency.value), houseWire.sx + unit * 0.12f, houseWire.sy - unit * 0.26f, size, SECONDARY)
        }
        batteryLabels(s, k, full)
        if (s.demo && demoMark) {
            if (tall) put(Zone.STATUS, "ДЕМО", width * 0.022f, height * 0.115f, unit * 0.42f, AMBER, bold = true)
            else put(Zone.STATUS, "ДЕМО", width * 0.5f, rStatus.centerY() + unit * 0.16f, unit * 0.46f, AMBER, Paint.Align.CENTER, true)
        }
    }

    private fun batteryLabels(s: EnergyState, k: Float, full: Boolean) {
        val r = rInner
        val h = r.height()
        val pad = r.width() * 0.025f
        val b = s.battery
        // Заряд — крупно (слово владельца 01.12: на пару размеров больше); столбец шире, середина начинается правее.
        val column = r.width() * (if (tall) 0.32f else 0.31f)
        put(Zone.BATTERY, b.label, r.left + pad, r.top + h * 0.24f, h * 0.15f * k, TEXT, maxWidth = column)
        val soc = b.soc.takeIf { it.shown }?.value
        put(Zone.BATTERY, if (soc == null) "—" else EnergyText.percent(soc), r.left + pad, r.top + h * 0.74f, h * 0.53f, if (soc == null) NEUTRAL else TEXT,
            bold = true, maxWidth = column, minScale = 0.4f)
        val cx = r.left + r.width() * (if (tall) 0.60f else 0.50f)
        val middle = r.width() * (if (tall) 0.34f else 0.28f)
        // Подписи «Заряд/Разряд» нет: направление видно по знаку мощности (слово владельца 01.12); мощность — крупнее.
        put(Zone.BATTERY, power(b.power, signed = true), cx, r.top + h * 0.56f, h * 0.42f, valueColor(b.power, TEXT), Paint.Align.CENTER, true, middle, 0.4f)
        // Напряжение и разбаланс ячеек — одной строкой, одним шрифтом (разбаланс — слово владельца 30.11: важно иметь на виду).
        if (full && !tall) voltsAndCells(b, cx, r.top + h * 0.78f, h * 0.16f * k.coerceAtMost(1.1f), r.width() * 0.30f, null)
        if (!tall) {
            val right = r.right - pad
            val wide = r.width() * 0.30f
            val e = b.estimate
            if (e.remainingKwh != null) {
                put(Zone.BATTERY, "≈ " + EnergyText.kwh(e.remainingKwh), right, r.top + h * 0.34f, h * 0.22f, TEXT, Paint.Align.RIGHT, true, wide)
                if (full && e.toReserveKwh != null) put(Zone.BATTERY, "всего · до резерва " + EnergyText.kwh(e.toReserveKwh), right, r.top + h * 0.53f, h * 0.125f * k,
                    SECONDARY, Paint.Align.RIGHT, false, wide)
            }
            put(Zone.BATTERY, e.etaText.takeIf { it != "—" }.orEmpty(), right, r.top + h * 0.78f, h * 0.17f * k, TEXT, Paint.Align.RIGHT, false, wide)
        } else {
            val eta = b.estimate.etaText.takeIf { it != "—" }
            if (full) voltsAndCells(b, cx, r.top + h * 0.78f, h * 0.15f * k.coerceAtMost(1.1f), r.width() * 0.56f, eta)
            else put(Zone.BATTERY, eta.orEmpty(), cx, r.top + h * 0.78f, h * 0.15f * k.coerceAtMost(1.1f), TEXT, Paint.Align.CENTER, false, r.width() * 0.56f)
        }
        // Резерв: подпись у маркера, в нижней полосе корпуса — ни с чем не пересекается.
        val marker = r.left + r.width() * (b.reservePct / 100.0).toFloat()
        val text = "Резерв ${EnergyText.number(b.reservePct, 0)}%"
        val size = h * 0.115f * k
        textPaint.typeface = regular; textPaint.textSize = size
        val width = textPaint.measureText(text)
        val left = marker + h * 0.05f + width <= r.right - pad
        put(Zone.BATTERY, text, if (left) marker + h * 0.05f else marker - h * 0.05f, r.bottom - h * 0.035f, size, SECONDARY,
            if (left) Paint.Align.LEFT else Paint.Align.RIGHT)
    }

    /**
     * «52,8 В · Δ 16 мВ[ · хвост]» по центру [cx]: общий размер под [maxWidth]; разбаланс выше порога оповещения — янтарный.
     * Нет напряжения или разбаланса — только то, что есть.
     */
    private fun voltsAndCells(b: EnergyState.Bat, cx: Float, baseline: Float, size: Float, maxWidth: Float, tail: String?) {
        val volts = shown(b.voltage)?.let { EnergyText.volts(it) }
        val delta = b.cellDeltaMv?.takeIf { it.isFinite() && it >= 0 }
        val cells = delta?.let { "Δ ${EnergyText.number(it, 0)} мВ" }
        val parts = listOfNotNull(volts?.let { it to TEXT }, cells?.let { it to if (delta >= b.cellLimitMv) AMBER else TEXT }, tail?.let { it to TEXT })
        if (parts.isEmpty()) {
            if (tail == null) put(Zone.BATTERY, EnergyText.volts(null), cx, baseline, size, TEXT, Paint.Align.CENTER, false, maxWidth)
            return
        }
        val dot = " · "
        val whole = parts.joinToString(dot) { it.first }
        if (size < MIN_TEXT_DP * density * 0.75f) return
        val s = fitted(whole, size, maxWidth, heavy = false)
        // Одна часть или не влезает и в 62 % — обычная подпись (с обрезкой «…»), одним цветом.
        if (parts.size == 1 || s < size * 0.62f) {
            put(Zone.BATTERY, whole, cx, baseline, size, parts.singleOrNull()?.second ?: TEXT, Paint.Align.CENTER, false, maxWidth); return
        }
        textPaint.typeface = regular; textPaint.textSize = s
        var x = cx - textPaint.measureText(whole) / 2f
        parts.forEachIndexed { i, (text, color) ->
            val piece = if (i < parts.lastIndex) text + dot else text
            put(Zone.BATTERY, piece, x, baseline, s, color)
            x += textPaint.apply { typeface = regular; textSize = s }.measureText(piece)
        }
    }

    private fun miniLabels(s: EnergyState) {
        // Числа в мини-плитке уменьшаются, а не обрезаются многоточием (EC-AUD-032).
        fun cell(zone: Zone, r: RectF, caption: String, value: String, color: Int) {
            put(zone, caption, r.centerX(), r.top + r.height() * 0.34f, r.height() * 0.24f, SECONDARY, Paint.Align.CENTER, false, r.width() * 0.92f)
            put(zone, value, r.centerX(), r.top + r.height() * 0.80f, r.height() * 0.36f, color, Paint.Align.CENTER, true, r.width() * 0.92f, MINI_MIN_SCALE)
        }
        cell(Zone.PV, rPv, "Солнце", power(s.pv.power), valueColor(s.pv.power, SUN))
        cell(Zone.HOUSE, rHouse, "Дом", power(s.house.power), valueColor(s.house.power, HOME))
        cell(Zone.GRID, rGrid, "Сеть", if (s.grid.status == EnergyState.GridStatus.ABSENT) "нет" else power(s.grid.power, signed = (s.grid.power.number ?: 0.0) < 0),
            if (s.grid.status == EnergyState.GridStatus.ABSENT) RED else valueColor(s.grid.power, statusColor(s)))
        val r = rInner
        val soc = s.battery.soc.takeIf { it.shown }?.value
        put(Zone.BATTERY, if (soc == null) "—" else EnergyText.percent(soc), r.left + r.width() * 0.04f, r.centerY() + r.height() * 0.22f, r.height() * 0.62f,
            if (soc == null) NEUTRAL else TEXT, bold = true, maxWidth = r.width() * 0.40f, minScale = MINI_MIN_SCALE)
        put(Zone.BATTERY, power(s.battery.power, signed = true), r.right - r.width() * 0.04f, r.centerY() + r.height() * 0.17f, r.height() * 0.46f,
            valueColor(s.battery.power, TEXT), Paint.Align.RIGHT, true, r.width() * 0.48f, MINI_MIN_SCALE)
        // «ДЕМО» — в правом верхнем углу поля статуса: слева значок сети, по центру статус (раньше пометка наезжала на значок).
        if (s.demo) put(Zone.STATUS, "ДЕМО", rStatus.right - rStatus.height() * 0.25f, rStatus.top + rStatus.height() * 0.30f, rStatus.height() * 0.22f,
            AMBER, Paint.Align.RIGHT, bold = true)
    }

    private fun channelLine(pv: EnergyState.Pv): String {
        val shownChannels = pv.channels.filter { it.voltage.shown }
        if (shownChannels.isEmpty()) return ""
        val first = shownChannels.take(2).joinToString(" · ") { "P${it.index} ${EnergyText.volts(it.voltage.value)}" }
        return if (shownChannels.size > 2) "$first · +${shownChannels.size - 2}" else first
    }

    private fun shown(m: EnergyMeasure) = m.takeIf { it.shown || it.quality == EnergyQuality.STALE }?.value
    private fun power(m: EnergyMeasure, signed: Boolean = false) = EnergyText.power(shown(m), signed)

    /** Устаревшее и ручное — серым: это не текущий факт. */
    private fun valueColor(m: EnergyMeasure, normal: Int) = when (m.quality) {
        EnergyQuality.VALID, EnergyQuality.ESTIMATED, EnergyQuality.PARTIAL -> normal
        else -> NEUTRAL
    }

    private fun statusColor(s: EnergyState) = when (s.grid.status) {
        EnergyState.GridStatus.PRESENT -> GRID
        EnergyState.GridStatus.ABSENT -> RED
        EnergyState.GridStatus.FAULTY -> if (s.grid.level == EnergyState.Level.CRIT) RED else AMBER
        EnergyState.GridStatus.UNKNOWN -> NEUTRAL
    }

    /** Свет плитки: только когда что-то не так с сетью или инвертором; заряд и потоки видны на самой схеме. */
    private fun glowOf(s: EnergyState) = when {
        s.inverter.fault != null || s.grid.status == EnergyState.GridStatus.ABSENT -> DuskTile.Glow.ALARM
        s.grid.status == EnergyState.GridStatus.FAULTY -> if (s.grid.level == EnergyState.Level.CRIT) DuskTile.Glow.ALARM else DuskTile.Glow.WARNING
        s.inverter.warning != null -> DuskTile.Glow.WARNING
        else -> DuskTile.Glow.NONE
    }

    private fun inverterColor(s: EnergyState) = when {
        s.inverter.fault != null -> RED
        s.inverter.online == false -> NEUTRAL
        s.inverter.warning != null -> AMBER
        else -> GRID
    }

    // ---- Отрисовка ----

    private fun drawStill(canvas: Canvas) {
        val s = state ?: return
        if (width <= 0 || rBat.isEmpty) return
        val corner = cornerRadius(width.toFloat(), height.toFloat(), resources.displayMetrics.density)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        if (framed) {
            painter.bodyColor = DuskTile.BODY
            painter.setGlow(glowOf(s))
        } else {
            painter.bodyColor = DuskTile.INNER
            painter.setGlow(DuskTile.Glow.NONE)
        }
        painter.draw(canvas, rect, corner)

        val statusColor = statusColor(s)
        val glow = 1f
        if (detail != Detail.MINI) for (i in wires.indices) drawWireLine(canvas, wires[i])

        glass(canvas, rStatus, statusColor, rStatus.height() / 2f, glow, strong = true)
        drawPylon(canvas, rStatus.left + rStatus.height() * 0.22f, rStatus.top + rStatus.height() * 0.18f, rStatus.height() * 0.64f, statusColor)

        if (detail == Detail.MINI) {
            glass(canvas, rPv, SUN, unit * 0.4f, 1f)
            glass(canvas, rHouse, HOME, unit * 0.4f, 1f)
            glass(canvas, rGrid, statusColor, unit * 0.4f, glow)
        } else {
            glass(canvas, rPv, SUN, unit * 0.42f, 1f)
            drawSky(canvas, s)
            glass(canvas, rGrid, statusColor, unit * 0.42f, glow)
            run {
                // Вышка — в своей колонке слева от текста (текст сразу за ней), в любой пропорции блока.
                val size = gridIconSize()
                drawPylon(canvas, rGrid.left + rGrid.width() * 0.06f, rGrid.centerY() - size / 2f, size, statusColor)
            }
            drawInverter(canvas, s)
            glass(canvas, rHouse, HOME, unit * 0.42f, 1f)
            drawHouse(canvas, s)
        }
        drawBattery(canvas, s)
        for (i in labels.indices) {
            val l = labels[i]
            textPaint.typeface = if (l.bold) bold else regular
            textPaint.textSize = l.size
            textPaint.color = l.color
            textPaint.textAlign = l.align
            canvas.drawText(l.text, l.x, l.baseline, textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
    }

    /** Подвижный слой: провода, точки, волны, осадки и спокойная пульсация сетевого блока при отключении. */
    private fun drawMotion(canvas: Canvas) {
        val s = state ?: return
        if (width <= 0 || rBat.isEmpty) return
        if (detail != Detail.MINI) {
            for (i in wires.indices) drawWire(canvas, wires[i])
            if (weatherOn && s.sky.known && (s.sky.weather == EnergyState.Weather.RAIN || s.sky.weather == EnergyState.Weather.SNOW || s.sky.weather == EnergyState.Weather.STORM)) drawPrecipitation(canvas, s)
        }
        if (s.grid.status == EnergyState.GridStatus.ABSENT) {
            // Сети нет: мягко «дышит» только сетевая зона и плашка статуса.
            strokePaint.color = alpha(RED, (150 * pulse).toInt())
            strokePaint.strokeWidth = (unit * 0.07f).coerceAtLeast(2f)
            canvas.drawRoundRect(rStatus, rStatus.height() / 2f, rStatus.height() / 2f, strokePaint)
            val radius = unit * (if (detail == Detail.MINI) 0.4f else 0.42f)
            canvas.drawRoundRect(rGrid, radius, radius, strokePaint)
        }
    }

    private fun drawPrecipitation(canvas: Canvas, s: EnergyState) {
        val r = rPv
        val box = min(r.height() * 0.84f, r.width() * pvColumn())
        val left = r.left + r.width() * 0.035f
        val top = r.centerY() - box / 2f
        val snow = s.sky.weather == EnergyState.Weather.SNOW
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = (box * 0.022f).coerceAtLeast(1f)
        iconPaint.color = if (snow) TEXT else Color.rgb(120, 190, 255)
        fillPaint.color = TEXT
        for (i in 0 until 5) {
            val fall = ((clock * (if (snow) 0.25f else 0.9f) + i * 0.21f) % 1f)
            val x = left + box * (0.26f + i * 0.12f)
            val y = top + box * (0.40f + 0.16f * fall)
            if (snow) canvas.drawCircle(x + sin(clock + i) * box * 0.01f, y, box * 0.018f, fillPaint)
            else canvas.drawLine(x, y, x - box * 0.02f, y + box * 0.05f, iconPaint)
        }
    }

    /** Матовое стекло: полупрозрачная заливка, тонкий светлый край и мягкий цветной ореол (без размытия — слоями). */
    private fun glass(canvas: Canvas, r: RectF, tint: Int, radius: Float, glow: Float, strong: Boolean = false) {
        // «Сумерки»: спокойный внутренний блок — светлая дымка, лёгкий отсвет своего цвета и тонкая рамка.
        glassPaint.color = if (strong) 0x14FFFFFF else 0x0DFFFFFF
        canvas.drawRoundRect(r, radius, radius, glassPaint)
        glassPaint.color = alpha(tint, if (strong) 16 else 10)
        canvas.drawRoundRect(r, radius, radius, glassPaint)
        strokePaint.strokeWidth = (unit * 0.022f).coerceAtLeast(1f)
        strokePaint.color = alpha(tint, (80 * glow).toInt().coerceIn(30, 255))
        canvas.drawRoundRect(r, radius, radius, strokePaint)
    }

    /**
     * Сама линия провода — в неподвижном слое: кривая со скруглениями дорога в отрисовке, а меняется она только когда поток
     * или напряжение появляются и пропадают (замер на планшете: линии и волны в каждом кадре — основная нагрузка плитки).
     */
    private fun drawWireLine(canvas: Canvas, wire: Wire) {
        if (wire.length <= 0f) return
        if (wire === bypassWire && wire.level <= 0.01f && wire.wave <= 0.01f) return
        wirePaint.strokeWidth = (unit * 0.035f).coerceAtLeast(1.2f)
        val lit = wire.level.coerceAtLeast(wire.wave)
        wirePaint.color = if (lit > 0.01f) alpha(wire.color, (60 + 70 * lit).toInt()) else Color.argb(if (wire.known) 44 else 26, 255, 255, 255)
        canvas.drawPath(wire.path, wirePaint)
    }

    private fun drawWire(canvas: Canvas, wire: Wire) {
        if (wire.length <= 0f) return
        if (wire.ac && wire.wave > 0.01f) drawWave(canvas, wire)
        if (wire.level <= 0.01f || wire.gap <= 0f) return
        // Точки с коротким хвостом: направление — по знаку переноса энергии.
        val forward = wire.speed >= 0f
        val r = unit * 0.062f
        var d = ((wire.phase % wire.gap) + wire.gap) % wire.gap
        val edge = wire.gap * 0.5f
        while (d < wire.length) {
            val fade = (min(d, wire.length - d) / edge).coerceIn(0f, 1f) * wire.level
            if (fade > 0.02f) {
                for (t in 3 downTo 0) {
                    val back = d - (if (forward) 1 else -1) * t * r * 1.5f
                    if (back < 0f || back > wire.length) continue
                    wire.measure.getPosTan(back, pos, null)
                    if (t == 0) {
                        dotPaint.color = alpha(wire.color, (70 * fade).toInt())
                        canvas.drawCircle(pos[0], pos[1], r * 2.3f, dotPaint)
                        dotPaint.color = alpha(TEXT, (235 * fade).toInt())
                        canvas.drawCircle(pos[0], pos[1], r, dotPaint)
                    } else {
                        dotPaint.color = alpha(wire.color, (150 * fade / (t + 0.4f)).toInt())
                        canvas.drawCircle(pos[0], pos[1], r * (1f - t * 0.2f), dotPaint)
                    }
                }
            }
            d += wire.gap
        }
    }

    /**
     * Синусоида вдоль всего провода переменного тока — от блока до блока, с поворотами (в книжной раскладке провод
     * сети спускается от блока и поворачивает к инвертору: раньше волна шла только по короткому горизонтальному
     * отрезку и обрывалась). Стилизованная (несколько периодов, спокойная), а не настоящие 50 Гц.
     */
    private fun drawWave(canvas: Canvas, wire: Wire) {
        val length = wire.length
        if (length < unit * 0.6f) return
        val amplitude = unit * 0.13f * wire.wave
        val periods = (length / (unit * 0.62f)).coerceIn(2f, 12f)
        val n = 95
        var px = 0f; var py = 0f
        var count = 0
        for (i in 0..n) {
            val t = i / n.toFloat()
            wire.measure.getPosTan(length * t, wavePos, waveTan)
            // На концах волна гаснет к нулю — провод входит в блок ровно.
            val envelope = sin(PI * t).toFloat().let { if (it > 0.25f) 1f else it / 0.25f }
            val offset = amplitude * envelope * sin(2 * PI * (periods * t - clock * 0.55f)).toFloat()
            val x = wavePos[0] - waveTan[1] * offset
            val y = wavePos[1] + waveTan[0] * offset
            if (i > 0) { wavePoints[count++] = px; wavePoints[count++] = py; wavePoints[count++] = x; wavePoints[count++] = y }
            px = x; py = y
        }
        wavePaint.strokeWidth = (unit * 0.028f).coerceAtLeast(1f)
        wavePaint.color = alpha(TEXT, (200 * wire.wave).toInt())
        canvas.drawLines(wavePoints, 0, count, wavePaint)
    }

    private fun drawPylon(canvas: Canvas, x: Float, y: Float, size: Float, color: Int) {
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = (size * 0.06f).coerceAtLeast(1.2f)
        iconPaint.color = color
        val cx = x + size * 0.5f
        val w = size * 0.5f
        canvas.drawLine(cx, y, cx - w * 0.42f, y + size, iconPaint)
        canvas.drawLine(cx, y, cx + w * 0.42f, y + size, iconPaint)
        canvas.drawLine(cx - w, y + size * 0.22f, cx + w, y + size * 0.22f, iconPaint)
        canvas.drawLine(cx - w * 0.72f, y + size * 0.44f, cx + w * 0.72f, y + size * 0.44f, iconPaint)
        canvas.drawLine(cx - w * 0.2f, y + size * 0.44f, cx + w * 0.3f, y + size * 0.72f, iconPaint)
        canvas.drawLine(cx + w * 0.2f, y + size * 0.44f, cx - w * 0.3f, y + size * 0.72f, iconPaint)
        canvas.drawLine(cx - w, y + size * 0.22f, cx - w, y + size * 0.32f, iconPaint)
        canvas.drawLine(cx + w, y + size * 0.22f, cx + w, y + size * 0.32f, iconPaint)
    }

    /** Небо и панели в левой части блока «Солнце»: только здесь, чисел не перекрывает. */
    private fun drawSky(canvas: Canvas, s: EnergyState) {
        val r = rPv
        val box = min(r.height() * 0.84f, r.width() * pvColumn())
        val left = r.left + r.width() * 0.035f
        val top = r.centerY() - box / 2f
        canvas.withClip(left, top, left + box, top + box) { drawSkyInside(this, s, left, top, box) }
    }

    private fun drawSkyInside(canvas: Canvas, s: EnergyState, left: Float, top: Float, box: Float) {
        val r = rPv
        val sky = s.sky
        val night = sky.daylight == EnergyState.Daylight.NIGHT
        val low = sky.daylight == EnergyState.Daylight.DAWN || sky.daylight == EnergyState.Daylight.DUSK
        val sunX = left + box * 0.36f
        val sunY = if (low) top + box * 0.56f else top + box * 0.30f
        val showBody = weatherOn && sky.known && sky.weather != EnergyState.Weather.CLOUDY && sky.weather != EnergyState.Weather.RAIN &&
            sky.weather != EnergyState.Weather.SNOW && sky.weather != EnergyState.Weather.STORM && sky.weather != EnergyState.Weather.FOG
        if (showBody && night) {
            fillPaint.color = Color.rgb(226, 232, 245)
            canvas.drawCircle(sunX, sunY, box * 0.15f, fillPaint)
            fillPaint.color = Color.rgb(16, 28, 44)
            canvas.drawCircle(sunX + box * 0.07f, sunY - box * 0.04f, box * 0.13f, fillPaint)
            fillPaint.color = alpha(TEXT, 200)
            canvas.drawCircle(left + box * 0.70f, top + box * 0.16f, box * 0.018f, fillPaint)
            canvas.drawCircle(left + box * 0.86f, top + box * 0.34f, box * 0.014f, fillPaint)
            canvas.drawCircle(left + box * 0.14f, top + box * 0.12f, box * 0.014f, fillPaint)
        } else if (showBody && sky.daylight != EnergyState.Daylight.UNKNOWN || showBody && sky.weather == EnergyState.Weather.CLEAR) {
            val tint = if (low) Color.rgb(255, 150, 80) else SUN
            fillPaint.color = alpha(tint, 60)
            canvas.drawCircle(sunX, sunY, box * 0.22f, fillPaint)
            fillPaint.color = tint
            canvas.drawCircle(sunX, sunY, box * 0.13f, fillPaint)
            iconPaint.style = Paint.Style.STROKE
            iconPaint.strokeWidth = (box * 0.028f).coerceAtLeast(1f)
            iconPaint.color = alpha(tint, 200)
            for (i in 0 until 8) {
                val a = (i * PI / 4).toFloat()
                canvas.drawLine(sunX + cos(a) * box * 0.19f, sunY + sin(a) * box * 0.19f, sunX + cos(a) * box * 0.26f, sunY + sin(a) * box * 0.26f, iconPaint)
            }
        }
        if (weatherOn && sky.known) {
            val drift = 0f
            when (sky.weather) {
                EnergyState.Weather.PARTLY -> cloud(canvas, left + box * 0.58f + drift, top + box * 0.36f, box * 0.20f, 235)
                EnergyState.Weather.CLOUDY, EnergyState.Weather.FOG -> {
                    cloud(canvas, left + box * 0.34f - drift, top + box * 0.24f, box * 0.20f, 200)
                    cloud(canvas, left + box * 0.62f + drift, top + box * 0.36f, box * 0.24f, 235)
                }
                EnergyState.Weather.RAIN, EnergyState.Weather.SNOW, EnergyState.Weather.STORM -> {
                    cloud(canvas, left + box * 0.50f + drift * 0.5f, top + box * 0.26f, box * 0.27f, 215)
                    // Капли и снежинки падают в подвижном слое ([drawPrecipitation]).
                    if (sky.weather == EnergyState.Weather.STORM) {
                        // Молния — ровным светом, без вспышек.
                        iconPaint.color = SUN
                        iconPaint.strokeWidth = (box * 0.035f).coerceAtLeast(1.2f)
                        path.reset()
                        path.moveTo(left + box * 0.56f, top + box * 0.34f); path.lineTo(left + box * 0.48f, top + box * 0.46f)
                        path.lineTo(left + box * 0.56f, top + box * 0.46f); path.lineTo(left + box * 0.50f, top + box * 0.57f)
                        canvas.drawPath(path, iconPaint)
                    }
                }
                else -> Unit
            }
        }
        // Солнечная панель: наклонный прямоугольник с ячейками.
        val pw = box * 0.80f
        val ph = box * 0.34f
        val px = left + box * 0.10f
        val py = top + box * 0.60f
        val skew = box * 0.10f
        path.reset()
        path.moveTo(px + skew, py); path.lineTo(px + pw, py); path.lineTo(px + pw - skew, py + ph); path.lineTo(px, py + ph); path.close()
        fillPaint.color = 0xFF22385A.toInt()
        canvas.drawPath(path, fillPaint)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = (box * 0.018f).coerceAtLeast(1f)
        iconPaint.color = 0xFF8FB2D6.toInt()
        canvas.drawPath(path, iconPaint)
        for (i in 1..3) {
            val t = i / 4f
            canvas.drawLine(px + skew + (pw - skew) * t, py, px + (pw - skew) * t, py + ph, iconPaint)
        }
        canvas.drawLine(px + skew * 0.5f, py + ph * 0.5f, px + pw - skew * 0.5f, py + ph * 0.5f, iconPaint)
    }

    private fun cloud(canvas: Canvas, cx: Float, cy: Float, size: Float, shade: Int) {
        fillPaint.color = Color.argb(240, shade, shade, (shade + 12).coerceAtMost(255))
        canvas.drawCircle(cx - size * 0.45f, cy + size * 0.12f, size * 0.36f, fillPaint)
        canvas.drawCircle(cx, cy - size * 0.10f, size * 0.48f, fillPaint)
        canvas.drawCircle(cx + size * 0.50f, cy + size * 0.10f, size * 0.38f, fillPaint)
        tmp.set(cx - size * 0.80f, cy + size * 0.10f, cx + size * 0.88f, cy + size * 0.48f)
        canvas.drawRoundRect(tmp, size * 0.2f, size * 0.2f, fillPaint)
        tmp.set(rPv.left, rPv.top, rPv.right, rPv.bottom)
    }

    /** Инвертор: компактный объёмный корпус с решёткой, окошком и огоньком режима. */
    private fun drawInverter(canvas: Canvas, s: EnergyState) {
        val r = rInv
        val radius = r.width() * 0.14f
        val color = inverterColor(s)
        rect.set(r.left + r.width() * 0.05f, r.top + r.height() * 0.04f, r.right + r.width() * 0.05f, r.bottom + r.height() * 0.04f)
        fillPaint.color = Color.argb(90, 0, 0, 0)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        fillPaint.shader = LinearGradientCache.get(r.left, r.top, r.right, r.bottom, BODY_LIGHT, BODY_DARK)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        fillPaint.shader = null
        strokePaint.strokeWidth = (unit * 0.03f).coerceAtLeast(1f)
        strokePaint.color = alpha(color, 170)
        canvas.drawRoundRect(r, radius, radius, strokePaint)
        // Окошко и решётка.
        tmp.set(r.left + r.width() * 0.18f, r.top + r.height() * 0.10f, r.right - r.width() * 0.18f, r.top + r.height() * 0.30f)
        fillPaint.color = Color.rgb(10, 22, 34)
        canvas.drawRoundRect(tmp, radius * 0.3f, radius * 0.3f, fillPaint)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = (unit * 0.022f).coerceAtLeast(1f)
        iconPaint.color = alpha(color, 220)
        val wy = tmp.centerY()
        path.reset()
        path.moveTo(tmp.left + tmp.width() * 0.12f, wy)
        path.cubicTo(tmp.left + tmp.width() * 0.30f, wy - tmp.height() * 0.75f, tmp.left + tmp.width() * 0.42f, wy - tmp.height() * 0.75f, tmp.centerX(), wy)
        path.cubicTo(tmp.left + tmp.width() * 0.58f, wy + tmp.height() * 0.75f, tmp.left + tmp.width() * 0.70f, wy + tmp.height() * 0.75f, tmp.right - tmp.width() * 0.12f, wy)
        canvas.drawPath(path, iconPaint)
        iconPaint.color = Color.argb(70, 255, 255, 255)
        for (i in 0 until 3) {
            val y = r.top + r.height() * (0.80f + i * 0.045f)
            if (s.inverter.model.isBlank() || detail != Detail.FULL || tall) canvas.drawLine(r.left + r.width() * 0.28f, y, r.right - r.width() * 0.28f, y, iconPaint)
        }
        if (s.inverter.mode.isNotEmpty() && modeDotX > 0f) {
            fillPaint.color = color
            canvas.drawCircle(modeDotX, r.top + r.height() * 0.685f, r.width() * 0.032f, fillPaint)
        }
    }

    /** Дом: обобщённая миниатюра; окно — отдельный слой, его свет меняется плавно. */
    private fun drawHouse(canvas: Canvas, s: EnergyState) {
        val r = rHouse
        val box = if (tall) min(r.height() * 0.86f, r.width() * houseColumn()) else min(r.height() * 0.74f, r.width() * houseColumn())
        val left = r.left + r.width() * 0.05f
        val top = r.centerY() - box * 0.50f
        val dark = s.house.powered == false
        val wall = if (dark) Color.rgb(52, 60, 72) else Color.rgb(214, 224, 236)
        val roof = if (dark) Color.rgb(70, 78, 92) else Color.rgb(108, 196, 245)
        // Крыша.
        path.reset()
        path.moveTo(left + box * 0.02f, top + box * 0.46f); path.lineTo(left + box * 0.50f, top + box * 0.06f); path.lineTo(left + box * 0.98f, top + box * 0.46f); path.close()
        fillPaint.color = roof
        canvas.drawPath(path, fillPaint)
        // Стены.
        tmp.set(left + box * 0.14f, top + box * 0.44f, left + box * 0.86f, top + box * 0.94f)
        fillPaint.color = wall
        canvas.drawRoundRect(tmp, box * 0.03f, box * 0.03f, fillPaint)
        // Дверь.
        tmp.set(left + box * 0.60f, top + box * 0.64f, left + box * 0.76f, top + box * 0.94f)
        fillPaint.color = if (dark) Color.rgb(40, 46, 56) else Color.rgb(120, 136, 156)
        canvas.drawRoundRect(tmp, box * 0.02f, box * 0.02f, fillPaint)
        // Окно: тёмное стекло, поверх — свет.
        tmp.set(left + box * 0.24f, top + box * 0.56f, left + box * 0.48f, top + box * 0.80f)
        fillPaint.color = Color.rgb(28, 40, 58)
        canvas.drawRoundRect(tmp, box * 0.02f, box * 0.02f, fillPaint)
        if (lightShown > 0.01f) {
            fillPaint.color = alpha(WINDOW, (255 * lightShown).toInt())
            canvas.drawRoundRect(tmp, box * 0.02f, box * 0.02f, fillPaint)
            rect.set(tmp.left - box * 0.05f, tmp.top - box * 0.05f, tmp.right + box * 0.05f, tmp.bottom + box * 0.05f)
            fillPaint.color = alpha(WINDOW, (46 * lightShown).toInt())
            canvas.drawRoundRect(rect, box * 0.05f, box * 0.05f, fillPaint)
        }
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = (box * 0.018f).coerceAtLeast(1f)
        iconPaint.color = wall
        canvas.drawLine(tmp.centerX(), tmp.top, tmp.centerX(), tmp.bottom, iconPaint)
        canvas.drawLine(tmp.left, tmp.centerY(), tmp.right, tmp.centerY(), iconPaint)
    }

    /** АКБ — длинная «батарейка»: корпус с контактом справа, заливка по заряду и маркер резерва на той же шкале. */
    private fun drawBattery(canvas: Canvas, s: EnergyState) {
        val radius = rBody.height() * 0.22f
        val soc = socShown
        val known = soc >= 0f
        val level = when {
            !known -> NEUTRAL
            soc * 100 <= s.battery.reservePct * 0.34 -> RED
            soc * 100 <= s.battery.reservePct -> AMBER
            else -> BATTERY
        }
        // Контакт.
        val nubH = rBody.height() * 0.42f
        rect.set(rBody.right - 1f, rBody.centerY() - nubH / 2, rBat.right, rBody.centerY() + nubH / 2)
        fillPaint.color = Color.rgb(120, 136, 156)
        canvas.drawRoundRect(rect, rect.width() * 0.4f, rect.width() * 0.4f, fillPaint)
        glass(canvas, rBody, level, radius, 1f, strong = true)
        if (known && soc > 0.002f) {
            val inner = radius * 0.72f
            fillPaint.shader = LinearGradientCache.get(rInner.left, rInner.top, rInner.left, rInner.bottom, alpha(level, 115), alpha(level, 50))
            canvas.withClip(rInner.left, rInner.top, rInner.left + rInner.width() * soc.coerceIn(0f, 1f), rInner.bottom) { drawRoundRect(rInner, inner, inner, fillPaint) }
            fillPaint.shader = null
            // Передний край заряда — светлая черта.
            val edge = rInner.left + rInner.width() * soc.coerceIn(0f, 1f)
            strokePaint.strokeWidth = (unit * 0.03f).coerceAtLeast(1f)
            strokePaint.color = alpha(level, 230)
            if (soc < 0.995f) canvas.drawLine(edge, rInner.top + inner * 0.4f, edge, rInner.bottom - inner * 0.4f, strokePaint)
        }
        // Маркер резерва: пунктир на той же шкале 0–100.
        val marker = rInner.left + rInner.width() * (s.battery.reservePct / 100.0).toFloat()
        dashPaint.strokeWidth = (unit * 0.026f).coerceAtLeast(1f)
        dashPaint.color = Color.argb(220, 255, 255, 255)
        dashPaint.pathEffect = dash ?: DashPathEffect(floatArrayOf(unit * 0.12f, unit * 0.09f), 0f).also { dash = it; dashUnit = unit }
        if (dashUnit != unit) { dash = DashPathEffect(floatArrayOf(unit * 0.12f, unit * 0.09f), 0f); dashUnit = unit; dashPaint.pathEffect = dash }
        canvas.drawLine(marker, rInner.top, marker, rInner.bottom, dashPaint)
    }
    private var dash: DashPathEffect? = null
    private var dashUnit = 0f
    private var modeDotX = 0f

    // ---- Анимация ----

    /** Скорость точек, px/с: 100 Вт — медленно, 10 кВт — предел картинки (число мощности при этом не ограничено). */
    private fun speedFor(watts: Double): Float = unit * (0.9f + 5.6f * load(watts))
    private fun gapFor(watts: Double): Float = unit * (2.3f - 1.6f * load(watts))

    private fun mayAnimate() = isAttachedToWindow && isShown && windowShown && !hiddenBySource && !coveredByBackdrop && !PanelMotion.dimmed && frameLimit() > 0 &&
        (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled())

    /**
     * Предел кадров в секунду сейчас. «Авто»: не больше 30, при разговоре по домофону и в облегчённом режиме — 15, при
     * перегреве планшета — 0 (картинка замирает, данные обновляются). Перегрев сильнее выбора владельца.
     */
    internal fun frameLimit(): Int = when (fps) {
        EnergyConfig.Fps.OFF -> 0
        EnergyConfig.Fps.AUTO -> when {
            LightMode.hot -> 0
            LightMode.active || PanelBusy.talking -> 15
            else -> 30
        }
        else -> if (LightMode.hot) 0 else fps.limit
    }

    // В «Авто» у движения собственная сетка времени. Видеокадры могут поступать неравномерно.
    // 30 кадров/с соответствуют каждому второму импульсу 60 Гц или каждому третьему 90 Гц.
    private val cadence = AnimationCadence()
    private val autoFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || fps != EnergyConfig.Fps.AUTO) return
            val limit = frameLimit()
            if (limit == 0) { updateAnimation(); return }
            if (cadence.due(frameTimeNanos, limit)) frame(frameTimeNanos / 1_000_000L)
            if (running) android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun wantsFrames(): Boolean {
        val s = state ?: return false
        if (detail == Detail.MINI) return abs(socShown - socTarget) > 0.002f
        if (wires.any { it.targetActive || it.level > 0.01f || it.wantWave || it.wave > 0.01f }) return true
        if (s.grid.status == EnergyState.GridStatus.ABSENT) return true
        if (abs(socShown - socTarget) > 0.002f || abs(lightShown - lightTarget) > 0.01f) return true
        return weatherOn && s.sky.known && (s.sky.weather == EnergyState.Weather.RAIN || s.sky.weather == EnergyState.Weather.SNOW || s.sky.weather == EnergyState.Weather.STORM)
    }

    private fun updateAnimation() {
        frameHandler.removeCallbacks(heatRecheck)
        val run = mayAnimate() && wantsFrames()
        // Перегрев снимается без события для плитки: пока он есть, плитка изредка проверяет сама, иначе осталась бы
        // неподвижной до следующей смены данных.
        if (!run && LightMode.hot && fps != EnergyConfig.Fps.OFF && isAttachedToWindow) frameHandler.postDelayed(heatRecheck, HEAT_RECHECK_MS)
        if (!mayAnimate() && state != null) settleQuietly()
        if (run == running) return
        if (!run) { stopAnimation(); return }
        running = true
        lastFrameMs = 0L
        if (fps == EnergyConfig.Fps.AUTO) {
            cadence.reset()
            android.view.Choreographer.getInstance().postFrameCallback(autoFrame)
        } else frameHandler.postDelayed(ownFrame, 1_000L / frameLimit())
    }

    private fun settleQuietly() {
        socShown = socTarget; lightShown = lightTarget
        wires.forEach { w -> w.level = if (w.targetActive) 1f else 0f; w.wave = if (w.wantWave) 1f else 0f }
    }

    private val heatRecheck = Runnable { updateAnimation() }

    /** Свой кадр: если окно давно не рисовалось (или частота выбрана вручную). */
    private val ownFrame = object : Runnable {
        override fun run() {
            if (!running) return
            ticks++
            val limit = frameLimit()
            if (limit == 0) { updateAnimation(); return }
            val own = 1_000L / limit
            if (uptime() - lastDrawMs >= own - 2) frame()
            if (running) frameHandler.postDelayed(this, own)
        }
    }

    /** Окно всё равно рисует кадр (видео, другая плитка): плитка двигается вместе с ним, не чаще своего предела. */
    private fun onWindowFrame() {
        if (!running || fps == EnergyConfig.Fps.AUTO) return
        val limit = frameLimit()
        if (limit <= 0) return
        if (uptime() - lastDrawMs >= 1_000L / limit - 2) frame()
    }

    private fun frame(now: Long = uptime()) {
        if (lastFrameMs == 0L) lastFrameMs = now
        val dt = ((now - lastFrameMs).coerceIn(0L, 200L)) / 1000f
        lastFrameMs = now
        lastDrawMs = now
        // Заливка АКБ, свет в окне и появление потока — на эти доли секунды обновляется и неподвижный слой.
        var lit = 0f
        for (i in wires.indices) lit += wires[i].level + wires[i].wave
        val settling = abs(socShown - socTarget) > 0.002f || abs(lightShown - lightTarget) > 0.01f
        advance(dt)
        var litNow = 0f
        for (i in wires.indices) litNow += wires[i].level + wires[i].wave
        frames++
        moving.invalidate()
        if (settling || abs(litNow - lit) > 0.0005f) still.invalidate()
        if (!wantsFrames()) updateAnimation()
    }

    private fun advance(dt: Float) {
        clock += dt
        if (clock > 10_000f) clock -= 10_000f
        pulse = (0.5f + 0.5f * sin(clock * 2.6f))
        wires.forEach { w ->
            val targetSpeed = if (w.targetActive) speedFor(w.watts) * (if (w.targetInward) 1f else -1f) else 0f
            // Смена направления: замедление → остановка → разгон в другую сторону.
            val accel = unit * 14f * dt
            w.speed = if (abs(targetSpeed - w.speed) <= accel) targetSpeed else w.speed + accel * (if (targetSpeed > w.speed) 1f else -1f)
            val reversing = w.targetActive && w.speed != 0f && (w.speed > 0) != w.targetInward
            val wantLevel = if (w.targetActive && !reversing) 1f else if (reversing) 0.35f else 0f
            w.level += (wantLevel - w.level).coerceIn(-dt * 4f, dt * 4f)
            w.wave += ((if (w.wantWave) 1f else 0f) - w.wave).coerceIn(-dt * 3f, dt * 3f)
            val gap = gapFor(w.watts)
            w.gap = if (w.gap <= 0f) gap else w.gap + (gap - w.gap).coerceIn(-unit * dt, unit * dt)
            w.phase += w.speed * dt
            if (abs(w.phase) > 1e6f) w.phase %= w.gap.coerceAtLeast(1f)
        }
        if (socTarget < 0f || socShown < 0f) socShown = socTarget
        else socShown += (socTarget - socShown).coerceIn(-dt * 0.5f, dt * 0.5f)
        lightShown += (lightTarget - lightShown).coerceIn(-dt * 1.6f, dt * 1.6f)
    }

    private fun stopAnimation() {
        if (running && fps == EnergyConfig.Fps.AUTO) android.view.Choreographer.getInstance().removeFrameCallback(autoFrame)
        running = false
        frameHandler.removeCallbacks(ownFrame)
    }

    override fun setHiddenBySource(hidden: Boolean) { hiddenBySource = hidden; updateAnimation() }
    override fun motionChanged() = updateAnimation()

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowShown = visibility == VISIBLE
        updateAnimation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        PanelMotion.add(this)
        viewTreeObserver.addOnPreDrawListener(windowFrame)
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        PanelMotion.remove(this)
        viewTreeObserver.removeOnPreDrawListener(windowFrame)
        stopAnimation()
        frameHandler.removeCallbacks(heatRecheck)
        super.onDetachedFromWindow()
    }

    private fun describe(s: EnergyState): String = buildString {
        if (s.demo) append("Демонстрация. ")
        append("Энергоцентр. ").append(s.grid.title.lowercase().replaceFirstChar { it.uppercase() })
        if (s.grid.reason.isNotBlank()) append(": ").append(s.grid.reason)
        append(". ")
        // Фраза не повторяет причину, уже названную в статусе.
        if (s.hint.isNotBlank() && (s.grid.reason.isBlank() || !s.hint.contains(s.grid.reason))) append(s.hint).append(". ")
        append("Солнце ").append(power(s.pv.power)).append(", сеть ").append(power(s.grid.power, signed = true))
        append(", дом ").append(power(s.house.power))
        append(", батарея ").append(s.battery.soc.takeIf { it.shown }?.value?.let { EnergyText.percent(it) } ?: "заряд неизвестен")
        append(", ").append(s.battery.direction.title.lowercase()).append(" ").append(power(s.battery.power))
        s.battery.cellDeltaMv?.takeIf { it.isFinite() }?.let { append(", разброс ячеек ").append(EnergyText.number(it, 0)).append(" мВ") }
        if (s.battery.estimate.etaText != "—") append(", ").append(s.battery.estimate.etaText)
    }

    companion object {
        /** Мини-плитка: число уменьшается до этой доли, прежде чем обрезаться. */
        const val MINI_MIN_SCALE = 0.3f
        const val MIN_TEXT_DP = 11f
        /** Пока планшет перегрет, плитка раз в столько проверяет, не пора ли снова двигать точки. */
        const val HEAT_RECHECK_MS = 5_000L
        // «Сумерки»: цвета смысла (солнце, сеть, дом, АКБ, авария) сохранены, но приглушены под палитру меню.
        val SUN = 0xFFF2C14E.toInt()
        val GRID = 0xFF4FCF91.toInt()
        val HOME = 0xFF8FB8DA.toInt()
        val BATTERY = 0xFF46D490.toInt()
        val RED = DuskTile.ALARM
        val AMBER = DuskTile.WARNING
        val NEUTRAL = 0xFF8A949E.toInt()
        val TEXT = DuskTile.TEXT
        val SECONDARY = DuskTile.TEXT_SECONDARY
        val WINDOW = 0xFFF0C674.toInt()
        private val BODY_LIGHT = 0xFF3A4048.toInt()
        private val BODY_DARK = 0xFF1C2024.toInt()

        /** Радиус тела плитки — общий у отрисовки и у контура обрезки ([EnergyCenterCard.createTile]). */
        fun cornerRadius(width: Float, height: Float, density: Float) = DuskTile.radius(density, width, height)

        fun alpha(color: Int, a: Int) = Color.argb(a.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

        /** Доля шкалы 0–10 кВт: ln(1 + P/100) / ln(101), монотонно, с насыщением на 10 кВт. */
        fun load(watts: Double): Float = (ln(1.0 + abs(watts) / 100.0) / ln(101.0)).coerceIn(0.0, 1.0).toFloat()
    }

    /** Градиенты корпуса и заливки: создаются только при смене координат или цвета, а не в каждом кадре. */
    private object LinearGradientCache {
        private val keys = HashMap<Long, Pair<FloatArray, LinearGradient>>()
        fun get(x0: Float, y0: Float, x1: Float, y1: Float, c0: Int, c1: Int): LinearGradient {
            val key = c0.toLong() shl 32 xor (c1.toLong() and 0xFFFFFFFFL) xor (x0.toBits().toLong() * 31 + y1.toBits())
            val hit = keys[key]
            if (hit != null && hit.first[0] == x0 && hit.first[1] == y0 && hit.first[2] == x1 && hit.first[3] == y1) return hit.second
            if (keys.size > 64) keys.clear()
            return LinearGradient(x0, y0, x1, y1, c0, c1, Shader.TileMode.CLAMP).also { keys[key] = floatArrayOf(x0, y0, x1, y1) to it }
        }
    }
}

/** Пульс экрана слегка дрейфует. После пропуска не выводим очередь устаревших кадров. */
internal class AnimationCadence {
    private var next = 0L
    private var rate = 0

    fun reset() { rate = 0 }

    fun due(now: Long, fps: Int): Boolean {
        val period = 1_000_000_000L / fps
        if (fps != rate || now - next >= period) {
            rate = fps
            next = now
        }
        if (now + 1_000_000L < next) return false
        next += period
        return true
    }
}
