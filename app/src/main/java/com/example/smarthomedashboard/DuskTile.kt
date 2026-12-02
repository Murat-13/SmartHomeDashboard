package com.example.smarthomedashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlin.math.max
import kotlin.math.min

/**
 * Плитки панели в стиле «Сумерки» (этап 3, docs/design-dusk.md): одна палитра и один способ рисовать тело
 * плитки для всех типов, чтобы вид был общим и правился в одном месте.
 *
 * В покое плитка спокойная: полупрозрачный графит, тонкая светлая граница, скруглённые углы. Мягкое свечение
 * (свет снизу внутри плитки и рамка в тот же цвет) — только когда состояние что-то говорит: включено — тёплый
 * янтарь, заряд и «всё в порядке» — зелёный, предупреждение — янтарь, авария — красный. Нет данных — без
 * свечения, содержимое приглушено. Бирюза — только у элементов управления (рамка режима правки, выбор, ожидание).
 *
 * Без размытия и без выделений памяти в кадре: градиент строится при смене размера или цвета, яркость
 * (пульсация аварии) меняется альфой готовой кисти.
 */
internal object DuskTile {
    // Палитра — те же значения, что у меню (res/values/modern_colors.xml).
    // Выразительность (замечание владельца 02.12: плитки сливаются; читаться должно с 1,5–2 м): тело светлее фона
    // на заметную ступень и плотнее, граница и кромка ярче, под плиткой — тень.
    const val BODY = 0xEB1A1E22.toInt()
    /** Раскрытая карточка: плотнее, под ней затемнённая панель. */
    const val BODY_EXPANDED = 0xF7141719.toInt()
    /** Нет данных: тело чуть прозрачнее, без свечения. */
    const val BODY_DIM = 0xC7151719.toInt()
    const val HAIRLINE = 0x26FFFFFF
    /** Внутренний блок карточки (окно мощности, строка показателей). */
    const val INNER = 0x12FFFFFF
    const val INNER_BORDER = 0x24FFFFFF
    const val DIVIDER = 0x1AFFFFFF
    const val TEXT = 0xFFF1F4F6.toInt()
    const val TEXT_SECONDARY = 0xFFB4BDC4.toInt()
    const val TEXT_HINT = 0xFF6E777F.toInt()
    /** Подпись единицы рядом с крупным числом. */
    const val TEXT_UNIT = 0xFFD2D8DD.toInt()
    const val ACCENT = 0xFF26C6DA.toInt()
    /** Включено: тёплый свет. */
    const val WARM = 0xFFF0B35E.toInt()
    /** Заряд, «всё в порядке». */
    const val OK = 0xFF34E89E.toInt()
    const val WARNING = 0xFFFFCD78.toInt()
    const val ALARM = 0xFFFF7878.toInt()
    const val DANGER = 0xFFFF5252.toInt()
    /** Нейтральный (нет данных) — значки и шкалы без смысла состояния. */
    const val NEUTRAL = 0xFF5E676F.toInt()
    /** Насколько приглушается содержимое без данных. */
    const val DIM_ALPHA = 0.5f

    // Кнопки-«клавиши» (решение владельца 02.12.2026: сразу видно, где кнопка и включена ли она; включено — зелёный).
    /** Выключенная клавиша: графит заметно светлее фона, почти непрозрачный — кнопку видно издалека. */
    const val KEY_OFF = 0xF21D2226.toInt()
    /** Включённая клавиша: глубокий зелёный. */
    const val KEY_ON = 0xF2123A2B.toInt()
    /** Зелёный «включено»: свечение, рамка и индикатор. */
    const val SWITCH_ON = 0xFF3DDC97.toInt()
    /** Значок включённой клавиши — светлая мята, читается и на зелёном. */
    const val SWITCH_ON_ICON = 0xFF8AF5C9.toInt()
    /** Значок выключенной клавиши — светлый, не сливается с графитом. */
    const val KEY_OFF_ICON = 0xFFD2D8DD.toInt()
    const val RADIUS_DP = 20f

    /** Сила свечения по смыслу: «всё в порядке» тише, авария ярче. */
    enum class Glow(val color: Int?, val strength: Float) {
        NONE(null, 0f), ON(WARM, 0.85f), OK(DuskTile.OK, 0.6f), WARNING(DuskTile.WARNING, 0.9f), ALARM(DuskTile.ALARM, 1f)
    }

    /**
     * Свечение по произвольному цвету (цвет правила пользователя, состояния инвертора): серый — без свечения;
     * зелёные и бирюзовые оттенки («норма», «всё в порядке») — тише; тёплые и красные (предупреждение, авария) — ярче.
     */
    /** Рабочий массив для [glowStrength]: вызывается из onDraw (главный поток) — без выделения памяти в кадре. */
    private val hsl = FloatArray(3)

    fun glowStrength(color: Int): Float {
        ColorUtils.colorToHSL(color, hsl)
        return when {
            hsl[1] < 0.25f -> 0f
            hsl[0] in 120f..200f -> Glow.OK.strength
            else -> 0.85f
        }
    }

    private val fonts = HashMap<Int, Typeface>()

    /** Onest нужного веса (400/500/600/700), один объект на вес на всё приложение. */
    fun font(context: Context, weight: Int = 400): Typeface =
        synchronized(fonts) { fonts.getOrPut(weight) { ModernUi.font(context.applicationContext ?: context, weight) } }

    fun TextView.duskFont(weight: Int = 400) { typeface = font(context, weight) }

    /** Радиус тела плитки: 20dp, но не больше четверти меньшей стороны. */
    fun radius(density: Float, width: Float, height: Float) = min(RADIUS_DP * density, min(width, height) / 4f)

    fun withAlpha(color: Int, alpha: Float) = ColorUtils.setAlphaComponent(color, (Color.alpha(color) * alpha).toInt().coerceIn(0, 255))

    /** Простой фон внутреннего блока (окно мощности, строка показателей, «таблетка»). */
    fun inner(radius: Float, fill: Int = INNER, stroke: Int? = INNER_BORDER, strokePx: Int = 2) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius
        stroke?.let { setStroke(strokePx, it) }
    }

    /**
     * Тело плитки и свечение состояния. Один объект на View; [draw] не выделяет память.
     */
    class Painter(private val density: Float) {
        private val body = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val matrix = Matrix()
        private val inset = RectF()
        private var shaderKey = 0L
        private var shaderColor = 0
        /** Цвет свечения; null — спокойная плитка. */
        var glow: Int? = null
            private set
        private var strength = 0f
        /** Яркость свечения поверх силы (пульсация аварии), 0..1. */
        var level = 1f
        var bodyColor = BODY
        /** Нет данных: тело прозрачнее, рамка тоньше по цвету. */
        var dim = false
        /** Клавиша: светлая кромка сверху и лёгкий блик — плитку читают как кнопку, которую можно нажать. */
        var key = false
        /** Индикатор в правом верхнем углу: цвет горящего; null — нет. [ledRing] — погашенный (пустое колечко). */
        var led: Int? = null
        var ledRing = false
        private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val ledPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ledHalo = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ledRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x59FFFFFF }
        private var keyShaderKey = 0L
        private var haloKey = 0L

        fun setGlow(color: Int?, strength: Float = 0.8f) {
            glow = color?.takeIf { strength > 0f }
            this.strength = if (glow == null) 0f else strength
        }

        fun setGlow(glow: Glow) = setGlow(glow.color, glow.strength)

        /** Нажатие (кнопки Classic): лёгкая светлая дымка поверх тела. */
        var pressed = false
        private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }

        /** Тень под плиткой: плитки отделяются от фона и друг от друга. Отключается у плиток, где места под ней нет. */
        var shadow = true
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x73000000 }
        private val shadowRect = RectF()
        private var shadowKey = 0L

        /**
         * Тень без размытия (дёшево для 24/7): тёмный кант по контуру и мягкая полоса под нижним краем.
         * Рисуется в отступ вокруг тела (у плиток он есть — бывший ореол).
         */
        private fun drawShadow(canvas: Canvas, rect: RectF, radius: Float) {
            val d = density
            shadowRect.set(rect.left - d, rect.top - d * 0.5f, rect.right + d, rect.bottom + d * 1.5f)
            canvas.drawRoundRect(shadowRect, radius + d, radius + d, edgePaint)
            val drop = 7f * d
            val k = (rect.width().toLong() shl 32) xor rect.bottom.toLong()
            if (k != shadowKey || shadowPaint.shader == null) {
                shadowKey = k
                shadowPaint.shader = LinearGradient(0f, rect.bottom - radius, 0f, rect.bottom + drop,
                    intArrayOf(0x8C000000.toInt(), 0x47000000, 0x00000000), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            }
            shadowRect.set(rect.left + radius * 0.25f, rect.bottom - radius, rect.right - radius * 0.25f, rect.bottom + drop)
            canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
        }

        fun draw(canvas: Canvas, rect: RectF, radius: Float) {
            // Нулевой размер (ещё не разложена): RadialGradient с радиусом 0 бросает исключение.
            if (rect.width() <= 0f || rect.height() <= 0f) return
            if (shadow && !dim && Color.alpha(bodyColor) > 0) drawShadow(canvas, rect, radius)
            body.color = if (dim) BODY_DIM else bodyColor
            canvas.drawRoundRect(rect, radius, radius, body)
            if (pressed) canvas.drawRoundRect(rect, radius, radius, pressPaint)
            val c = glow
            val bw = max(1f, density)
            if (c != null) {
                val key = (rect.width().toLong() shl 40) xor (rect.height().toLong() shl 20) xor rect.left.toLong() xor
                    (rect.top.toLong() shl 10)
                if (key != shaderKey || c != shaderColor || glowPaint.shader == null) {
                    shaderKey = key
                    shaderColor = c
                    val cx = rect.centerX()
                    val cy = rect.bottom + rect.height() * 0.12f
                    val r = rect.height() * 1.05f
                    val shader = RadialGradient(cx, cy, r,
                        intArrayOf(withAlpha(c, 0.42f), withAlpha(c, 0.16f), withAlpha(c, 0f)),
                        floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
                    // Свет вытянут вдоль широкой плитки — эллипс, а не круг.
                    matrix.setScale(max(1f, rect.width() / rect.height() * 0.85f), 1f, cx, cy)
                    shader.setLocalMatrix(matrix)
                    glowPaint.shader = shader
                }
                glowPaint.alpha = (255 * strength * level).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(rect, radius, radius, glowPaint)
                border.color = ColorUtils.blendARGB(HAIRLINE, withAlpha(c, 0.75f), (strength * level).coerceIn(0f, 1f) * 0.8f)
            } else {
                border.color = HAIRLINE
            }
            border.strokeWidth = bw
            inset.set(rect)
            inset.inset(bw / 2, bw / 2)
            // Кромка сверху и блик — у всех плиток: объём отделяет плитку от фона (у клавиш — как и раньше).
            drawKey(canvas, rect, radius, bw, c == null)
            drawLed(canvas, rect, radius)
        }

        /** Блик сверху и кромка: у спокойной клавиши — светлая сверху и тающая книзу, у светящейся — цветная. */
        private fun drawKey(canvas: Canvas, rect: RectF, radius: Float, bw: Float, calm: Boolean) {
            val k = (rect.height().toLong() shl 32) xor rect.top.toLong()
            if (k != keyShaderKey || sheen.shader == null) {
                keyShaderKey = k
                sheen.shader = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.45f,
                    0x14FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
                rim.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, 0x47FFFFFF, 0x0FFFFFFF, Shader.TileMode.CLAMP)
            }
            if (!dim) canvas.drawRoundRect(rect, radius, radius, sheen)
            if (calm) {
                rim.strokeWidth = bw
                canvas.drawRoundRect(inset, radius, radius, rim)
            } else {
                border.strokeWidth = bw * 1.5f
                canvas.drawRoundRect(inset, radius, radius, border)
            }
        }

        /** Индикатор: горящий — точка с маленьким ореолом, погашенный — колечко. */
        private fun drawLed(canvas: Canvas, rect: RectF, radius: Float) {
            val lit = led
            if (lit == null && !ledRing) return
            val d = (min(rect.width(), rect.height()) * 0.075f).coerceIn(5f * density, 9f * density)
            val margin = max(radius * 0.55f, d * 1.6f)
            val cx = rect.right - margin
            val cy = rect.top + margin
            if (lit != null) {
                val hk = (lit.toLong() shl 32) xor (cx.toLong() shl 16) xor cy.toLong()
                if (hk != haloKey || ledHalo.shader == null) {
                    haloKey = hk
                    ledHalo.shader = RadialGradient(cx, cy, d * 2.2f, intArrayOf(withAlpha(lit, 0.55f), withAlpha(lit, 0f)),
                        null, Shader.TileMode.CLAMP)
                }
                ledHalo.alpha = (255 * level.coerceIn(0.35f, 1f)).toInt()
                canvas.drawCircle(cx, cy, d * 2.2f, ledHalo)
                ledPaint.color = lit
                canvas.drawCircle(cx, cy, d / 2f, ledPaint)
            } else {
                ledRingPaint.strokeWidth = max(1f, density * 1.2f)
                canvas.drawCircle(cx, cy, d / 2f, ledRingPaint)
            }
        }
    }

    /**
     * Фон для плиток из обычных View (кнопка Classic, сенсор, погода): то же тело и свечение, что у [Painter].
     */
    class TileDrawable(private val density: Float, private val fixedRadius: Float? = null) : Drawable() {
        val painter = Painter(density)
        private val rect = RectF()

        fun setGlow(color: Int?, strength: Float = 0.8f) { painter.setGlow(color, strength); invalidateSelf() }
        fun setGlow(glow: Glow) { painter.setGlow(glow); invalidateSelf() }
        fun setDim(dim: Boolean) { if (painter.dim != dim) { painter.dim = dim; invalidateSelf() } }

        override fun onBoundsChange(bounds: Rect) { rect.set(bounds) }

        private fun currentRadius() = fixedRadius?.let { min(it, min(rect.width(), rect.height()) / 2f) }
            ?: radius(density, rect.width(), rect.height())

        /** Тень по форме плитки (раскрытые карточки с elevation), а не прямоугольная. */
        override fun getOutline(outline: android.graphics.Outline) {
            if (rect.isEmpty) return
            outline.setRoundRect(bounds, currentRadius())
            outline.alpha = Color.alpha(painter.bodyColor) / 255f
        }

        // Нажатие видно сразу, до ответа Home Assistant (кнопки Classic: у тела нет своей подсветки нажатия).
        override fun isStateful() = true

        override fun onStateChange(state: IntArray): Boolean {
            val pressed = state.contains(android.R.attr.state_pressed)
            if (pressed == painter.pressed) return false
            painter.pressed = pressed
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            if (rect.isEmpty) return
            painter.draw(canvas, rect, currentRadius())
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
