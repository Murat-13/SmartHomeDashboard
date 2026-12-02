package com.example.smarthomedashboard

import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Общие части редакторов Modern-плиток: диалог строки, поиск сущностей по уже известным данным
 * панели (без подключения к HA), подсказки и вспомогательные Views. Черновик и запись — у экрана.
 */
internal class ModernEditorKit(
    private val activity: PinProtectedActivity,
    private val model: () -> MainUiState
) {
    private val dialogs = linkedSetOf<AlertDialog>()
    var cachedEntities: Map<String, String> = emptyMap()
        private set
    var openRowDialog: AlertDialog? = null
        private set
    var openPicker: AlertDialog? = null
        private set

    fun loadCachedEntities() {
        activity.lifecycleScope.launch {
            val cached = activity.getSharedPreferences("dashboard_prefs", android.content.Context.MODE_PRIVATE)
                .getString("cached_entities", "[]").orEmpty()
            cachedEntities = withContext(Dispatchers.Default) { parseCachedEntities(cached) }
        }
    }

    /**
     * Диалог одной строки: сущность, подпись, иконка, точность, единица, видимость, порядок.
     * [onApply] получает строку по «Готово»; удаление — только после подтверждения.
     */
    fun editRowDialog(
        row: BatteryModernConfig.Row,
        isNew: Boolean,
        onApply: (BatteryModernConfig.Row) -> Unit,
        onDelete: ((BatteryModernConfig.Row) -> Unit)?,
        onMove: ((BatteryModernConfig.Row, Int) -> Unit)?,
        allowHide: Boolean = true
    ) {
        var entityId = row.entityId
        val source = label("", 15f).apply { tag = "bm_row_source" }
        fun showSource() {
            source.text = if (entityId.isBlank()) "Источник не выбран" else "${entityName(entityId)}\n$entityId"
        }
        showSource()
        val pick = button("Выбрать сущность HA", "bm_row_pick") {
            pickEntity(entityId) { picked -> entityId = picked; showSource() }
        }
        val clear = button("Очистить источник", "bm_row_clear") { entityId = ""; showSource() }
        val labelInput = input(row.label, "Подпись").apply { tag = "bm_row_label" }
        val icons = BatteryIcons.all.entries.toList()
        val iconSpinner = ModernUi.spinner(activity).apply {
            tag = "bm_row_icon"
            adapter = whiteAdapter(icons.map { "${it.value.first}  ${it.value.second}" })
            setSelection(icons.indexOfFirst { it.key == row.icon }.coerceAtLeast(0))
        }
        val precisions = listOf<Int?>(null, 0, 1, 2, 3, 4)
        val precisionSpinner = ModernUi.spinner(activity).apply {
            tag = "bm_row_decimals"
            adapter = whiteAdapter(precisions.map { it?.let { d -> "$d знак(ов) после запятой" } ?: "Как в Home Assistant" })
            setSelection(precisions.indexOf(row.decimals).coerceAtLeast(0))
        }
        val unitInput = input(row.unit, "Пусто — единица из HA").apply { tag = "bm_row_unit" }
        val hidden = ModernUi.plainSwitch(activity, "Скрыть строку").apply {
            isChecked = row.hidden
            tag = "bm_row_hidden"
            visibility = if (allowHide) View.VISIBLE else View.GONE
        }
        fun edited() = row.copy(
            entityId = entityId,
            label = labelInput.text.toString().trim(),
            icon = icons[iconSpinner.selectedItemPosition.coerceAtLeast(0)].key,
            decimals = precisions[precisionSpinner.selectedItemPosition.coerceAtLeast(0)],
            unit = unitInput.text.toString().trim(),
            hidden = allowHide && hidden.isChecked
        )
        val rowHint = hintBar(UserHints.Hint.BATTERY_MODERN_ROW,
            "Подпись — только название строки. Выберите сущность, которая действительно показывает это значение: " +
                "приложение не подбирает датчики по названию.")
        val content = column(rowHint, source, pick, clear, label("Подпись", 14f), labelInput, label("Иконка", 14f), iconSpinner,
            label("Точность", 14f), precisionSpinner, label("Единица измерения", 14f), unitInput, hidden)
        if (!isNew && onMove != null) {
            val moves = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            moves.addView(button("▲ Выше", "bm_row_up") { onMove(edited(), -1) })
            moves.addView(button("▼ Ниже", "bm_row_down") { onMove(edited(), 1) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            content.addView(moves)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (isNew) "Новый показатель" else row.label.ifBlank { "Показатель" })
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton("Готово", null)
            .setNegativeButton("Отмена", null)
            .apply { if (!isNew && onDelete != null) setNeutralButton("Удалить", null) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val next = edited()
                if (next.label.isBlank()) { labelInput.error = "Введите подпись"; return@setOnClickListener }
                onApply(next)
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                show(AlertDialog.Builder(activity).setTitle("Удалить «${row.label}»?")
                    .setMessage("Строка исчезнет из карточки после сохранения. Отменить можно кнопкой «Отмена» редактора.")
                    .setPositiveButton("Удалить") { _, _ ->
                        onDelete?.invoke(row)
                        dialog.dismiss()
                    }
                    .setNegativeButton("Оставить", null).create())
            }
        }
        openRowDialog = dialog
        show(dialog)
    }

    /** Поиск по уже известным сущностям HA: кеш списка и текущие состояния панели. */
    fun pickEntity(current: String, onPicked: (String) -> Unit) = pickEntityWhere(current, { true }, onPicked)

    /** То же, но только сущности, подходящие под [filter] (например, только weather.*). */
    fun pickEntityWhere(current: String, filter: (String) -> Boolean, onPicked: (String) -> Unit) {
        val all = entityChoices().filter { filter(it.first) }
        val search = input("", "Поиск по названию или entity_id").apply { tag = "bm_pick_search" }
        val list = ListView(activity).apply {
            tag = "bm_pick_list"
            divider = android.graphics.drawable.ColorDrawable(ModernUi.color(activity, R.color.modern_hairline))
            dividerHeight = 1
        }
        var shown = all
        val adapter = listAdapter()
        list.adapter = adapter
        fun filter(query: String) {
            val q = query.trim().lowercase()
            shown = if (q.isEmpty()) all else all.filter { it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }
            adapter.clear()
            adapter.addAll(shown.map { (id, name) ->
                val value = model().singleStates[id]?.let { "  ·  $it" }.orEmpty()
                (if (id == current) "✓ " else "") + "$name$value\n$id"
            })
        }
        search.addTextChangedListener(watcher { filter(it) })
        filter("")
        val empty = label(if (all.isEmpty()) "Список сущностей пуст: дождитесь подключения панели к Home Assistant." else "", 14f)
        val content = column(search, empty)
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
        val dialog = AlertDialog.Builder(activity).setTitle("Сущность Home Assistant").setView(content)
            .setNegativeButton("Отмена", null).create()
        list.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            shown.getOrNull(position)?.let { onPicked(it.first) }
            dialog.dismiss()
        }
        openPicker = dialog
        show(dialog)
    }

    fun entityChoices(): List<Pair<String, String>> {
        val state = model()
        val names = LinkedHashMap<String, String>()
        cachedEntities.forEach { (id, name) -> names[id] = name }
        state.singleStates.keys.forEach { id ->
            if (id !in names) names[id] = state.entityAttributes[id]?.optString("friendly_name")?.takeIf { it.isNotBlank() } ?: id
        }
        return names.entries.map { it.key to it.value }.sortedBy { it.first }
    }

    fun entityName(id: String) = cachedEntities[id]
        ?: model().entityAttributes[id]?.optString("friendly_name")?.takeIf { it.isNotBlank() } ?: id

    fun show(dialog: AlertDialog) {
        if (activity.isFinishing || activity.isDestroyed) return
        dialogs.add(dialog)
        dialog.setOnDismissListener {
            dialogs.remove(dialog)
            if (openRowDialog === dialog) openRowDialog = null
            if (openPicker === dialog) openPicker = null
        }
        dialog.show()
    }

    fun dispose() {
        dialogs.toList().forEach { it.dismiss() }
        dialogs.clear()
    }

    /**
     * Единые действия Modern-редактора: «Удалить» слева (с подтверждением), [extra] рядом, «Отмена» и «Сохранить»
     * справа. Теги кнопок прежние, чтобы тесты и подсказки находили их как раньше.
     */
    fun footer(prefix: String, onCancel: () -> Unit, onSave: () -> Unit, extra: View? = null): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(activity, R.drawable.modern_bg_bar)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            val tileId = activity.intent.getStringExtra("tile_id")
            // С дополнительной кнопкой ширина делится поровну: на узком экране «Сохранить» не уходит за край.
            val shared = extra != null
            fun params(first: Boolean) = (if (shared) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                .apply { if (!first) marginStart = dp(if (shared) 6 else 12) }
            if (tileId != null) addView(ModernUi.dangerButton(activity, "Удалить") { confirmDelete(tileId) }
                .apply { tag = "${prefix}_delete" }, params(first = true))
            extra?.let { addView(it, params(first = tileId == null)) }
            if (!shared) addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(ModernUi.secondaryButton(activity, "Отмена", onCancel).apply { tag = "${prefix}_cancel" }, params(first = !shared))
            addView(ModernUi.primaryButton(activity, "Сохранить", onSave).apply { tag = "${prefix}_save" }, params(first = false))
        }

    /** Удаление плитки только после подтверждения; соседние плитки не меняются. */
    private fun confirmDelete(tileId: String) {
        val manager = com.example.smarthomedashboard.data.TileManager(activity)
        val title = manager.loadTiles().find { it.id == tileId }?.title.orEmpty()
        show(ModernUi.dangerDialog(activity, "Удалить плитку «$title»?", "Устройства и настройки других плиток не изменятся.",
            "Удалить") {
            if (!activity.requireAdmin()) return@dangerDialog
            manager.deleteTile(tileId)
            activity.setResult(android.app.Activity.RESULT_OK)
            activity.finish()
        })
    }

    fun hintBar(hint: UserHints.Hint, message: String): View {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(activity, R.drawable.modern_bg_hint)
            setPadding(dp(12), dp(4), dp(4), dp(4))
            tag = "bm_hint_${hint.key}"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(4); bottomMargin = dp(12) }
            visibility = if (UserHints.isHidden(activity, hint)) View.GONE else View.VISIBLE
        }
        bar.addView(ModernUi.body(activity, message).apply { setPadding(0, dp(6), 0, dp(6)) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(ImageButton(activity).apply {
            setImageDrawable(ContextCompat.getDrawable(activity, R.drawable.ic_close)?.mutate()?.apply {
                setTint(ModernUi.color(activity, R.color.modern_text_secondary))
            })
            contentDescription = "Закрыть подсказку"
            background = ContextCompat.getDrawable(activity, R.drawable.modern_bg_nav_item)
            setOnClickListener {
                UserHints.setHidden(activity, hint, true)
                bar.visibility = View.GONE
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        return bar
    }

    /**
     * Подпись в стиле Modern. Размер по-прежнему говорит, что это: крупная полужирная — шапка, полужирная —
     * заголовок карточки, 15 и больше — обычный текст, меньше — подпись поля или пояснение.
     */
    fun label(text: String, size: Float, bold: Boolean = false) = TextView(activity).apply {
        this.text = text
        setTextAppearance(when {
            bold && size >= 20f -> R.style.TextAppearance_Modern_Header
            bold -> R.style.TextAppearance_Modern_Title
            size >= 15f -> R.style.TextAppearance_Modern_Body
            size >= 14f -> R.style.TextAppearance_Modern_Secondary
            else -> R.style.TextAppearance_Modern_Caption
        })
        setPadding(0, dp(if (bold) 8 else 4), 0, dp(4))
    }

    fun input(value: String, hint: String): EditText = ModernUi.input(activity, value, hint)

    /** Кнопка-«таблетка» (как [ModernUi.secondaryButton]); тег — для тестов и подсказок. */
    fun button(text: String, tag: String, action: () -> Unit): com.google.android.material.button.MaterialButton =
        ModernUi.secondaryButton(activity, text, action).apply {
            this.tag = tag
            // Без своих параметров разметки — по ширине текста и с промежутком до соседней кнопки.
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) }
        }

    fun column(vararg views: View) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
        views.forEach { view ->
            // Поля ввода и списки — с небольшим промежутком, как в настройках.
            val params = view.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (view is EditText || view is Spinner) params.topMargin = dp(4)
            addView(view, params)
        }
    }

    /** Строки списка выбора (ListView): несколько строк в пункте, касание не меньше 48dp. */
    fun listAdapter(): ArrayAdapter<String> = ArrayAdapter(activity, R.layout.modern_spinner_dropdown_item, ArrayList<String>())

    /** Список строк в стиле Modern (имя прежнее: так его зовут все редакторы). */
    fun whiteAdapter(items: List<String>): ArrayAdapter<String> = ModernUi.adapter(activity, items)

    fun watcher(after: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = after(s.toString())
    }

    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    companion object {
        fun parseCachedEntities(json: String): Map<String, String> = try {
            val array = JSONArray(json)
            buildMap {
                repeat(array.length()) {
                    val obj = array.optJSONObject(it) ?: return@repeat
                    val id = obj.optString("entityId")
                    if (id.isNotBlank()) put(id, obj.optString("name").ifBlank { id })
                }
            }
        } catch (_: Exception) { emptyMap() }
    }
}
