package com.example.smarthomedashboard

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.StyleRes
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Общие элементы Modern для настроек и редакторов, собираемых кодом. Значения — из ресурсов
 * `modern_*` (те же, что у XML-стилей `Widget.Modern.*`). Главная панель их не использует.
 * Это не второй набор компонентов: [ModernEditorKit] остаётся для поиска сущностей и диалогов
 * строк, а здесь только внешний вид.
 */
internal object ModernUi {
    enum class Status(@param:ColorRes val color: Int) {
        OK(R.color.modern_success),
        WARNING(R.color.modern_warning),
        ERROR(R.color.modern_error),
        PROGRESS(R.color.modern_accent),
        UNKNOWN(R.color.modern_neutral),
    }

    fun color(context: Context, @ColorRes id: Int) = ContextCompat.getColor(context, id)

    /** Onest нужного веса (400 обычный, 500 средний, 600 полужирный). До Android 9 — обычный или жирный. */
    fun font(context: Context, weight: Int = 400): android.graphics.Typeface {
        val base = runCatching { androidx.core.content.res.ResourcesCompat.getFont(context, R.font.onest) }.getOrNull()
            ?: android.graphics.Typeface.DEFAULT
        return if (android.os.Build.VERSION.SDK_INT >= 28) android.graphics.Typeface.create(base, weight, false)
        else android.graphics.Typeface.create(base, if (weight >= 600) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }
    private fun px(context: Context, dimen: Int) = context.resources.getDimensionPixelSize(dimen)

    private fun text(context: Context, value: CharSequence, @StyleRes appearance: Int) = TextView(context).apply {
        text = value
        setTextAppearance(appearance)
    }

    fun display(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Display)
    fun header(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Header)
    fun title(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Title)
    fun body(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Body)
    fun secondary(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Secondary)
    fun caption(context: Context, value: CharSequence) = text(context, value, R.style.TextAppearance_Modern_Caption)

    /** Карточка раздела: необязательный заголовок и содержимое столбцом с умеренными отступами. */
    fun section(context: Context, heading: CharSequence?, vararg children: View) =
        section(context, heading, children.asList())

    fun section(context: Context, heading: CharSequence?, children: List<View>) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(context, R.drawable.modern_bg_section)
        val pad = px(context, R.dimen.modern_space_l)
        setPadding(pad, pad, pad, pad)
        val gap = px(context, R.dimen.modern_space_s)
        heading?.let { addView(title(context, it)) }
        children.forEach { child ->
            addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = gap })
        }
    }

    fun input(context: Context, value: String, hint: String, password: Boolean = false) = EditText(context).apply {
        setText(value)
        this.hint = hint
        background = ContextCompat.getDrawable(context, R.drawable.modern_bg_input)
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        setHintTextColor(color(context, R.color.modern_text_hint))
        // Одна строка задаётся до минимума: setSingleLine сбрасывает минимальную высоту TextView.
        isSingleLine = true
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            // Для пароля Android ставит моноширинный шрифт; подсказка должна выглядеть как соседние поля.
            typeface = font(context)
        }
        minHeight = px(context, R.dimen.modern_touch_target)
        val pad = px(context, R.dimen.modern_space_m)
        setPadding(pad, 0, pad, 0)
    }

    private fun button(context: Context, label: CharSequence, @ColorRes content: Int, filled: Boolean, onClick: () -> Unit) =
        MaterialButton(context).apply {
            text = label
            isAllCaps = false
            typeface = font(context, 600)
            letterSpacing = 0f
            setTextSize(TypedValue.COMPLEX_UNIT_PX, context.resources.getDimension(R.dimen.modern_text_body))
            cornerRadius = px(context, R.dimen.modern_radius_pill)
            minHeight = px(context, R.dimen.modern_touch_target)
            minimumHeight = minHeight
            if (filled) {
                backgroundTintList = ContextCompat.getColorStateList(context, R.color.modern_button_primary_bg)
                setTextColor(ContextCompat.getColorStateList(context, R.color.modern_button_primary_text))
            } else {
                // «Таблетка» из графита: цвет только у текста опасного действия.
                backgroundTintList = ContextCompat.getColorStateList(context, R.color.modern_button_neutral_bg)
                strokeColor = ColorStateList.valueOf(color(context, R.color.modern_hairline))
                strokeWidth = (context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                // Отключённая кнопка — приглушённый текст (список состояний), иначе кажется нажимаемой.
                setTextColor(when (content) {
                    R.color.modern_danger -> ContextCompat.getColorStateList(context, R.color.modern_button_danger_text)
                    R.color.modern_text_primary -> ContextCompat.getColorStateList(context, R.color.modern_button_text)
                    else -> android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                        intArrayOf(color(context, R.color.modern_text_hint), color(context, content)))
                })
                rippleColor = ColorStateList.valueOf(color(context,
                    if (content == R.color.modern_danger) R.color.modern_danger_soft else R.color.modern_pressed_overlay))
            }
            setOnClickListener { onClick() }
        }

    /** Главное действие экрана («Сохранить»). */
    fun primaryButton(context: Context, label: CharSequence, onClick: () -> Unit) =
        button(context, label, R.color.modern_on_accent, filled = true, onClick)

    fun secondaryButton(context: Context, label: CharSequence, onClick: () -> Unit) =
        button(context, label, R.color.modern_text_primary, filled = false, onClick)

    /** Только удаление и рискованные действия. */
    fun dangerButton(context: Context, label: CharSequence, onClick: () -> Unit) =
        button(context, label, R.color.modern_danger, filled = false, onClick)

    fun switch(context: Context, label: CharSequence, checked: Boolean, onChange: (Boolean) -> Unit) = MaterialSwitch(context).apply {
        text = label
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        thumbTintList = ContextCompat.getColorStateList(context, R.color.modern_switch_thumb)
        trackTintList = ContextCompat.getColorStateList(context, R.color.modern_switch_track)
        minHeight = px(context, R.dimen.modern_touch_target)
        isChecked = checked
        setOnCheckedChangeListener { _, value -> onChange(value) }
    }

    /** Переключатель Modern без обработчика: для экранов, которые сами вешают слушатель и тег. */
    fun plainSwitch(context: Context, label: CharSequence = "") = MaterialSwitch(context).apply {
        text = label
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        thumbTintList = ContextCompat.getColorStateList(context, R.color.modern_switch_thumb)
        trackTintList = ContextCompat.getColorStateList(context, R.color.modern_switch_track)
        minHeight = px(context, R.dimen.modern_touch_target)
    }

    /** Флажок Modern: бирюзовая отметка, текст как у остальных подписей. */
    fun checkBox(context: Context, label: CharSequence = "") = android.widget.CheckBox(context).apply {
        text = label
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(color(context, R.color.modern_accent), color(context, R.color.modern_text_secondary)))
        minHeight = px(context, R.dimen.modern_touch_target)
    }

    /** Выпадающий список Modern: поле как у ввода, раскрытый список на непрозрачной поверхности. */
    fun spinner(context: Context) = android.widget.Spinner(context).apply { styleSpinner(this) }

    fun styleSpinner(spinner: android.widget.Spinner) {
        val context = spinner.context
        spinner.background = ContextCompat.getDrawable(context, R.drawable.modern_bg_input)
        spinner.setPopupBackgroundDrawable(android.graphics.drawable.ColorDrawable(color(context, R.color.modern_surface)))
        spinner.minimumHeight = px(context, R.dimen.modern_touch_target)
    }

    /** Список строк для [spinner] и списков выбора: Onest, светлый текст, строки не ниже 48dp. */
    fun adapter(context: Context, items: List<String>) =
        android.widget.ArrayAdapter(context, R.layout.modern_spinner_item, ArrayList(items)).apply {
            setDropDownViewResource(R.layout.modern_spinner_dropdown_item)
        }

    /** Сообщение статуса цветом состояния (ошибка, предупреждение, успех) — вместо цветов в каждом экране. */
    fun tint(view: TextView, status: Status) = view.setTextColor(color(view.context, status.color))

    fun isPortrait(context: Context) =
        context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT

    /**
     * Тело редактора «предпросмотр + панель настроек»: в альбомной — рядом ([previewWeight] к 1),
     * в книжной — предпросмотр сверху, настройки под ним. Панель настроек — карточка раздела.
     */
    fun editorBody(context: Context, preview: View, side: View, previewWeight: Float = 2.2f, sideWeight: Float = 1f): LinearLayout =
        LinearLayout(context).apply {
            val gap = px(context, R.dimen.modern_space_l)
            val card = sideCard(context, side)
            if (isPortrait(context)) {
                orientation = LinearLayout.VERTICAL
                addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.6f))
                addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = gap })
            } else {
                orientation = LinearLayout.HORIZONTAL
                addView(preview, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, previewWeight))
                addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, sideWeight).apply { marginStart = gap })
            }
        }

    /** Карточка-подложка для панели настроек редактора (прокрутка внутри). */
    fun sideCard(context: Context, content: View): View = android.widget.FrameLayout(context).apply {
        background = ContextCompat.getDrawable(context, R.drawable.modern_bg_section)
        val pad = px(context, R.dimen.modern_space_s)
        setPadding(pad, pad, pad, pad)
        addView(content, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Строка статуса: цветная точка и текст. Обновляется через [setStatus]. */
    fun statusRow(context: Context, status: Status, message: CharSequence) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = px(context, R.dimen.modern_touch_target)
        val size = px(context, R.dimen.modern_status_dot)
        addView(View(context).apply { background = ContextCompat.getDrawable(context, R.drawable.modern_status_dot)?.mutate() },
            LinearLayout.LayoutParams(size, size).apply { marginEnd = px(context, R.dimen.modern_space_m) })
        addView(body(context, ""), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        setStatus(this, status, message)
    }

    fun setStatus(row: LinearLayout, status: Status, message: CharSequence) {
        row.getChildAt(0).background?.setTint(color(row.context, status.color))
        (row.getChildAt(1) as TextView).text = message
        row.tag = status
    }

    /**
     * Значок в скруглённом квадрате: подложка — слабый [hue], сам значок — [hue]. Им отмечается раздел
     * (заголовок настроек, карточки ссылок), чтобы цвет говорил, где вы.
     */
    fun iconTile(context: Context, icon: Int, hue: Int, sizeDp: Int = 40): android.graphics.drawable.Drawable {
        val d = context.resources.displayMetrics.density
        val size = (sizeDp * d).toInt()
        val tile = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = size * 0.3f
            setColor(android.graphics.Color.argb(36, android.graphics.Color.red(hue), android.graphics.Color.green(hue), android.graphics.Color.blue(hue)))
            setStroke((d).toInt().coerceAtLeast(1), android.graphics.Color.argb(60, android.graphics.Color.red(hue), android.graphics.Color.green(hue), android.graphics.Color.blue(hue)))
            setSize(size, size)
        }
        val glyph = ContextCompat.getDrawable(context, icon)?.mutate()?.apply { setTint(hue) }
            ?: return tile
        val inset = (size - (size * 0.5f)).toInt() / 2
        return android.graphics.drawable.LayerDrawable(arrayOf(tile, glyph)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    /** Пункт левого меню настроек; выбранный — `isSelected = true`. */
    fun navItem(context: Context, label: CharSequence, icon: Int? = null) = TextView(context).apply {
        text = label
        background = ContextCompat.getDrawable(context, R.drawable.modern_bg_nav_item)
        setTextColor(ContextCompat.getColorStateList(context, R.color.modern_nav_text))
        typeface = font(context, 500)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, context.resources.getDimension(R.dimen.modern_text_body))
        minHeight = px(context, R.dimen.modern_touch_target)
        gravity = Gravity.CENTER_VERTICAL
        val pad = px(context, R.dimen.modern_space_m)
        setPadding(pad, 0, pad, 0)
        compoundDrawablePadding = pad
        icon?.let { res ->
            ContextCompat.getDrawable(context, res)?.mutate()?.let { drawable ->
                drawable.setTintList(ContextCompat.getColorStateList(context, R.color.modern_nav_text))
                setCompoundDrawablesWithIntrinsicBounds(drawable, null, null, null)
            }
        }
        isClickable = true
        isFocusable = true
    }

    /**
     * Вариант выбора (сегмент, вкладка редактора, карточка типа). Выбранный — `isSelected = true`:
     * мягкая бирюза и бирюзовая рамка. Один вид для всех экранов вместо своих цветов у каждого.
     */
    fun choice(context: Context, label: CharSequence, onClick: () -> Unit) = TextView(context).apply {
        text = label
        background = ContextCompat.getDrawable(context, R.drawable.modern_bg_choice)
        setTextColor(ContextCompat.getColorStateList(context, R.color.modern_choice_text))
        typeface = font(context, 500)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, context.resources.getDimension(R.dimen.modern_text_body))
        gravity = Gravity.CENTER
        minHeight = px(context, R.dimen.modern_touch_target)
        val pad = px(context, R.dimen.modern_space_m)
        setPadding(pad, px(context, R.dimen.modern_space_s), pad, px(context, R.dimen.modern_space_s))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    /**
     * Карточка-вариант (тип прохода, найденный сервер, проход плитки): фон варианта выбора Modern,
     * выбранная — по [selected]. Вместо своих полупрозрачных подложек у каждого экрана.
     */
    fun selectable(view: View, selected: Boolean) {
        if (view.getTag(R.id.modern_selectable) == null) {
            view.background = ContextCompat.getDrawable(view.context, R.drawable.modern_bg_choice)
            view.setTag(R.id.modern_selectable, true)
        }
        view.isSelected = selected
    }

    /** Ряд вариантов одинаковой ширины; [selected] — индекс выбранного, [onPick] — выбор нового. */
    fun choiceRow(context: Context, labels: List<CharSequence>, selected: Int, onPick: (Int) -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val gap = px(context, R.dimen.modern_space_s)
            labels.forEachIndexed { index, label ->
                val view = choice(context, label) {
                    for (i in 0 until childCount) getChildAt(i).isSelected = i == index
                    onPick(index)
                }
                view.isSelected = index == selected
                addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (index > 0) marginStart = gap })
            }
        }

    /** Шапка экрана, собираемого кодом: стрелка «Назад» и заголовок, как у экранов из XML. */
    fun topBar(activity: Activity, title: CharSequence, onBack: () -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = px(activity, R.dimen.modern_bar_height)
        setPadding(px(activity, R.dimen.modern_space_xs), 0, px(activity, R.dimen.modern_space_l), 0)
        val touch = px(activity, R.dimen.modern_touch_target)
        addView(android.widget.ImageButton(activity).apply {
            setImageResource(R.drawable.ic_modern_back)
            contentDescription = "Назад"
            background = ContextCompat.getDrawable(activity, R.drawable.modern_bg_nav_item)
            setOnClickListener { onBack() }
            tag = "modern_back"
        }, LinearLayout.LayoutParams(touch, touch))
        addView(header(activity, title).apply { tag = "modern_title" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(activity, R.dimen.modern_space_s) })
    }

    /** Уход с несохранёнными изменениями: «Сохранить / Не сохранять / Продолжить редактирование». */
    fun leaveDialog(activity: Activity, message: CharSequence?, onSave: () -> Unit, onDiscard: () -> Unit): AlertDialog =
        AlertDialog.Builder(activity).setTitle("Сохранить изменения?")
            .apply { message?.let { setMessage(it) } }
            .setPositiveButton("Сохранить") { _, _ -> onSave() }
            .setNegativeButton("Не сохранять") { _, _ -> onDiscard() }
            .setNeutralButton("Продолжить редактирование", null)
            .create()

    /** Подтверждение опасного действия; кнопка действия окрашивается в цвет опасности. */
    fun dangerDialog(activity: Activity, heading: CharSequence, message: CharSequence?, action: CharSequence,
                     onConfirm: () -> Unit): AlertDialog =
        AlertDialog.Builder(activity).setTitle(heading)
            .apply { message?.let { setMessage(it) } }
            .setPositiveButton(action) { _, _ -> onConfirm() }
            .setNegativeButton("Отмена", null)
            .create().apply {
                setOnShowListener { getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(color(activity, R.color.modern_danger)) }
            }

    /**
     * Анимации переходов: стандартная кривая Material и системные длительности.
     * ValueAnimator сам учитывает «Масштаб анимации» системы (в том числе отключённые анимации).
     */
    object Motion {
        val standard = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        fun short(context: Context) = context.resources.getInteger(android.R.integer.config_shortAnimTime).toLong()
        fun medium(context: Context) = context.resources.getInteger(android.R.integer.config_mediumAnimTime).toLong()
    }
}
