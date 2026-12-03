package com.example.smarthomedashboard

import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** До Android 8 автозаполнения нет, а прямой вызов setImportantForAutofill падает с NoSuchMethodError. */
internal fun View.excludeFromAutofill() {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }
}

internal object PinSecurityUi {
    val session = PinSession { android.os.SystemClock.elapsedRealtime() }
    /** Длительность админ-сессии, решение владельца: 1–1000 минут. */
    const val MIN_SESSION_MINUTES = 1
    const val MAX_SESSION_MINUTES = 1000

    fun message(result: PinAccess.Result): String =
        when (result.status) {
            PinAccess.Status.SUCCESS -> "PIN подтверждён"
            PinAccess.Status.DISABLED -> "Защита PIN отключена"
            PinAccess.Status.WRONG -> "Неверный PIN или код восстановления"
            PinAccess.Status.WAIT -> "Повторите через ${(result.retryAfterMillis+999)/1000} сек."
            PinAccess.Status.INVALID_NEW_PIN -> "Новый PIN должен содержать 6 цифр"
            PinAccess.Status.NO_RECOVERY ->
                "Код восстановления ещё не создан. Используйте действующий PIN"
            PinAccess.Status.ERROR ->
                "Защита PIN недоступна. Доступ не предоставлен; данные не удалялись"
        }

    /** Длительность админ-сессии из настроек; повреждённое значение закрывает доступ. */
    fun sessionMinutes(context: android.content.Context): Int =
        try {
            context
                .getSharedPreferences("dashboard_prefs", 0)
                .getInt("pin_session_minutes", 60)
                .coerceIn(MIN_SESSION_MINUTES, MAX_SESSION_MINUTES)
        } catch (_: ClassCastException) {
            0
        }

    fun authorize(
        activity: AppCompatActivity,
        onSuccess: () -> Unit,
        onCancel: () -> Unit = {},
        access: PinAccess = AndroidPinAccess.create(activity),
        /** Прочитанное состояние PIN, до решения о доступе. */
        onStatus: (PinAccess.Status) -> Unit = {},
    ): kotlinx.coroutines.Job {
        return activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { access.status() }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            onStatus(result.status)
            val minutes = sessionMinutes(activity)
            when {
                result.status == PinAccess.Status.DISABLED -> onSuccess()
                result.status == PinAccess.Status.SUCCESS && session.isValid(minutes) -> onSuccess()
                result.status == PinAccess.Status.SUCCESS ||
                    result.status == PinAccess.Status.WAIT -> {
                    val dialog = PinDialog(activity, onSuccess)
                    dialog.setOnCancelListener { onCancel() }
                    dialog.show()
                }
                else -> {
                    Toast.makeText(activity, message(result), Toast.LENGTH_LONG).show()
                    onCancel()
                }
            }
        }
    }

    private fun input(activity: AppCompatActivity, hint: String, numeric: Boolean = false) =
        EditText(activity).apply {
            this.hint = hint
            // Вид поля — как у ModernUi.input: углублённое поле, Onest, касание не меньше 48dp.
            background = androidx.core.content.ContextCompat.getDrawable(activity, R.drawable.modern_bg_input)
            setTextAppearance(R.style.TextAppearance_Modern_Body)
            setHintTextColor(ModernUi.color(activity, R.color.modern_text_hint))
            minHeight = activity.resources.getDimensionPixelSize(R.dimen.modern_touch_target)
            val pad = activity.resources.getDimensionPixelSize(R.dimen.modern_space_m)
            setPadding(pad, 0, pad, 0)
            inputType =
                if (numeric) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            // Для пароля Android ставит моноширинный шрифт — возвращаем Onest.
            typeface = ModernUi.font(activity)
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            excludeFromAutofill()
            filters = arrayOf(android.text.InputFilter.LengthFilter(if (numeric) 6 else 256))
        }

    fun manage(activity: AppCompatActivity) {
        activity.lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) { AndroidPinAccess.create(activity).status() }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (
                state.status !in
                    listOf(
                        PinAccess.Status.SUCCESS,
                        PinAccess.Status.DISABLED,
                        PinAccess.Status.WAIT,
                    )
            ) {
                Toast.makeText(activity, message(state), Toast.LENGTH_LONG).show()
                return@launch
            }
            val disabled = state.status == PinAccess.Status.DISABLED
            val items =
                if (disabled) arrayOf("Включить PIN")
                else arrayOf("Изменить PIN", "Создать новый код восстановления", "Отключить PIN")
            AlertDialog.Builder(activity, R.style.ThemeOverlay_Modern_Dialog)
                .setTitle(if (disabled) "Защита отключена — можно включить PIN" else "Защита PIN")
                .setItems(items) { _, which ->
                    edit(
                        activity,
                        if (disabled) "enable" else listOf("change", "code", "disable")[which],
                    )
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    fun recover(activity: AppCompatActivity, onSuccess: () -> Unit) =
        edit(activity, "recover", onSuccess)

    private fun edit(activity: AppCompatActivity, operation: String, onSuccess: () -> Unit = {}) {
        val current =
            input(activity, if (operation == "recover") "Код восстановления" else "Действующий PIN")
        val newPin = input(activity, "Новый PIN — 6 цифр", true)
        val confirm = input(activity, "Повторите новый PIN", true)
        val fields =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val d = activity.resources.displayMetrics.density
                setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            }
        val gap = (8 * activity.resources.displayMetrics.density).toInt()
        fun add(view: android.view.View) = fields.addView(view, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = gap })
        if (operation != "enable") add(current)
        val needsNew = operation in listOf("enable", "change", "recover")
        if (needsNew) {
            add(newPin)
            add(confirm)
        }
        val status = TextView(activity).apply { setTextAppearance(R.style.TextAppearance_Modern_Caption) }
        add(status)
        val dialog =
            AlertDialog.Builder(activity, R.style.ThemeOverlay_Modern_Dialog)
                .setTitle(
                    when (operation) {
                        "recover" -> "Восстановление доступа"
                        "disable" -> "Отключить защиту PIN"
                        "code" -> "Новый код восстановления"
                        else -> "Новый PIN"
                    },
                )
                .setView(fields)
                .setPositiveButton("Подтвердить", null)
                .setNegativeButton("Отмена", null)
                .create()
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener {
                if (
                    needsNew &&
                        (newPin.text.toString() != confirm.text.toString() ||
                            !PinVerifier.validNewPin(newPin.text.toString().toCharArray()))
                ) {
                    status.text = "Введите два одинаковых PIN из 6 цифр"
                    return@setOnClickListener
                }
                val old =
                    current.text
                        .toString()
                        .let {
                            if (operation == "recover") it.trim().uppercase(java.util.Locale.ROOT)
                            else it
                        }
                        .toCharArray()
                val next = newPin.text.toString().toCharArray()
                button.isEnabled = false
                current.isEnabled = false
                newPin.isEnabled = false
                confirm.isEnabled = false
                status.text = "Проверка…"
                activity.lifecycleScope.launch {
                    val result =
                        try {
                            withContext(Dispatchers.IO) {
                                val access = AndroidPinAccess.create(activity)
                                when (operation) {
                                    "disable" -> access.disable(old)
                                    "code" -> access.replaceRecovery(old)
                                    "recover" -> access.recover(old, next)
                                    else -> access.change(old, next)
                                }
                            }
                        } finally {
                            old.fill(' ')
                            next.fill(' ')
                        }
                    if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) {
                        result.recoveryCode?.fill(' ')
                        return@launch
                    }
                    button.isEnabled = true
                    current.isEnabled = true
                    newPin.isEnabled = true
                    confirm.isEnabled = true
                    status.text = message(result)
                    if (
                        result.status == PinAccess.Status.SUCCESS ||
                            result.status == PinAccess.Status.DISABLED
                    ) {
                        session.revoke()
                        current.text.clear()
                        newPin.text.clear()
                        confirm.text.clear()
                        dialog.dismiss()
                        val code = result.recoveryCode
                        if (code != null)
                            showCode(activity, code) {
                                if (operation == "recover") {
                                    session.grant()
                                    onSuccess()
                                }
                            }
                        else onSuccess()
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            current.text.clear()
            newPin.text.clear()
            confirm.text.clear()
        }
        dialog.show()
    }

    private fun showCode(activity: AppCompatActivity, code: CharArray, onSaved: () -> Unit) {
        val text =
            TextView(activity).apply {
                text =
                    "Сохраните этот одноразовый код вне планшета. Он больше не будет показан.\n\n" +
                        String(code)
                setTextAppearance(R.style.TextAppearance_Modern_Body)
                val d = activity.resources.displayMetrics.density
                setPadding((24 * d).toInt(), (16 * d).toInt(), (24 * d).toInt(), (16 * d).toInt())
                isSaveEnabled = false
                isSaveFromParentEnabled = false
                excludeFromAutofill()
            }
        code.fill(' ')
        val dialog =
            AlertDialog.Builder(activity, R.style.ThemeOverlay_Modern_Dialog)
                .setTitle("Код восстановления")
                .setView(text)
                .setCancelable(false)
                .setPositiveButton("Я сохранил код") { _, _ ->
                    text.text = ""
                    onSaved()
                }
                .create()
        dialog.setOnDismissListener { text.text = "" }
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
