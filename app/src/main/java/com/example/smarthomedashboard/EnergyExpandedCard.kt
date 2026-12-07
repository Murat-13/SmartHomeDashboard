package com.example.smarthomedashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Раскрытая карточка «Энергоцентра» (docs/energy-center.md, «Раскрытие»): пять вкладок — обзор, управление, статистика,
 * диагностика, события. Только показывает и спрашивает: команды отдаются наружу через [onCommand] (подтверждение, PIN и
 * отправку делает панель), история и журнал читаются у [EnergyHub]. Касание и прокрутка продлевают таймер раскрытия
 * через [onTouch]. В демонстрации все вкладки работают на выдуманных данных с пометкой «ДЕМО».
 */
internal class EnergyExpandedCard(context: Context) : FrameLayout(context), ModernOverlayCard, ModernInteractiveArea {
    enum class Tab(val title: String) { OVERVIEW("Обзор"), CONTROL("Управление"), STATS("Статистика"), DIAGNOSTICS("Диагностика"), EVENTS("События") }

    /** Строка списка вкладки. Список перестраивается только при смене состава; иначе обновляются тексты. */
    private class Row(val kind: Int, val a: String, val b: String = "", val color: Int = EnergyFlowView.TEXT, val key: String = a, val action: (() -> Unit)? = null) {
        constructor(kind: Int, a: String, color: Int, key: String, action: (() -> Unit)? = null) : this(kind, a, "", color, key, action)
    }

    var onTouch: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    /** Пользователь выбрал значение функции управления: панель спросит подтверждение и PIN по её защите. */
    var onCommand: ((control: EnergyControlConfig, value: String) -> Unit)? = null
    var onStopAutomation: (() -> Unit)? = null
    var onResetLearning: (() -> Unit)? = null
    var onClearHistory: (() -> Unit)? = null
    var onExport: ((from: Long, to: Long) -> Unit)? = null
    var onTab: ((Tab) -> Unit)? = null

    var tab = Tab.OVERVIEW
        private set
    private val density = resources.displayMetrics.density
    /** Тело «Сумерки» раскрытой карточки: плотный графит и тонкая граница, без свечения. */
    private val body = DuskTile.Painter(resources.displayMetrics.density).apply { bodyColor = DuskTile.BODY_EXPANDED }
    private val rect = RectF()
    private val title = text("", 22f, EnergyFlowView.TEXT, bold = true).apply { tag = "ec_x_title"; maxLines = 1 }
    private val demoMark = text("ДЕМО", 18f, EnergyFlowView.AMBER, bold = true).apply { tag = "ec_x_demo"; visibility = GONE }
    private val tabButtons = LinkedHashMap<Tab, TextView>()
    private val content = FrameLayout(context).apply { tag = "ec_x_content" }
    val flow = EnergyFlowView(context).apply { tag = "ec_x_flow"; demoMark = false; framed = false }
    private val homePeople = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val homePeopleScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(homePeople)
        setOnScrollChangeListener { _, _, _, _, _ -> onTouch?.invoke() }
    }
    private val homePresenceNote = text("", 14f, EnergyFlowView.SECONDARY)
    private val homePresencePanel = LinearLayout(context).apply {
        tag = "ec_x_home_presence"
        orientation = LinearLayout.VERTICAL
        visibility = GONE
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(0xFF1C2024.toInt())
            setStroke(dp(1), DuskTile.HAIRLINE)
        }
        addView(text("Дома", 16f, EnergyFlowView.TEXT, bold = true))
        addView(homePeopleScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4) })
        addView(homePresenceNote)
    }
    private var homePresence: EnergyHomePresence? = null
    private val pages = HashMap<Tab, View>()
    private val lists = HashMap<Tab, LinearLayout>()
    private val signatures = HashMap<Tab, String>()
    private val rowViews = HashMap<Tab, List<Pair<TextView, TextView?>>>()
    private val numberInputs = HashMap<String, EditText>()
    val graph = EnergyGraphView(context).apply { tag = "ec_x_graph" }
    private val statsTotals = text("", 15f, EnergyFlowView.TEXT).apply { tag = "ec_x_totals" }
    private val statsNote = text("", 13f, EnergyFlowView.SECONDARY).apply { tag = "ec_x_stats_note" }
    private val seriesChips = ArrayList<Pair<String, TextView>>()
    private val periodChips = ArrayList<Pair<Period, TextView>>()
    private val eventChips = ArrayList<Pair<Int, TextView>>()
    var statsGroup = "power"
        private set
    var period = Period.DAY
        private set
    private var statsLoadedKey = ""
    private var statsLoadedAt = 0L
    private var eventsSeverity = 0
    private var events: List<EnergyStore.Event> = emptyList()
    private var eventsLoadedAt = 0L
    private var eventsLimit = EVENTS_PAGE

    private var config = EnergyConfig()
    private var state: EnergyState? = null
    private var hub: EnergyHub? = null
    private var tileTitle = ""
    private var disposed = false

    enum class Period(val title: String, val ms: Long) {
        HOUR("Час", 3_600_000L), DAY("Сутки", 86_400_000L), WEEK("Неделя", 7 * 86_400_000L), MONTH("Месяц", 30 * 86_400_000L), YEAR("Год", 365 * 86_400_000L)
    }

    init {
        tag = "ec_expanded"
        setWillNotDraw(false)
        val pad = dp(14)
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(10), pad, pad) }
        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(demoMark, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        Tab.entries.forEach { item ->
            val chip = chip(item.title, "ec_x_tab_${item.name.lowercase()}") { select(item) }
            tabButtons[item] = chip
            header.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(6) })
        }
        header.addView(chip("✕", "ec_x_close") { onClose?.invoke() }.apply { contentDescription = "Закрыть" },
            LinearLayout.LayoutParams(dp(48), dp(44)).apply { marginStart = dp(12) })
        column.addView(header)
        column.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        paintTabs()
    }

    // ---- Привязка ----

    fun bind(tileTitle: String, config: EnergyConfig, state: EnergyState, hub: EnergyHub?) {
        if (disposed) return
        this.tileTitle = tileTitle
        this.config = config
        this.state = state
        this.hub = hub
        if (title.text.toString() != tileTitle) title.text = tileTitle
        demoMark.visibility = if (state.demo) VISIBLE else GONE
        flow.configure(config.display.fps, config.display.weather, config.display.hint)
        flow.bind(state)
        show()
    }

    fun bindHomePresence(presence: EnergyHomePresence?) {
        if (disposed || homePresence == presence) return
        homePeople.removeAllViews()
        homePresence = presence
        homePresencePanel.visibility = if (presence == null) GONE else VISIBLE
        if (presence == null) return
        homePeopleScroll.visibility = if (presence.names.isEmpty()) GONE else VISIBLE
        homePresenceNote.visibility = if (presence.note == null) GONE else VISIBLE
        homePresenceNote.text = presence.note.orEmpty()
        presence.names.forEach { name ->
            val initials = name.trim().split(Regex("\\s+"), limit = 3).take(2).joinToString("") { word ->
                word.take(word.firstOrNull()?.let { Character.charCount(word.codePointAt(0)) } ?: 0).uppercase()
            }
            val avatar = text(initials, 12f, EnergyFlowView.GRID, bold = true).apply {
                gravity = Gravity.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(26, 53, 49))
                }
            }
            val label = text(name, 14f, EnergyFlowView.TEXT, bold = true).apply {
                maxLines = 1
                maxWidth = dp(160)
                ellipsize = TextUtils.TruncateAt.END
            }
            val person = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(avatar, LinearLayout.LayoutParams(dp(30), dp(30)))
                addView(label, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(6) })
            }
            homePeople.addView(person, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36))
                .apply { marginEnd = dp(14) })
        }
    }

    fun select(next: Tab, notify: Boolean = true) {
        onTouch?.invoke()
        if (tab == next && pages[next]?.parent != null) return
        tab = next
        paintTabs()
        show()
        if (notify) onTab?.invoke(next)
    }

    private fun paintTabs() = tabButtons.forEach { (item, view) -> paintChip(view, item == tab) }

    private fun show() {
        val page = pages.getOrPut(tab) { build(tab) }
        if (page.parent == null) {
            content.removeAllViews()
            content.addView(page, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        val s = state ?: return
        when (tab) {
            Tab.OVERVIEW -> rows(Tab.OVERVIEW, overviewRows(s))
            Tab.CONTROL -> rows(Tab.CONTROL, controlRows(s))
            Tab.STATS -> loadStats(force = false)
            Tab.DIAGNOSTICS -> rows(Tab.DIAGNOSTICS, diagnosticsRows(s))
            Tab.EVENTS -> loadEvents(force = false)
        }
    }

    private var overviewBox: LinearLayout? = null
    private var overviewWide = true

    /**
     * Обзор: схема слева и список справа (широкая карточка) или схема 16:9 сверху и список под ней (узкая). Страница
     * строится до первой разметки, когда размер ещё неизвестен, — поэтому раскладка меняется по настоящему размеру.
     */
    private fun arrangeOverview(wide: Boolean) {
        val box = overviewBox ?: return
        overviewWide = wide
        box.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val left = box.getChildAt(0) as LinearLayout
        left.layoutParams = if (wide) LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1.75f)
            else LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        left.getChildAt(0).layoutParams = if (wide) LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            else LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        box.getChildAt(1).layoutParams = if (wide) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(14) }
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wide = w >= h
        if (w > 0 && overviewBox != null && wide != overviewWide) post { arrangeOverview(wide) }
    }

    private fun build(tab: Tab): View = when (tab) {
        Tab.OVERVIEW -> {
            val box = LinearLayout(context)
            // Касание узла схемы ведёт к его подробностям (а не отправляет команду).
            flow.setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) { view.performClick(); flow.zoneAt(event.x, event.y)?.let { openZone(it) } }
                true
            }
            val frame = object : FrameLayout(context) {
                override fun onMeasure(w: Int, h: Int) {
                    if (overviewWide) super.onMeasure(w, h)
                    else super.onMeasure(w, MeasureSpec.makeMeasureSpec((MeasureSpec.getSize(w) * 9f / 16f).toInt(), MeasureSpec.EXACTLY))
                }
            }
            frame.addView(flow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            val left = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(frame)
                addView(homePresencePanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) })
            }
            box.addView(left)
            box.addView(scroll(Tab.OVERVIEW))
            overviewBox = box
            arrangeOverview(width == 0 || width >= height)
            box
        }
        Tab.STATS -> {
            val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            STAT_GROUPS.forEach { (key, name) ->
                val view = chip(name, "ec_x_series_$key") { statsGroup = key; onTouch?.invoke(); loadStats(force = true) }
                seriesChips += key to view
                chips.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
            }
            chips.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            Period.entries.forEach { item ->
                val view = chip(item.title, "ec_x_period_${item.name.lowercase()}") { period = item; onTouch?.invoke(); loadStats(force = true) }
                periodChips += item to view
                chips.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(6) })
            }
            box.addView(android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
            graph.onTouch = { onTouch?.invoke() }
            box.addView(graph, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) })
            box.addView(statsTotals)
            val bottom = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            bottom.addView(statsNote, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            bottom.addView(chip("Сохранить CSV…", "ec_x_csv") {
                onTouch?.invoke()
                val to = System.currentTimeMillis()
                onExport?.invoke(to - period.ms, to)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
            box.addView(bottom)
            box
        }
        Tab.EVENTS -> {
            val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            listOf(0 to "Все", 1 to "Важные", 2 to "Аварии").forEach { (severity, name) ->
                val view = chip(name, "ec_x_events_$severity") { eventsSeverity = severity; eventsLimit = EVENTS_PAGE; onTouch?.invoke(); loadEvents(force = true) }
                eventChips += severity to view
                chips.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
            }
            box.addView(chips)
            box.addView(scroll(Tab.EVENTS), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) })
            box
        }
        else -> scroll(tab)
    }

    private fun scroll(tab: Tab): ScrollView {
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; this.tag = "ec_x_list_${tab.name.lowercase()}" }
        lists[tab] = list
        return ScrollView(context).apply {
            this.tag = "ec_x_scroll_${tab.name.lowercase()}"
            isVerticalScrollBarEnabled = false
            addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnScrollChangeListener { _, _, _, _, _ -> onTouch?.invoke() }
        }
    }

    /** Заполнить список вкладки. Тот же состав строк — меняются только тексты (прокрутка и ввод не сбрасываются). */
    private fun rows(tab: Tab, rows: List<Row>) {
        val list = lists[tab] ?: return
        val signature = rows.joinToString("|") { "${it.kind}:${it.key}" }
        val views = rowViews[tab]
        if (signatures[tab] == signature && views != null && views.size == rows.size) {
            rows.forEachIndexed { i, row ->
                val (a, b) = views[i]
                if (row.kind != ROW_NUMBER && a.text.toString() != row.a) a.text = row.a
                if (b != null) { if (b.text.toString() != row.b) b.text = row.b; if (b.currentTextColor != row.color) b.setTextColor(row.color) }
                else if (row.kind == ROW_NOTE || row.kind == ROW_HEADER) { if (a.currentTextColor != row.color && row.kind == ROW_NOTE) a.setTextColor(row.color) }
            }
            return
        }
        signatures[tab] = signature
        list.removeAllViews()
        if (tab == Tab.CONTROL) numberInputs.clear()
        val made = ArrayList<Pair<TextView, TextView?>>()
        rows.forEach { row ->
            when (row.kind) {
                ROW_HEADER -> {
                    val view = text(row.a, 17f, EnergyFlowView.TEXT, bold = true).apply { setPadding(0, dp(12), 0, dp(4)) }
                    list.addView(view); made += view to null
                }
                ROW_NOTE -> {
                    val view = text(row.a, 14f, row.color).apply { setPadding(0, dp(3), 0, dp(3)) }
                    list.addView(view); made += view to null
                }
                ROW_PAIR -> {
                    val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
                    val a = text(row.a, 15f, EnergyFlowView.SECONDARY)
                    val b = text(row.b, 15f, row.color, bold = true).apply { gravity = Gravity.END }
                    line.addView(a, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    line.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
                    list.addView(line); made += a to b
                }
                ROW_BUTTON -> {
                    val view = chip(row.a, "ec_x_btn_${row.key}") { onTouch?.invoke(); row.action?.invoke() }
                    list.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)).apply { topMargin = dp(4); bottomMargin = dp(4) })
                    made += view to null
                }
                ROW_NUMBER -> {
                    val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    val input = EditText(context).apply {
                        this.tag = "ec_x_number_${row.key}"
                        hint = row.a
                        setTextColor(EnergyFlowView.TEXT); setHintTextColor(EnergyFlowView.NEUTRAL)
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        isSingleLine = true
                        setOnFocusChangeListener { _, _ -> onTouch?.invoke() }
                    }
                    numberInputs[row.key] = input
                    line.addView(input, LinearLayout.LayoutParams(dp(170), ViewGroup.LayoutParams.WRAP_CONTENT))
                    val set = chip("Задать", "ec_x_set_${row.key}") { onTouch?.invoke(); row.action?.invoke() }
                    line.addView(set, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)).apply { marginStart = dp(8) })
                    list.addView(line); made += set to null
                }
            }
        }
        rowViews[tab] = made
    }

    // ---- Обзор ----

    private fun overviewRows(s: EnergyState): List<Row> = buildList {
        val h = hub
        add(Row(ROW_HEADER, "Сейчас"))
        add(Row(ROW_PAIR, "Сеть", s.grid.title.lowercase().replaceFirstChar { it.uppercase() } + if (s.grid.reason.isNotBlank()) " · ${s.grid.reason}" else "", statusColor(s), "grid"))
        if (s.grid.outageText.isNotBlank()) add(Row(ROW_PAIR, "Отключение", s.grid.outageText, EnergyFlowView.RED, "outage"))
        if (s.hint.isNotBlank()) add(Row(ROW_NOTE, s.hint, key = "hint"))
        add(Row(ROW_PAIR, "Инвертор", s.inverter.mode.ifBlank { "—" } + (s.inverter.loadPct?.let { " · загрузка ${EnergyText.number(it, 0)}%" } ?: ""), key = "inv"))
        val quality = when {
            s.link.title != null -> s.link.title
            s.conflicts.isNotEmpty() -> "датчики расходятся: ${s.conflicts.first()}"
            s.backups.isNotEmpty() -> "работает резервный датчик: ${s.backups.first()}"
            s.attention.isNotEmpty() -> "замечания: ${s.attention.first().lowercase()}" + if (s.attention.size > 1) " и ещё ${s.attention.size - 1}" else ""
            else -> "в порядке"
        }
        add(Row(ROW_PAIR, "Данные", quality.orEmpty(), if (quality == "в порядке") EnergyFlowView.GRID else EnergyFlowView.AMBER, "quality"))

        add(Row(ROW_HEADER, "Сегодня"))
        val today = if (s.demo) DEMO_TODAY else h?.today(config.systemId).orEmpty()
        if (today.isEmpty()) add(Row(ROW_NOTE, "Энергия за день считается с момента, когда плитка начала получать данные.", EnergyFlowView.SECONDARY, "today_empty"))
        else EnergyRecorder.ENERGY.forEach { (key, name) -> today[key]?.takeIf { it >= 0.005 || key == EnergyRecorder.E_PV || key == EnergyRecorder.E_HOUSE }
            ?.let { add(Row(ROW_PAIR, name, EnergyText.number(it, 2) + " кВт·ч", key = "today_$key")) } }

        add(Row(ROW_HEADER, "АКБ"))
        val e = s.battery.estimate
        add(Row(ROW_PAIR, "Заряд", s.battery.soc.takeIf { it.shown }?.value?.let { EnergyText.percent(it) } ?: "нет данных", key = "soc"))
        if (e.remainingKwh != null) {
            add(Row(ROW_PAIR, "Всего осталось", "≈ " + EnergyText.kwh(e.remainingKwh), key = "remaining"))
            add(Row(ROW_PAIR, "До резерва ${EnergyText.number(s.battery.reservePct, 0)}%", "≈ " + EnergyText.kwh(e.toReserveKwh), key = "reserve"))
        } else add(Row(ROW_NOTE, "Чтобы видеть остаток в кВт·ч, задайте ёмкость АКБ в редакторе плитки.", EnergyFlowView.SECONDARY, "no_capacity"))
        if (e.etaText != "—") add(Row(ROW_PAIR, "Оценка", e.etaText, key = "eta"))
        val house = s.house.power.live
        if (e.toReserveKwh != null && house != null && house > 50) add(Row(ROW_PAIR, "Без сети и солнца хватит на",
            // Дом — переменный ток за инвертором: с АКБ уходит больше на потери инвертора (EC-REV-014).
            EnergyText.about(EnergyMath.dischargeHours(e.toReserveKwh, house / config.battery.etaInverter, config.battery.etaDischarge) * 3_600), key = "autonomy"))

        add(Row(ROW_HEADER, "Прогноз"))
        val plant = h?.find(config.systemId)
        val night = plant?.nightForecast
        when {
            s.demo -> add(Row(ROW_NOTE, "В демонстрации прогноз не считается.", EnergyFlowView.SECONDARY, "fc_demo"))
            night == null -> add(Row(ROW_NOTE, "Собираем данные: для прогноза нужно не меньше ${EnergyForecast.MIN_DAYS} дней истории и заданная ёмкость АКБ.", EnergyFlowView.SECONDARY, "fc_none"))
            else -> {
                // Неполный горизонт — без «хватит» (EC-AUD-014); «осторожно» — диапазон, когда часть часов неизвестна.
                val text = when (night.reserveShort) {
                    true -> "резерв ${night.reserveInHours?.let { "через " + EnergyText.about(it * 3_600) } ?: "скоро"}" + if (night.complete) "" else " (оценка неполная)"
                    false -> "хватит, минимум ${EnergyText.percent(night.minSoc)}"
                    null -> "недостаточно данных: нет расхода дома за ${night.missingSteps} ч из ${kotlin.math.ceil(night.horizonHours).toInt()}"
                }
                // «Хватит» — только если АКБ выдаст и привычную мощность, а не только запас энергии (EC-REV-009).
                val powerShort = night.unservedKwh >= 0.05
                add(Row(ROW_PAIR, "Если сеть пропадёт — до ${config.smart.morningHour}:00", text,
                    if (night.reserveShort == false && !powerShort) EnergyFlowView.GRID else EnergyFlowView.AMBER, "fc_night"))
                if (powerShort) add(Row(ROW_NOTE, "Предел разряда АКБ меньше привычного расхода: дом недополучит ≈ ${EnergyText.kwh(night.unservedKwh)}. " +
                    "Выключайте мощные приборы.", EnergyFlowView.AMBER, "fc_power"))
                plant.dayForecast?.takeIf { it.complete }?.let { add(Row(ROW_PAIR, "Через сутки заряд",
                    "≈ " + EnergyText.percent(it.soc.last()) + if (it.cautiousSoc.last() < it.soc.last() - 1) " (осторожно ${EnergyText.percent(it.cautiousSoc.last())})" else "", key = "fc_day")) }
                add(Row(ROW_NOTE, "По привычному расходу и выработке за ${night.days} дн.${if (night.pvScaled) ", выработка завтра — по прогнозу HA" else ""}; расчёт в " +
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale("ru")).format(java.util.Date(night.computedAt)) + ". Это оценка, а не обещание.", EnergyFlowView.SECONDARY, "fc_note"))
            }
        }
        plant?.telemetry?.of(EnergyRoles.PV_FORECAST)?.live?.let { add(Row(ROW_PAIR, "Солнце завтра (прогноз HA)", EnergyText.kwh(it), key = "fc_pv")) }
        val advice = plant?.advice.orEmpty()
        if (advice.isNotEmpty()) {
            add(Row(ROW_HEADER, "Советы"))
            advice.forEachIndexed { i, line -> add(Row(ROW_NOTE, "• $line", EnergyFlowView.TEXT, "advice_$i")) }
        }
    }

    private fun statusColor(s: EnergyState) = when (s.grid.status) {
        EnergyState.GridStatus.PRESENT -> EnergyFlowView.GRID
        EnergyState.GridStatus.ABSENT -> EnergyFlowView.RED
        EnergyState.GridStatus.FAULTY -> if (s.grid.level == EnergyState.Level.CRIT) EnergyFlowView.RED else EnergyFlowView.AMBER
        EnergyState.GridStatus.UNKNOWN -> EnergyFlowView.NEUTRAL
    }

    private fun openZone(zone: EnergyFlowView.Zone) {
        onTouch?.invoke()
        select(Tab.DIAGNOSTICS)
        val anchor = when (zone) {
            EnergyFlowView.Zone.PV -> "Солнце"
            EnergyFlowView.Zone.BATTERY -> "АКБ"
            EnergyFlowView.Zone.INVERTER -> "Инвертор"
            else -> "Сеть и дом"
        }
        val list = lists[Tab.DIAGNOSTICS] ?: return
        post {
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                if ((child as? TextView)?.text?.toString() == anchor) { (list.parent as? ScrollView)?.smoothScrollTo(0, child.top); break }
            }
        }
    }

    // ---- Управление ----

    private fun controlRows(s: EnergyState): List<Row> = buildList {
        val commands = hub?.commands
        val plant = hub?.find(config.systemId)
        val writeBlock = commands?.writeBlockedReason
        add(Row(ROW_HEADER, "Автоматика"))
        add(Row(ROW_PAIR, "Режим", if (writeBlock != null) EnergyConfig.SmartMode.OBSERVE.title else config.smart.mode.title, key = "mode"))
        if (s.demo) add(Row(ROW_NOTE, "Демонстрация: команды в дом не отправляются, правила не работают.", EnergyFlowView.AMBER, "demo_note"))
        else if (writeBlock != null) {
            add(Row(ROW_NOTE, writeBlock, EnergyFlowView.AMBER, "mode_note"))
            if (config.rules.any { it.executor == EnergyRuleConfig.Executor.HA && it.haAutomation.isNotBlank() }) {
                add(Row(ROW_NOTE, "Серверные правила управляются в Home Assistant.", EnergyFlowView.SECONDARY, "ha_rules_note"))
            }
            if (!config.readOnly && hub?.hasLocalPermissions(config.systemId) == true) {
                add(Row(ROW_BUTTON, "Снять разрешения на планшете", key = "stop", action = { onStopAutomation?.invoke() }))
            }
        } else if (config.smart.mode == EnergyConfig.SmartMode.AUTO) {
            val idle = plant?.automation?.idleReason(config, s, hub?.instance, hub?.device)
            add(Row(ROW_NOTE, if (idle == null) "Правила выполняются этим планшетом, пока он включён и на связи с Home Assistant." else "Сейчас правила не действуют: $idle.",
                if (idle == null) EnergyFlowView.GRID else EnergyFlowView.AMBER, "auto_state"))
            add(Row(ROW_BUTTON, "Остановить автоматику", key = "stop", action = { onStopAutomation?.invoke() }))
        } else add(Row(ROW_NOTE, if (config.smart.mode == EnergyConfig.SmartMode.OBSERVE) "Панель только наблюдает и считает. Режим меняется в редакторе плитки (под PIN)."
            else "Панель советует, но сама ничего не переключает.", EnergyFlowView.SECONDARY, "mode_note"))
        config.rules.forEach { rule ->
            val control = config.controls.firstOrNull { it.id == rule.controlId }
            val permission = when {
                !rule.effectiveArmed -> if (rule.armed) "изменено после разрешения — разрешите заново" else "не разрешено"
                writeBlock != null -> "сохранённое разрешение"
                else -> "разрешено"
            }
            add(Row(ROW_PAIR, rule.name.ifBlank { "Правило" }, permission, if (rule.effectiveArmed && writeBlock == null) EnergyFlowView.GRID else EnergyFlowView.NEUTRAL, "rule_${rule.id}"))
            add(Row(ROW_NOTE, EnergyAutomation.describe(rule, control), EnergyFlowView.SECONDARY, "rule_d_${rule.id}"))
            if (rule.executor == EnergyRuleConfig.Executor.HA && rule.haAutomation.isNotBlank() && commands != null) {
                // Правило сервера: панель только включает и выключает готовую автоматизацию и показывает её состояние.
                val automation = EnergyControlConfig("rule_${rule.id}", EnergyControlConfig.Kind.HA_AUTOMATION, "Автоматизация «${rule.name}»", rule.haAutomation, policy = EnergyPolicy.PIN)
                val current = commands.current(automation)
                add(Row(ROW_PAIR, "На сервере", when (current) { "on" -> "включена"; "off" -> "выключена"; else -> "нет данных" }, key = "rule_s_${rule.id}"))
                if (!s.demo && commands.canWrite) add(Row(ROW_BUTTON, if (current == "on") "Выключить на сервере" else "Включить на сервере", key = "rule_b_${rule.id}_$current",
                    action = { onCommand?.invoke(automation, if (current == "on") "off" else "on") }))
            }
        }

        add(Row(ROW_HEADER, "Функции"))
        if (config.controls.isEmpty()) add(Row(ROW_NOTE, "Функции управления не назначены. Их добавляют в редакторе плитки: «Управление через Home Assistant…». " +
            "Панель ничего не отправляет в дом, пока вы сами не выберете сущность и защиту.", EnergyFlowView.SECONDARY, "no_controls"))
        config.controls.forEach { control ->
            val current = commands?.current(control)
            add(Row(ROW_PAIR, control.label.ifBlank { control.kind.title }, commands?.label(control, current) ?: "—", key = "c_${control.id}"))
            val status = commands?.status(config.systemId, control)
            val blocked = when {
                s.demo -> "демонстрация"
                control.policy == EnergyPolicy.FORBIDDEN -> "запрещено в настройках"
                commands == null -> "нет связи"
                writeBlock != null -> "доступно только чтение"
                else -> null
            }
            val line = listOfNotNull(
                "Защита: ${control.policy.title.lowercase()}",
                status?.let { st -> "${st.phase.title}: ${commands?.label(control, st.target)}" + if (st.reason.isNotBlank()) " (${st.reason})" else "" },
                blocked?.let { "недоступно — $it" }).joinToString(" · ")
            val color = when (status?.phase) {
                EnergyCommands.Phase.FAILED, EnergyCommands.Phase.UNCONFIRMED -> EnergyFlowView.AMBER
                EnergyCommands.Phase.DONE -> EnergyFlowView.GRID
                else -> EnergyFlowView.SECONDARY
            }
            add(Row(ROW_NOTE, line, color, "c_s_${control.id}"))
            if (blocked != null || commands == null) return@forEach
            when (commands.shape(control)) {
                EnergyCommands.Shape.OPTIONS -> commands.options(control).forEach { option ->
                    add(Row(ROW_BUTTON, (if (option == current) "✓ " else "") + commands.label(control, option), key = "c_${control.id}_o_$option" + if (option == current) "_on" else "",
                        action = { onCommand?.invoke(control, option) }))
                }
                EnergyCommands.Shape.NUMBER -> {
                    val range = commands.range(control)
                    add(Row(ROW_NUMBER, range?.let { "${EnergyText.number(it.first, 1)}…${EnergyText.number(it.second, 1)}" } ?: "число", key = control.id, action = {
                        numberInputs[control.id]?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { onCommand?.invoke(control, it) }
                    }))
                }
                EnergyCommands.Shape.SWITCH -> add(Row(ROW_BUTTON, if (current == "on") "Выключить" else "Включить", key = "c_${control.id}_sw_$current",
                    action = { onCommand?.invoke(control, if (current == "on") "off" else "on") }))
                EnergyCommands.Shape.TRIGGER -> add(Row(ROW_BUTTON, "Запустить", key = "c_${control.id}_run", action = { onCommand?.invoke(control, "on") }))
                EnergyCommands.Shape.UNSUPPORTED -> add(Row(ROW_NOTE, "Этой сущностью панель управлять не умеет.", EnergyFlowView.AMBER, "c_u_${control.id}"))
            }
        }
    }

    // ---- Диагностика ----

    private fun diagnosticsRows(s: EnergyState): List<Row> = buildList {
        val plant = hub?.find(config.systemId)
        val tele = plant?.telemetry
        fun pair(label: String, kind: EnergyRoles.Kind, m: EnergyMeasure, key: String) {
            if (!m.configured) return
            val value = EnergyText.value(kind, m) + when {
                m.backup -> " · резервный датчик"
                m.conflict -> " · расходится с резервным"
                m.quality == EnergyQuality.STALE -> " · устарело" + if (m.reason.isNotBlank()) " (${m.reason})" else ""
                m.quality == EnergyQuality.UNCONFIRMED -> " · не подтверждено" + if (m.reason.isNotBlank()) " (${m.reason})" else ""
                m.quality == EnergyQuality.PARTIAL -> " · частично (${m.reason})"
                m.quality == EnergyQuality.MANUAL -> " · вручную"
                !m.shown && m.reason.isNotBlank() -> " (${m.reason})"
                else -> ""
            }
            add(Row(ROW_PAIR, label, value, if (m.shown && !m.backup && !m.conflict) EnergyFlowView.TEXT else EnergyFlowView.AMBER, key))
        }
        add(Row(ROW_HEADER, "Инвертор"))
        add(Row(ROW_PAIR, "Режим", (s.inverter.modeRaw?.let { "$it → " } ?: "") + s.inverter.mode.ifBlank { "—" }, key = "d_mode"))
        s.inverter.online?.let { add(Row(ROW_PAIR, "Связь с инвертором (по датчику)", if (it) "есть" else "нет", if (it) EnergyFlowView.GRID else EnergyFlowView.RED, "d_online")) }
        add(Row(ROW_PAIR, "Авария", s.inverter.fault?.ifBlank { "есть" } ?: "нет", if (s.inverter.fault != null) EnergyFlowView.RED else EnergyFlowView.TEXT, "d_fault"))
        add(Row(ROW_PAIR, "Предупреждение", s.inverter.warning?.ifBlank { "есть" } ?: "нет", if (s.inverter.warning != null) EnergyFlowView.AMBER else EnergyFlowView.TEXT, "d_warn"))
        s.inverter.loadPct?.let { add(Row(ROW_PAIR, "Загрузка", EnergyText.number(it, 0) + "%" + if (config.ratedPowerW > 0) " от ${EnergyText.power(config.ratedPowerW)}" else "", key = "d_load")) }
        pair("Температура", EnergyRoles.Kind.TEMPERATURE, s.inverter.temperature, "d_inv_t")
        add(Row(ROW_PAIR, "Ручной байпас", if (s.house.bypass) "включён (дом — от сети, мимо инвертора)" else if (tele?.of(EnergyRoles.BYPASS)?.configured == true) "выключен" else "датчик не выбран", key = "d_bypass"))

        add(Row(ROW_HEADER, "Солнце"))
        pair("Мощность, всего", EnergyRoles.Kind.POWER, s.pv.power, "d_pv")
        s.pv.channels.forEach { c ->
            val parts = listOfNotNull(c.power.takeIf { it.configured }?.let { EnergyText.value(EnergyRoles.Kind.POWER, it) }, c.voltage.takeIf { it.configured }?.let { EnergyText.value(EnergyRoles.Kind.VOLTAGE, it) },
                c.current.takeIf { it.configured }?.let { EnergyText.value(EnergyRoles.Kind.CURRENT, it) })
            add(Row(ROW_PAIR, "Вход P${c.index}", if (parts.isEmpty()) "датчики не выбраны" else parts.joinToString(" · "), key = "d_pv_${c.index}"))
        }
        if (s.pv.channels.isEmpty()) add(Row(ROW_NOTE, "Солнечных входов нет (состав системы — в редакторе).", EnergyFlowView.SECONDARY, "d_pv_none"))
        tele?.let { pair("Счётчик выработки", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.PV_ENERGY), "d_pv_kwh") }

        add(Row(ROW_HEADER, "Сеть и дом"))
        add(Row(ROW_PAIR, "Сеть", s.grid.title.lowercase() + if (s.grid.reason.isNotBlank()) " · ${s.grid.reason}" else "", statusColor(s), "d_grid"))
        pair("Сеть — мощность", EnergyRoles.Kind.POWER, s.grid.power, "d_grid_p")
        s.grid.phases.forEach { p ->
            val name = if (s.grid.phases.size == 3) " L${p.index}" else ""
            pair("Сеть — напряжение$name", EnergyRoles.Kind.VOLTAGE, p.voltage, "d_grid_v${p.index}")
            pair("Сеть — ток$name", EnergyRoles.Kind.CURRENT, p.current, "d_grid_i${p.index}")
            if (s.grid.phases.size == 3) pair("Сеть — мощность$name", EnergyRoles.Kind.POWER, p.power, "d_grid_pp${p.index}")
        }
        pair("Сеть — частота", EnergyRoles.Kind.FREQUENCY, s.grid.frequency, "d_grid_hz")
        add(Row(ROW_PAIR, "Дом под напряжением", when (s.house.powered) { true -> "да"; false -> "нет"; null -> "нет данных" },
            if (s.house.powered == false) EnergyFlowView.RED else EnergyFlowView.TEXT, "d_house_on"))
        pair("Дом — мощность", EnergyRoles.Kind.POWER, s.house.power, "d_house_p")
        pair("Дом — напряжение", EnergyRoles.Kind.VOLTAGE, s.house.voltage, "d_house_v")
        pair("Дом — частота", EnergyRoles.Kind.FREQUENCY, s.house.frequency, "d_house_hz")
        tele?.let {
            pair("Дом — полная мощность", EnergyRoles.Kind.APPARENT, it.of(EnergyRoles.HOUSE_APPARENT), "d_house_va")
            pair("Сеть — счётчик взятого", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.GRID_IMPORT), "d_grid_in_kwh")
            pair("Сеть — счётчик отданного", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.GRID_EXPORT), "d_grid_out_kwh")
            pair("Дом — счётчик энергии", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.HOUSE_ENERGY), "d_house_kwh")
        }

        add(Row(ROW_HEADER, "АКБ"))
        pair("Заряд", EnergyRoles.Kind.PERCENT, s.battery.soc, "d_soc")
        pair("Мощность (+ заряд, − разряд)", EnergyRoles.Kind.POWER, s.battery.power, "d_bat_p")
        s.battery.blocks.forEachIndexed { i, block ->
            val n = i + 1
            val many = s.battery.blocks.size > 1
            if (many) add(Row(ROW_NOTE, "${block.name} · ${if (block.capacityKwh > 0) EnergyText.kwh(block.capacityKwh) else "ёмкость не задана"}", EnergyFlowView.TEXT, "d_b${n}_name"))
            if (many) { pair("  Заряд", EnergyRoles.Kind.PERCENT, block.soc, "d_b${n}_soc"); pair("  Мощность", EnergyRoles.Kind.POWER, block.power, "d_b${n}_p") }
            pair(if (many) "  Напряжение" else "Напряжение", EnergyRoles.Kind.VOLTAGE, block.voltage, "d_b${n}_v")
            pair(if (many) "  Ток" else "Ток", EnergyRoles.Kind.CURRENT, block.current, "d_b${n}_i")
            pair(if (many) "  Температура" else "Температура", EnergyRoles.Kind.TEMPERATURE, block.temperature, "d_b${n}_t")
            tele?.let { t ->
                pair(if (many) "  Здоровье (BMS)" else "Здоровье (BMS)", EnergyRoles.Kind.PERCENT, t.of(EnergyRoles.bat(n, "soh")), "d_b${n}_soh")
                pair(if (many) "  Циклы" else "Циклы", EnergyRoles.Kind.NUMBER, t.of(EnergyRoles.bat(n, "cycles")), "d_b${n}_cycles")
                val lo = t.of(EnergyRoles.bat(n, "cell_min")); val hi = t.of(EnergyRoles.bat(n, "cell_max"))
                if (lo.configured || hi.configured) add(Row(ROW_PAIR, if (many) "  Ячейки: мин / макс" else "Ячейки: мин / макс",
                    EnergyText.value(EnergyRoles.Kind.VOLTAGE, lo, 3) + " / " + EnergyText.value(EnergyRoles.Kind.VOLTAGE, hi, 3), key = "d_b${n}_cells"))
            }
            val cells = config.batteries.getOrNull(i)?.cells.orEmpty()
            if (cells.isNotEmpty()) {
                val source = hub?.inputs?.invoke()
                val values = cells.map { id -> source?.let { EnergyTelemetry.source(EnergyRoles.Kind.VOLTAGE, EnergyConfig.Source(id), it).live } }
                val known = values.filterNotNull()
                add(Row(ROW_PAIR, (if (many) "  " else "") + "Ячеек по датчикам", if (known.isEmpty()) "нет данных" else
                    "${known.size} из ${cells.size} · мин ${EnergyText.number(known.min(), 3)} В (№${values.indexOf(known.min()) + 1}) · макс ${EnergyText.number(known.max(), 3)} В (№${values.indexOf(known.max()) + 1})" +
                        " · разброс ${EnergyText.number((known.max() - known.min()) * 1000, 0)} мВ" + if (known.size < cells.size) " — по доступным" else "", key = "d_b${n}_cell_list"))
                add(Row(ROW_NOTE, values.mapIndexed { j, v -> "№${j + 1} ${v?.let { EnergyText.number(it, 3) } ?: "—"}" }.joinToString("   "), EnergyFlowView.SECONDARY, "d_b${n}_cell_values"))
            }
        }

        tele?.let {
            pair("Счётчик заряда", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.BAT_CHARGE_ENERGY), "d_bat_in_kwh")
            pair("Счётчик разряда", EnergyRoles.Kind.ENERGY, it.of(EnergyRoles.BAT_DISCHARGE_ENERGY), "d_bat_out_kwh")
        }
        add(Row(ROW_HEADER, "Расчёты"))
        add(Row(ROW_PAIR, "Остаток баланса", s.balanceW?.let { EnergyText.power(it, signed = true) } ?: "нет данных (нужны все четыре мощности)", key = "d_balance"))
        add(Row(ROW_NOTE, "Солнце + сеть − заряд АКБ − дом. Это потери преобразования, собственное потребление инвертора и погрешность датчиков; небольшой минус — не ошибка.", EnergyFlowView.SECONDARY, "d_balance_note"))
        val e = s.battery.estimate
        add(Row(ROW_PAIR, "Энергия АКБ считается", e.method.ifBlank { "—" }, key = "d_method"))
        add(Row(ROW_PAIR, "Уверенность оценки", listOf("низкая", "средняя", "высокая")[e.confidence.coerceIn(0, 2)], key = "d_conf"))
        plant?.estimator?.let { est ->
            est.learnedKwh?.let { add(Row(ROW_PAIR, "Ёмкость по наблюдениям", EnergyText.kwh(it) + " · участков: ${est.windows}", key = "d_learned")) }
            est.sohEstimate?.let { add(Row(ROW_PAIR, "Здоровье по наблюдениям (оценка панели)", EnergyText.number(it, 0) + "%", key = "d_soh_est")) }
            if (est.windows > 0 && !s.demo) add(Row(ROW_BUTTON, "Сбросить обучение ёмкости", key = "reset_learning", action = { onResetLearning?.invoke() }))
        }
        if (s.backups.isNotEmpty()) add(Row(ROW_PAIR, "На резервном датчике", s.backups.joinToString(", "), EnergyFlowView.AMBER, "d_backups"))
        if (s.conflicts.isNotEmpty()) add(Row(ROW_PAIR, "Датчики расходятся", s.conflicts.joinToString(", "), EnergyFlowView.AMBER, "d_conflicts"))
        if (s.dataGaps.isNotEmpty()) add(Row(ROW_PAIR, "Нет данных", s.dataGaps.joinToString(", "), EnergyFlowView.AMBER, "d_gaps"))
        hub?.takeIf { !s.demo }?.let { h -> add(Row(ROW_PAIR, "Сервер Home Assistant",
            if (h.instance != null) "опознан" else "не опознан — история и журнал не пишутся", if (h.instance != null) EnergyFlowView.TEXT else EnergyFlowView.AMBER, "d_server")) }
        plant?.storageProblem?.let { add(Row(ROW_PAIR, "История", it, EnergyFlowView.AMBER, "d_storage")) }

        add(Row(ROW_HEADER, "Источники"))
        val defs = config.catalog()
        val configured = defs.filter { config.role(it.id).configured }
        if (s.demo) add(Row(ROW_NOTE, "Демонстрация: показания выдуманы, сущности Home Assistant не читаются.", EnergyFlowView.AMBER, "src_demo"))
        else if (configured.isEmpty()) add(Row(ROW_NOTE, "Датчики не выбраны. Откройте редактор плитки: режим редактирования → нажать на плитку.", EnergyFlowView.AMBER, "src_none"))
        else configured.forEach { def ->
            val m = tele?.of(def.id) ?: EnergyMeasure.NONE
            val role = config.role(def.id)
            val source = role.sources.getOrNull(m.source.coerceAtLeast(0))?.entityId ?: "вручную"
            add(Row(ROW_PAIR, role.label.ifBlank { def.label }, "$source · ${m.quality.title}" + if (m.reason.isNotBlank()) " (${m.reason})" else "",
                if (m.shown && !m.backup) EnergyFlowView.SECONDARY else EnergyFlowView.AMBER, "src_${def.id}"))
        }
        if (!s.demo && hub != null) add(Row(ROW_BUTTON, "Удалить историю этой энергосистемы…", key = "clear_history", action = { onClearHistory?.invoke() }))
    }

    // ---- Статистика ----

    private fun loadStats(force: Boolean) {
        seriesChips.forEach { (key, view) -> paintChip(view, key == statsGroup) }
        periodChips.forEach { (item, view) -> paintChip(view, item == period) }
        val s = state ?: return
        val now = System.currentTimeMillis()
        val key = "$statsGroup|$period|${config.systemId}|${s.demo}"
        if (!force && key == statsLoadedKey && now - statsLoadedAt < STATS_REFRESH_MS) return
        statsLoadedKey = key
        statsLoadedAt = now
        val from = now - period.ms
        val group = SERIES_OF.getValue(statsGroup)
        val unit = EnergyRecorder.SERIES.first { it.key == group.first().first }.unit
        if (s.demo) {
            graph.show(group.map { (series, color) -> EnergyGraphView.Line(seriesTitle(series), color, demoSeries(series, from, now)) }, from, now, unit, statsGroup == "power")
            statsTotals.text = "Демонстрация: выдуманный график."
            statsNote.text = ""
            return
        }
        val h = hub
        if (h == null || h.instance == null) {
            graph.show(emptyList(), from, now, unit, false, "История начнёт копиться после подключения к Home Assistant")
            statsTotals.text = ""; statsNote.text = ""
            return
        }
        val results = arrayOfNulls<List<EnergyStore.Point>>(group.size)
        var left = group.size
        group.forEachIndexed { i, (series, _) ->
            h.series(config.systemId, series, from, now, GRAPH_POINTS) { points ->
                results[i] = points
                if (--left == 0 && statsLoadedKey == key && !disposed) {
                    graph.show(group.mapIndexed { j, (name, color) -> EnergyGraphView.Line(seriesTitle(name), color, results[j].orEmpty()) }, from, now, unit, statsGroup == "power")
                }
            }
        }
        // Энергия — ровно за тот же интервал, что и график (EC-AUD-037); «без сети покрыто» убрано: доля питания дома без
        // модели портов не определяется (EC-AUD-041).
        h.energyBetween(config.systemId, from, now) { (totals, byDays) ->
            if (statsLoadedKey != key || disposed) return@energyBetween
            val parts = EnergyRecorder.ENERGY.mapNotNull { (k, name) -> totals[k]?.takeIf { it.first >= 0.005 }?.let { "$name ${EnergyText.number(it.first, 1)} кВт·ч" } }
            statsTotals.text = if (parts.isEmpty()) "Энергия за период: данных ещё нет."
                else (if (byDays) "За период (давние дни — итогами целых суток): " else "За ${period.title.lowercase()}: ") + parts.joinToString(" · ")
        }
        h.earliest(config.systemId) { first ->
            if (statsLoadedKey != key || disposed) return@earliest
            statsNote.text = if (first == null) "История пока пуста." else "История доступна с ${SimpleDateFormat("d MMMM yyyy, HH:mm", Locale("ru")).format(Date(first))}. Пробелы на графике — время без данных."
        }
    }

    private fun seriesTitle(series: String) = EnergyRecorder.SERIES.firstOrNull { it.key == series }?.title ?: series

    /** Выдуманный ряд для демонстрации: плавная суточная кривая. */
    private fun demoSeries(series: String, from: Long, to: Long): List<EnergyStore.Point> {
        val step = (to - from) / 120
        return (0..120).map { i ->
            val ts = from + step * i
            val day = (ts % 86_400_000L) / 86_400_000.0
            val sun = (kotlin.math.sin((day - 0.25) * 2 * Math.PI)).coerceAtLeast(0.0)
            val v = when (series) {
                EnergyRecorder.PV -> 4200 * sun
                EnergyRecorder.HOUSE -> 900 + 700 * kotlin.math.abs(kotlin.math.sin(day * 6 * Math.PI))
                EnergyRecorder.GRID -> if (sun > 0.2) 0.0 else 1100.0
                EnergyRecorder.BATTERY -> 1800 * sun - 500
                EnergyRecorder.SOC -> 55 + 35 * kotlin.math.sin((day - 0.35) * 2 * Math.PI)
                EnergyRecorder.GRID_V, EnergyRecorder.HOUSE_V -> 228 + 4 * kotlin.math.sin(day * 20)
                EnergyRecorder.BAT_V -> 52.0 + 1.4 * kotlin.math.sin((day - 0.35) * 2 * Math.PI)
                else -> 50.0 + 0.05 * kotlin.math.sin(day * 30)
            }
            EnergyStore.Point(ts, v, v, v, step)
        }
    }

    // ---- События ----

    private fun loadEvents(force: Boolean) {
        eventChips.forEach { (severity, view) -> paintChip(view, severity == eventsSeverity) }
        val s = state ?: return
        val now = System.currentTimeMillis()
        if (s.demo) { events = DEMO_EVENTS.map { it.copy(ts = now - it.ts, endTs = it.endTs?.let { end -> now - end }) }.filter { it.severity >= eventsSeverity }; showEvents(); return }
        val h = hub
        if (h == null || h.instance == null) { events = emptyList(); showEvents(); return }
        if (!force && now - eventsLoadedAt < EVENTS_REFRESH_MS) { showEvents(); return }
        eventsLoadedAt = now
        val severity = eventsSeverity
        h.events(config.systemId, severity, Long.MAX_VALUE, eventsLimit + 1) { list ->
            if (disposed || severity != eventsSeverity) return@events
            events = list
            showEvents()
        }
    }

    private fun showEvents() {
        val format = SimpleDateFormat("d MMM, HH:mm", Locale("ru"))
        val shown = events.take(eventsLimit)
        rows(Tab.EVENTS, buildList {
            if (shown.isEmpty()) add(Row(ROW_NOTE, if (state?.demo == true) "Событий нет." else "Событий пока нет. Здесь появятся отключения сети, аварии, команды и действия автоматики.", EnergyFlowView.SECONDARY, "ev_none"))
            shown.forEach { e ->
                val duration = e.endTs?.let { " · длилось ${EnergyText.lasting(it - e.ts)}" } ?: if (e.episode.isNotEmpty()) " · ещё длится" else ""
                add(Row(ROW_PAIR, format.format(Date(e.ts)), e.title + duration, when (e.severity) { 2 -> EnergyFlowView.RED; 1 -> EnergyFlowView.AMBER; else -> EnergyFlowView.TEXT }, "ev_${e.id}_${e.endTs}"))
                if (e.detail.isNotBlank()) add(Row(ROW_NOTE, e.detail, EnergyFlowView.SECONDARY, "ev_d_${e.id}"))
            }
            if (events.size > eventsLimit) add(Row(ROW_BUTTON, "Показать ещё", key = "ev_more_$eventsLimit", action = { eventsLimit += EVENTS_PAGE; loadEvents(force = true) }))
        })
    }

    /** Что-то изменилось помимо показаний (команда, прогноз, новое событие): обновить открытую вкладку. */
    fun refresh() {
        if (disposed) return
        if (tab == Tab.EVENTS) loadEvents(force = true) else show()
    }

    // ---- Оформление ----

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        body.draw(canvas, rect, dp(DuskTile.RADIUS_DP.toInt()).toFloat())
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onTouch?.invoke()
        return super.dispatchTouchEvent(event)
    }

    /** Вся карточка — своя область касаний: нажатие внутри не сворачивает её (закрытие — крестиком или касанием снаружи). */
    override fun interactiveAt(windowX: Float, windowY: Float): Boolean {
        val location = IntArray(2)
        getLocationInWindow(location)
        return windowX >= location[0] && windowX <= location[0] + width * scaleX && windowY >= location[1] && windowY <= location[1] + height * scaleY
    }

    override fun dispose() {
        disposed = true
        onTouch = null; onClose = null; onCommand = null; onStopAutomation = null; onResetLearning = null; onClearHistory = null; onExport = null; onTab = null
        graph.onTouch = null
        flow.setOnTouchListener(null)
    }

    private fun dp(value: Int) = (value * density).toInt()

    private fun text(value: String, sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = DuskTile.font(context, if (bold) 600 else 400)
    }

    private fun chip(label: String, tag: String, action: () -> Unit) = text(label, 15f, EnergyFlowView.TEXT, bold = true).apply {
        this.tag = tag
        gravity = Gravity.CENTER
        minWidth = dp(48)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
        paintChip(this, false)
    }

    private fun paintChip(view: TextView, selected: Boolean) {
        // Без смены выбора фон не пересоздаётся: иначе каждое обновление данных будило бы перерисовку и спецвозможности.
        if (view.background != null && view.isSelected == selected) return
        view.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            // «Сумерки»: выбранная вкладка/период — бирюза элементов управления, остальные — графитовые «таблетки».
            setColor(if (selected) 0x3326C6DA else 0xFF1C2024.toInt())
            setStroke(dp(1), if (selected) DuskTile.ACCENT else DuskTile.HAIRLINE)
        }
        view.isSelected = selected
    }

    companion object {
        private const val ROW_HEADER = 0
        private const val ROW_PAIR = 1
        private const val ROW_NOTE = 2
        private const val ROW_BUTTON = 3
        private const val ROW_NUMBER = 4
        const val GRAPH_POINTS = 240
        const val STATS_REFRESH_MS = 60_000L
        const val EVENTS_REFRESH_MS = 20_000L
        const val EVENTS_PAGE = 60
        val STAT_GROUPS = linkedMapOf("power" to "Мощность", "soc" to "Заряд", "voltage" to "Напряжение", "frequency" to "Частота")
        val SERIES_OF = mapOf(
            "power" to listOf(EnergyRecorder.PV to EnergyFlowView.SUN, EnergyRecorder.HOUSE to EnergyFlowView.HOME, EnergyRecorder.GRID to EnergyFlowView.GRID,
                EnergyRecorder.BATTERY to 0xFFB3A4E6.toInt()),
            "soc" to listOf(EnergyRecorder.SOC to EnergyFlowView.BATTERY),
            "voltage" to listOf(EnergyRecorder.GRID_V to EnergyFlowView.GRID, EnergyRecorder.HOUSE_V to EnergyFlowView.HOME),
            "frequency" to listOf(EnergyRecorder.GRID_HZ to EnergyFlowView.GRID))
        private val DEMO_TODAY = mapOf(EnergyRecorder.E_PV to 14.6, EnergyRecorder.E_HOUSE to 11.2, EnergyRecorder.E_IMPORT to 1.8, EnergyRecorder.E_EXPORT to 0.0,
            EnergyRecorder.E_CHARGE to 6.4, EnergyRecorder.E_DISCHARGE to 3.1)
        /** Выдуманные события демонстрации: время — «столько мс назад». */
        private val DEMO_EVENTS = listOf(
            EnergyStore.Event(1, 25 * 60_000L, "grid_back", 0, "Внешняя сеть вернулась", "", "", null),
            EnergyStore.Event(2, 72 * 60_000L, "grid_lost", 2, "Внешняя сеть пропала", "Работаем от батареи", "demo", 25 * 60_000L),
            EnergyStore.Event(3, 5 * 3_600_000L, "soc_low", 1, "Низкий заряд АКБ", "29%", "", null),
            EnergyStore.Event(4, 26 * 3_600_000L, "command", 0, "Приоритет питания: Солнце → АКБ → Сеть — выполнено", "вручную", "", null))
    }
}
