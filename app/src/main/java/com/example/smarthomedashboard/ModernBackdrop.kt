package com.example.smarthomedashboard

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Bundle
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import kotlin.math.hypot
import kotlin.math.max

/**
 * Фон экранов меню «Сумерки»: нейтральный графит и мягкое свечение у нижнего края — как свет из окон дома
 * вечером. Цвет свечения говорит, где вы: у каждого раздела настроек свой ([hue]); редакторы — бирюза плиток.
 * Около свечения еле видна сетка точек. Ничего не мигает и не движется само: свечение плавно меняет цвет
 * только при переходе между разделами. Подключается ко всем экранам с темой Modern ([callbacks]).
 */
internal class ModernBackdrop(context: Context) : Drawable() {
    /** Основа фона под свечением (сплошной графит). */
    val base = ContextCompat.getColor(context, R.color.modern_background)
    private val density = context.resources.displayMetrics.density
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haze = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dots: Bitmap? = null
    private var animator: ValueAnimator? = null

    @ColorInt var hue: Int = ContextCompat.getColor(context, R.color.modern_accent)
        private set

    /** Сила свечения 0…1: на главной панели ночью почти темно ([TimeOfDay]). */
    var intensity: Float = 1f
        set(value) { field = value.coerceIn(0f, 1f); rebuild(); invalidateSelf() }

    /** Новый цвет свечения; [animate] — плавно за системную «среднюю» длительность. */
    fun setHue(@ColorInt color: Int, animate: Boolean = true, context: Context? = null) {
        animator?.cancel()
        if (!animate || color == hue || context == null) { hue = color; rebuild(); invalidateSelf(); return }
        animator = ValueAnimator.ofObject(ArgbEvaluator(), hue, color).apply {
            duration = ModernUi.Motion.medium(context) * 2
            interpolator = ModernUi.Motion.standard
            addUpdateListener { hue = it.animatedValue as Int; rebuild(); invalidateSelf() }
            start()
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        rebuild()
        dots = buildDots(bounds.width(), bounds.height())
    }

    private fun rebuild() {
        val b = bounds
        if (b.isEmpty) return
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        // Главное свечение: из-под нижнего края, левее центра. Радиус — от размера экрана, чтобы на
        // планшете 1280×800 и в книжной ориентации оно занимало примерно одну и ту же долю.
        val r = max(w, h) * 0.62f
        glow.shader = RadialGradient(w * 0.28f, h * 1.08f, r,
            intArrayOf(withAlpha(hue, 0.36f * intensity), withAlpha(hue, 0.12f * intensity), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        // Ответный слабый отсвет в правом верхнем углу — чтобы экран не казался «тяжёлым» снизу.
        haze.shader = RadialGradient(w * 0.95f, -h * 0.1f, max(w, h) * 0.45f,
            intArrayOf(withAlpha(hue, 0.07f * intensity), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
    }

    /** Сетка точек, гаснущая от свечения: заметна только там, где есть свет. */
    private fun buildDots(width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val step = 22f * density
        val radius = 0.9f * density
        val cx = width * 0.28f
        val cy = height * 1.08f
        val reach = max(width, height) * 0.7f
        var y = step / 2
        while (y < height) {
            var x = step / 2
            while (x < width) {
                val fade = 1f - (hypot(x - cx, y - cy) / reach)
                if (fade > 0f) {
                    paint.alpha = (fade * fade * 34).toInt()
                    canvas.drawCircle(x, y, radius, paint)
                }
                x += step
            }
            y += step
        }
        return bitmap
    }

    override fun draw(canvas: Canvas) {
        canvas.drawColor(base)
        canvas.drawRect(bounds, glow)
        canvas.drawRect(bounds, haze)
        dots?.let {
            dotPaint.color = Color.WHITE
            dotPaint.alpha = (255 * intensity).toInt()
            canvas.drawBitmap(it, bounds.left.toFloat(), bounds.top.toFloat(), dotPaint)
        }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE

    /**
     * Свечение главной панели по времени суток (решение владельца): день — бирюза плиток, вечер — тёплый
     * янтарь, ночь — едва заметный холодный свет. Меняется плавно по минутам, без анимации — графику не грузит.
     */
    object TimeOfDay {
        private data class Stop(val hour: Float, val color: Int, val intensity: Float)
        private val stops = listOf(
            Stop(0f, 0xFF3D6F9E.toInt(), 0.22f),   // ночь
            Stop(5.5f, 0xFF3D6F9E.toInt(), 0.22f),
            Stop(8f, 0xFF26C6DA.toInt(), 0.75f),   // утро → день
            Stop(16.5f, 0xFF26C6DA.toInt(), 0.75f),
            Stop(19f, 0xFFF0A85A.toInt(), 0.85f),  // вечер
            Stop(22f, 0xFFE08A4E.toInt(), 0.55f),
            Stop(23.5f, 0xFF3D6F9E.toInt(), 0.22f),
            Stop(24f, 0xFF3D6F9E.toInt(), 0.22f),
        )

        /** Цвет и сила свечения для часа [hour] (0…24, дробный). */
        fun at(hour: Float): Pair<Int, Float> {
            val h = ((hour % 24f) + 24f) % 24f
            val next = stops.indexOfFirst { it.hour >= h }.coerceAtLeast(1)
            val a = stops[next - 1]
            val b = stops[next]
            val f = if (b.hour == a.hour) 0f else (h - a.hour) / (b.hour - a.hour)
            return (ArgbEvaluator().evaluate(f, a.color, b.color) as Int) to (a.intensity + (b.intensity - a.intensity) * f)
        }

        fun apply(backdrop: ModernBackdrop, now: java.util.Calendar = java.util.Calendar.getInstance()) {
            val (color, power) = at(now.get(java.util.Calendar.HOUR_OF_DAY) + now.get(java.util.Calendar.MINUTE) / 60f)
            backdrop.setHue(color, animate = false)
            backdrop.intensity = power
        }
    }

    companion object {
        private fun withAlpha(color: Int, alpha: Float) =
            Color.argb((alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

        /** Фон экрана, если он подключён; иначе null (главная панель, плитки). */
        fun of(activity: Activity): ModernBackdrop? = when (val bg = activity.window?.decorView?.background) {
            is ModernBackdrop -> bg
            // Android 15+: SystemBarInsets кладёт фон окна в LayerDrawable вместе с полосами системы.
            is android.graphics.drawable.LayerDrawable ->
                (0 until bg.numberOfLayers).firstNotNullOfOrNull { bg.getDrawable(it) as? ModernBackdrop }
            else -> null
        }

        private fun usesModernTheme(activity: Activity): Boolean = runCatching {
            activity.packageManager.getActivityInfo(activity.componentName, 0).themeResource ==
                R.style.Theme_SmartHomeDashboard_Modern
        }.getOrDefault(false)

        /** Ставит фон всем экранам с темой Modern. Главная панель (другая тема) не меняется. */
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (usesModernTheme(activity)) activity.window?.setBackgroundDrawable(ModernBackdrop(activity))
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
    }
}
