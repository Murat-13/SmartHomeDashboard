package com.example.smarthomedashboard

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes

/**
 * Единое меню настроек «Сумерки» (docs/design-dusk.md): все разделы — в одном левом меню, любой открывается
 * одним касанием. Разделы самого экрана «Настройки» переключаются внутри него; «Голос», «Калитки и ворота»,
 * «Планшет» и «Сбои» — свои экраны с той же шапкой и тем же меню, переход между ними без анимации, поэтому
 * выглядит как один экран. Логика экранов не меняется: каждый по-прежнему открывается своим Intent.
 *
 * В книжной ориентации меню — узкая полоса: значок, под ним короткая подпись.
 */
internal object SettingsHub {
    /** Раздел меню: либо раздел экрана «Настройки» ([section]), либо отдельный экран ([screen]). */
    class Page(
        val key: String,
        val title: String,
        val short: String,
        val subtitle: String,
        @param:DrawableRes val icon: Int,
        @param:ColorRes val hue: Int,
        val section: Int = -1,
        val screen: Class<out Activity>? = null,
    )

    val EXTRA_SECTION get() = SettingsActivity.EXTRA_SECTION

    val pages = listOf(
        Page("connections", "Соединения", "Связь", "Home Assistant и погода",
            R.drawable.ic_settings_connections, R.color.modern_hue_connections, section = 0),
        Page("screen", "Экран", "Экран", "Затемнение, датчик движения, отображение и режим киоска",
            R.drawable.ic_settings_screen, R.color.modern_hue_screen, section = 1),
        Page("voice", "Звук и голос", "Звук", "Оповещения, мелодия звонка, громкость и тихие часы",
            R.drawable.ic_hub_voice, R.color.modern_hue_voice, screen = VoiceAlertsActivity::class.java),
        Page("gates", "Калитки и ворота", "Проходы", "Что можно открыть с панели и с каким PIN",
            R.drawable.ic_hub_gate, R.color.modern_hue_gates, screen = GatesActivity::class.java),
        Page("tablet", "Планшет", "Планшет", "Проверка для работы круглосуточно, нагрев, видео и звук разговора",
            R.drawable.ic_settings_device, R.color.modern_hue_device, screen = TabletActivity::class.java),
        Page("backups", "Копии и перенос", "Копии", "Резервные копии и перенос на другой планшет",
            R.drawable.ic_hub_backup, R.color.modern_hue_backups, section = 3),
        Page("security", "Безопасность", "PIN", "PIN администратора и доступ к настройкам",
            R.drawable.ic_settings_security, R.color.modern_hue_security, section = 2),
        Page("support", "Сбои и отчёт", "Сбои", "Сбои панели и отчёт для разбора",
            R.drawable.ic_hub_report, R.color.modern_hue_support, screen = SupportActivity::class.java),
        Page("about", "О приложении", "Версия", "Версия, обновления и подсказки",
            R.drawable.ic_settings_about, R.color.modern_hue_about, section = 4),
    )

    /** Раздел, из которого пришли: с него бегунок меню скользит и с его цвета перетекает свечение. */
    const val EXTRA_FROM_KEY = "settings_hub_from_key"
    /** Прокрутка меню слева на прежнем экране — новый экран открывается с тем же положением меню. */
    private const val EXTRA_RAIL_SCROLL = "settings_hub_rail_scroll"

    /**
     * Список разделов с бегунком: светлая «таблетка» под выбранным пунктом скользит к новому пункту
     * (решение владельца 02.12.2026 — «мягкая смена» вместо скачков). Рисуется до пунктов, без отдельных View.
     */
    class RailList(context: android.content.Context) : LinearLayout(context) {
        private val pill = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.modern_bg_rail_pill)!!.mutate()
        private var top = 0f
        private var bottom = 0f
        private var target = -1
        private var placed = false
        private var animator: android.animation.ValueAnimator? = null
        /** Пункт, с которого начать скольжение после первой раскладки (переход с другого экрана меню). */
        var startFrom = -1

        init { setWillNotDraw(false) }

        fun moveTo(index: Int, animate: Boolean) {
            target = index
            val child = getChildAt(index) ?: return
            if (!placed || child.height == 0) return  // встанет на место в onLayout
            val toTop = child.top.toFloat()
            val toBottom = child.bottom.toFloat()
            animator?.cancel()
            if (!animate) { top = toTop; bottom = toBottom; invalidate(); return }
            val fromTop = top; val fromBottom = bottom
            animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ModernUi.Motion.medium(context) * 3 / 4
                interpolator = ModernUi.Motion.standard
                addUpdateListener {
                    val f = it.animatedValue as Float
                    top = fromTop + (toTop - fromTop) * f
                    bottom = fromBottom + (toBottom - fromBottom) * f
                    invalidate()
                }
                start()
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (target < 0) return
            val first = !placed
            placed = true
            if (first && startFrom >= 0 && startFrom != target) {
                getChildAt(startFrom)?.let { top = it.top.toFloat(); bottom = it.bottom.toFloat() }
                val to = target
                post { moveTo(to, animate = true) }
            } else if (animator?.isRunning != true) {
                getChildAt(target)?.let { top = it.top.toFloat(); bottom = it.bottom.toFloat() }
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            if (target >= 0 && bottom > top) {
                pill.setBounds(paddingLeft, top.toInt(), width - paddingRight, bottom.toInt())
                pill.draw(canvas)
            }
            super.onDraw(canvas)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            super.onDetachedFromWindow()
        }
    }

    fun pageForSection(section: Int) = pages.firstOrNull { it.section == section }
    fun page(key: String) = pages.first { it.key == key }

    private fun compact(activity: Activity) = activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    /**
     * Меню разделов. [current] — открытый раздел; [onSection] — переключение раздела внутри «Настроек»
     * (null на отдельных экранах: тогда раздел «Настроек» открывается возвратом в них).
     */
    fun rail(activity: Activity, current: String, onSection: ((Int) -> Unit)?): View = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        tag = "hub_rail_scroll"
        addView(railList(activity, current, onSection))
        keepRailScroll(activity, this)
    }

    /** Меню слева открывается с той же прокруткой, что на прежнем экране меню, — не «прыгает» наверх. */
    fun keepRailScroll(activity: Activity, scroll: ScrollView) {
        val y = activity.intent?.getIntExtra(EXTRA_RAIL_SCROLL, 0) ?: 0
        if (y > 0) scroll.post { scroll.scrollTo(0, y) }
    }

    private fun railScroll(activity: Activity): Int =
        (activity.window?.decorView?.findViewWithTag<View>("hub_rail_scroll")
            ?: activity.findViewById<View?>(R.id.settingsNavScroll))?.scrollY ?: 0

    private fun currentKey(activity: Activity): String? {
        val list = activity.findViewById<LinearLayout?>(R.id.settingsNav)
            ?: activity.window?.decorView?.findViewWithTag<LinearLayout>("hub_rail") ?: return null
        return pages.indices.firstOrNull { list.getChildAt(it)?.isSelected == true }?.let { pages[it].key }
    }

    /** Список разделов без прокрутки — для экранов, где прокрутка уже есть в разметке («Настройки»). */
    fun railList(activity: Activity, current: String, onSection: ((Int) -> Unit)?): RailList {
        val compact = compact(activity)
        val res = activity.resources
        val list = RailList(activity).apply {
            orientation = LinearLayout.VERTICAL
            startFrom = activity.intent?.getStringExtra(EXTRA_FROM_KEY)?.let { k -> pages.indexOfFirst { it.key == k } } ?: -1
            val pad = res.getDimensionPixelSize(R.dimen.modern_space_m)
            setPadding(pad, 0, pad, res.getDimensionPixelSize(R.dimen.modern_space_l))
            tag = "hub_rail"
        }
        pages.forEach { page ->
            val item = ModernUi.navItem(activity, if (compact) page.short else page.title, page.icon).apply {
                tag = "hub_${page.key}"
                contentDescription = page.title
                if (compact) {
                    val drawable = compoundDrawables[0]
                    setCompoundDrawablesWithIntrinsicBounds(null, drawable, null, null)
                    gravity = Gravity.CENTER
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    textSize = 11f
                    val p = res.getDimensionPixelSize(R.dimen.modern_space_s)
                    setPadding(0, p, 0, p)
                }
                // Открыт ли раздел — по подсветке пункта, а не по разделу, открытому при создании меню:
                // иначе возврат в первый раздел «Настроек» (например, «Экран» → «Соединения») не срабатывал.
                setOnClickListener { if (!isSelected) open(activity, page, onSection) }
            }
            list.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = res.getDimensionPixelSize(R.dimen.modern_space_xs) })
        }
        select(activity, list, current)
        return list
    }

    /**
     * Подсветка открытого раздела: бегунок под пунктом ([animate] — скользит), значок — цветом раздела,
     * остальные значки приглушены.
     */
    fun select(activity: Activity, railOrList: View, current: String, animate: Boolean = false) {
        val list = (railOrList as? ScrollView)?.getChildAt(0) as? LinearLayout ?: railOrList as? LinearLayout ?: return
        pages.forEachIndexed { i, page ->
            val item = list.getChildAt(i) as? TextView ?: return@forEachIndexed
            val selected = page.key == current
            item.isSelected = selected
            val tint = ModernUi.color(activity, if (selected) page.hue else R.color.modern_text_hint)
            item.compoundDrawables.filterNotNull().forEach { it.mutate().setTint(tint) }
        }
        (list as? RailList)?.moveTo(pages.indexOfFirst { it.key == current }, animate)
    }

    /** Экран открыт из меню «Настроек» (и «Настройки» лежат прямо под ним). */
    private const val EXTRA_FROM_HUB = "settings_hub_from"

    private fun open(activity: Activity, page: Page, onSection: ((Int) -> Unit)?) {
        // Двойное касание: экран уже уходит — второй раз тот же экран не открываем.
        if (activity.isFinishing) return
        val fromHub = activity is SettingsActivity || activity.intent?.getBooleanExtra(EXTRA_FROM_HUB, false) == true
        val fromKey = currentKey(activity)
        val scrollY = railScroll(activity)
        when {
            page.section >= 0 && onSection != null -> onSection(page.section)
            page.section >= 0 && fromHub -> {
                // Отдельный экран → раздел «Настроек»: «Настройки» лежат прямо под ним — возвращаемся в них.
                activity.startActivity(Intent(activity, SettingsActivity::class.java)
                    .putExtra(EXTRA_SECTION, page.section).putExtra(EXTRA_FROM_KEY, fromKey).putExtra(EXTRA_RAIL_SCROLL, scrollY)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                // Этот экран гаснет, под ним — «Настройки» (они сами проявят нужный раздел).
                activity.finish()
                transition(activity, R.anim.hub_hold, R.anim.hub_out)
            }
            page.section >= 0 -> {
                // Экран открыт не из «Настроек» (из редактора, с панели): CLEAR_TOP закрыл бы всё между ними,
                // в том числе редактор с несохранёнными правками. Открываем «Настройки» поверх, ничего не закрывая.
                activity.startActivity(Intent(activity, SettingsActivity::class.java).putExtra(EXTRA_SECTION, page.section)
                    .putExtra(EXTRA_FROM_KEY, fromKey).putExtra(EXTRA_RAIL_SCROLL, scrollY))
                transition(activity, R.anim.hub_in, R.anim.hub_hold)
            }
            page.screen != null -> {
                activity.startActivity(Intent(activity, page.screen).putExtra(EXTRA_FROM_HUB, fromHub)
                    .putExtra(EXTRA_FROM_KEY, fromKey).putExtra(EXTRA_RAIL_SCROLL, scrollY))
                // С отдельного экрана на другой — замена, чтобы «Назад» вёл туда, откуда пришли, а не по цепочке.
                if (activity !is SettingsActivity) activity.finish()
                // Следующий экран проявляется поверх: меню слева у них одинаковое и стоит на месте.
                transition(activity, R.anim.hub_in, R.anim.hub_hold)
            }
        }
    }

    private fun transition(activity: Activity, enter: Int, exit: Int) {
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(enter, exit)
    }

    /**
     * Содержимое раздела проявляется с лёгким подъёмом (≈ 0,2 с): прежнее уже скрыто, новое не «прыгает».
     * Системный масштаб анимаций учитывается (выключены — сразу на месте).
     */
    fun reveal(content: View) {
        content.animate().cancel()
        content.alpha = 0f
        content.translationY = 10f * content.resources.displayMetrics.density
        content.animate().alpha(1f).translationY(0f)
            .setDuration(ModernUi.Motion.short(content.context))
            .setInterpolator(ModernUi.Motion.standard)
            .start()
    }

    /**
     * Свечение фона: с цвета раздела, откуда пришли, перетекает в цвет [hue]; без перехода — сразу.
     */
    fun glow(activity: Activity, hue: Int, animate: Boolean) {
        val backdrop = ModernBackdrop.of(activity) ?: return
        if (!animate) { backdrop.setHue(hue, animate = false); return }
        backdrop.setHue(hue, animate = true, context = activity)
    }

    /** Заголовок раздела: значок в цвете раздела, крупное имя и одна строка о том, что здесь. */
    fun heading(activity: Activity, page: Page): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = "hub_heading"
        val res = activity.resources
        setPadding(0, res.getDimensionPixelSize(R.dimen.modern_space_xs), 0, res.getDimensionPixelSize(R.dimen.modern_space_xl))
        val size = (52 * res.displayMetrics.density).toInt()
        addView(ImageView(activity).apply {
            setImageDrawable(ModernUi.iconTile(activity, page.icon, ModernUi.color(activity, page.hue), 52))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(size, size))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ModernUi.display(activity, page.title).apply {
                androidx.core.view.ViewCompat.setAccessibilityHeading(this, true); tag = "hub_title" })
            addView(ModernUi.secondary(activity, page.subtitle).apply { tag = "hub_subtitle" })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = res.getDimensionPixelSize(R.dimen.modern_space_l) })
    }

    /**
     * Экран раздела целиком: шапка «Настройки», слева меню, справа заголовок раздела и [content]
     * (обычно столбец карточек). Свечение фона — цветом раздела.
     */
    fun screen(activity: Activity, key: String, content: View): View {
        val page = page(key)
        val from = activity.intent?.getStringExtra(EXTRA_FROM_KEY)?.let { k -> pages.firstOrNull { it.key == k } }
        // Пришли из другого раздела меню: свечение начинается с его цвета и перетекает в свой.
        from?.let { ModernBackdrop.of(activity)?.setHue(ModernUi.color(activity, it.hue), animate = false) }
        glow(activity, ModernUi.color(activity, page.hue), animate = from != null)
        val res = activity.resources
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(res.getDimensionPixelSize(R.dimen.modern_space_l), 0,
                res.getDimensionPixelSize(R.dimen.modern_space_xl), res.getDimensionPixelSize(R.dimen.modern_space_xl))
            addView(heading(activity, page))
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (from != null) reveal(this)
        }
        val railWidth = res.getDimensionPixelSize(if (compact(activity)) R.dimen.modern_nav_width_compact else R.dimen.modern_nav_width)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rail(activity, key, null), LinearLayout.LayoutParams(railWidth, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(ScrollView(activity).apply {
                tag = "hub_scroll"
                addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ModernUi.topBar(activity, "Настройки") { activity.onBackPressedDispatcher.onBackPressed() })
            addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private val Activity.onBackPressedDispatcher
        get() = (this as androidx.activity.ComponentActivity).onBackPressedDispatcher
}
