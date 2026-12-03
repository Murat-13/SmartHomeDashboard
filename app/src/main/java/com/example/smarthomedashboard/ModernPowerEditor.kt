package com.example.smarthomedashboard

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.*
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/** Черновик без доступа к сети и хранилищу плиток. Список — из общего состояния HA и кеша имён. */
internal class ModernPowerEditor(context: Context, initial: LivePowerConfig, private val onChanged: () -> Unit) : LinearLayout(context) {
    private val toggle = Switch(context).apply {
        text = "Показывать мощность"
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        thumbTintList = androidx.core.content.ContextCompat.getColorStateList(context, R.color.modern_switch_thumb)
        trackTintList = androidx.core.content.ContextCompat.getColorStateList(context, R.color.modern_switch_track)
        minHeight = context.resources.getDimensionPixelSize(R.dimen.modern_touch_target)
        isChecked = initial.enabled
    }
    private val sensor = AutoCompleteTextView(context).apply {
        hint = "Сущность мощности Home Assistant"; setText(initial.entityId); threshold = 0
        setTextAppearance(R.style.TextAppearance_Modern_Body)
        setHintTextColor(ModernUi.color(context, R.color.modern_text_hint))
        background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.modern_bg_input)
        minHeight = context.resources.getDimensionPixelSize(R.dimen.modern_touch_target)
        val pad = context.resources.getDimensionPixelSize(R.dimen.modern_space_m)
        setPadding(pad, 0, pad, 0)
        setDropDownBackgroundDrawable(android.graphics.drawable.ColorDrawable(ModernUi.color(context, R.color.modern_surface)))
        inputType = android.text.InputType.TYPE_CLASS_TEXT
        setSingleLine()
        // Свойство есть только с Android 8 (minSdk 24): без проверки — NoSuchMethodError на Android 7.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }
    private val choose: Button = ModernUi.secondaryButton(context, "Выбрать сенсор • поиск по имени или entity_id") {}
    private var state: MainUiState? = null
    private var suggestions = emptyList<Pair<String, String>>()
    var changed = false
        private set
    val config get() = LivePowerConfig(toggle.isChecked, sensor.text.toString().trim())
    private val cachedNames by lazy { runCatching {
            val raw = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE).getString("cached_entities", "[]")
            Gson().fromJson<List<HaEntity>>(raw, object : TypeToken<List<HaEntity>>() {}.type)
                .filter { it.entityId.startsWith("sensor.") }.associate { it.entityId to it.name }
        }.getOrDefault(emptyMap()) }
    init {
        orientation = VERTICAL
        val gap = context.resources.getDimensionPixelSize(R.dimen.modern_space_s)
        setPadding(0, gap, 0, gap)
        addView(ModernUi.title(context, "Потребляемая мощность"))
        addView(toggle); addView(sensor)
        addView(choose, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = gap })
        sensor.visibility = if (initial.enabled) VISIBLE else GONE
        choose.visibility = sensor.visibility
        toggle.setOnCheckedChangeListener { _, checked ->
            sensor.visibility = if (checked) VISIBLE else GONE; choose.visibility = sensor.visibility
            changed = true; onChanged()
        }
        sensor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed = true; onChanged() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        sensor.setOnItemClickListener { _, _, position, _ ->
            val label = sensor.adapter.getItem(position).toString()
            suggestions.firstOrNull { it.second == label }?.let { sensor.setText(it.first, false) }
        }
        choose.setOnClickListener { sensor.requestFocus(); (sensor.adapter as? PowerSensorAdapter)?.filter?.filter("") { sensor.showDropDown() } }
        acceptState(TileEditorPreviewSource.states?.value)
    }
    fun acceptState(next: MainUiState?) {
        state = next
        val names = cachedNames
        val ids = (names.keys + next?.singleStates.orEmpty().keys).filter { it.startsWith("sensor.") }.sorted()
        val options = ids.filter { id -> next?.entityAttributes?.get(id)?.let { LivePowerConfig(true, id).error(it) == null } ?: true }
            .map { id -> id to "${names[id] ?: next?.entityAttributes?.get(id)?.optString("friendly_name") ?: id} · $id" }
        if (suggestions != options) {
            suggestions = options
            sensor.setAdapter(PowerSensorAdapter(context, options.map { it.second }))
        }
    }
    fun validate(): Boolean {
        val error = config.error(state?.entityAttributes?.get(config.entityId))
        sensor.error = error
        if (error != null) sensor.requestFocus()
        return error == null
    }
    fun powerText(): String? = config.text(state?.singleStates.orEmpty(), state?.entityAttributes.orEmpty(), state?.staleEntities.orEmpty())
}

/** Поиск по любой части имени и entity_id, включая середину slug. */
internal class PowerSensorAdapter(context: Context, private val all: List<String>) :
    ArrayAdapter<String>(context, R.layout.modern_spinner_dropdown_item, all.toMutableList()) {
    private val search = object : Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val query = constraint?.toString().orEmpty().trim()
            val matches = all.filter { it.contains(query, ignoreCase = true) }
            return FilterResults().apply { values = matches; count = matches.size }
        }
        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            @Suppress("UNCHECKED_CAST") val matches = results?.values as? List<String> ?: emptyList()
            setNotifyOnChange(false); clear(); addAll(matches); notifyDataSetChanged()
        }
    }
    override fun getFilter(): Filter = search
}
