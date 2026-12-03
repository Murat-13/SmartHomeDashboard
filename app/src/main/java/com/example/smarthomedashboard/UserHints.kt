package com.example.smarthomedashboard

import android.app.AlertDialog
import android.content.Context
import android.view.View
import androidx.core.content.edit
import com.google.android.material.snackbar.Snackbar

/** Тексты подсказок для нового пользователя. Собраны в одном месте, чтобы их было просто править. */
internal object UserHints {
    const val HOW_TO_EDIT = "Панель управления — проведите двумя пальцами слева направо или нажмите полоску у левого края. " +
        "Редактирование — удерживайте палец на пустом месте 1,5 секунды"

    const val EDIT_MODE = "Режим редактирования: нажмите плитку — её настройки · удерживайте и тащите — " +
        "переместить · уголок — размер · «+» и «⚙» — в панели у левого края · пустое место — выход"

    const val WELCOME_TITLE = "Добро пожаловать!"

    val WELCOME = """
        На панели уже есть часы и погода. Всё остальное добавляете вы.

        Добавить плитку или кнопку
        Проведите двумя пальцами слева направо (или нажмите полоску у левого края) — откроется панель управления. Нажмите «+ Добавить», выберите тип плитки и устройства из Home Assistant.

        В режиме редактирования
        • нажатие на плитку — её настройки;
        • удержание и перетаскивание — переместить;
        • уголок внизу справа — изменить размер;
        • нажатие на пустое место — выйти.
        Войти в редактирование можно и удержанием пальца на пустом месте 1,5 секунды.

        Панель управления слева
        • состояние Home Assistant, интернета и резервной копии;
        • «⚙ Настройки» — адрес HA, PIN, режим киоска, затемнение экрана;
        • закрывается нажатием рядом, свайпом влево или сама через 10 секунд.

        Как пользоваться
        • кнопка включает и выключает устройство;
        • группа: короткое нажатие переключает все устройства, удержание (около полусекунды) открывает отдельные кнопки;
        • нажатие на плитку датчика или погоды показывает подробности.

        Чтобы никто случайно не изменил панель, задайте PIN в настройках.
        Подсказки на экране закрываются крестиком. Вернуть их и снова открыть эту справку можно в «⚙ Настройки» → «О приложении».
    """.trimIndent()

    /** Подсказки, которые пользователь может скрыть крестиком. */
    enum class Hint(internal val key: String) {
        HOW_TO_EDIT("hint_hidden_how_to_edit"),
        EDIT_MODE("hint_hidden_edit_mode"),
        TILE_TYPE("hint_hidden_tile_type"),
        BATTERY_MODERN_EDITOR("hint_hidden_battery_modern_editor"),
        BATTERY_MODERN_ROW("hint_hidden_battery_modern_row"),
        POWER_MODERN_EDITOR("hint_hidden_power_modern_editor"),
        HOME_CLIMATE_EDITOR("hint_hidden_home_climate_editor"),
        INVERTER_MODERN_EDITOR("hint_hidden_inverter_modern_editor"),
        DOORBELL_EDITOR("hint_hidden_doorbell_editor"),
        ENERGY_CENTER_EDITOR("hint_hidden_energy_center_editor")
    }

    /** Пользователь уже входил в редактирование: подсказка «как войти» ему не нужна. */
    const val PREF_EDIT_MODE_FOUND = "edit_mode_found"

    private fun prefs(context: Context) = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)

    fun isHidden(context: Context, hint: Hint) = prefs(context).getBoolean(hint.key, false)

    fun setHidden(context: Context, hint: Hint, hidden: Boolean) {
        prefs(context).edit { putBoolean(hint.key, hidden) }
    }

    /** Есть ли что возвращать: скрытые крестиком или уже ненужная подсказка новичка. */
    fun canRestore(context: Context): Boolean {
        val prefs = prefs(context)
        return Hint.entries.any { prefs.getBoolean(it.key, false) } || prefs.getBoolean(PREF_EDIT_MODE_FOUND, false)
    }

    /** Возвращает все подсказки, включая «как войти в редактирование». */
    fun restoreAll(context: Context) {
        prefs(context).edit {
            Hint.entries.forEach { remove(it.key) }
            putBoolean(PREF_EDIT_MODE_FOUND, false)
        }
    }

    /**
     * Скрывает подсказку и предлагает отмену, как принято в Material: случайное нажатие
     * не должно заставлять искать настройку возврата.
     */
    /** [above] — view, над которой показать Snackbar, чтобы он не закрывал нижний ряд кнопок. */
    fun hideWithUndo(anchor: View, hint: Hint, above: View? = null, refresh: () -> Unit) {
        val context = anchor.context
        setHidden(context, hint, true)
        refresh()
        undoNotice(anchor, HIDDEN_NOTICE, above) {
            setHidden(context, hint, false)
            refresh()
        }
    }

    const val HIDDEN_NOTICE = "Подсказка скрыта. Вернуть: «⚙ Настройки» → «О приложении»"

    // В JVM-тестах нет ресурсов Material для Snackbar: тест подменяет показ и сам нажимает «Отменить».
    internal var undoNotice: (anchor: View, message: String, above: View?, undo: () -> Unit) -> Unit =
        { anchor, message, above, undo ->
            val context = anchor.context
            // Вид «Сумерки»: тёмная поверхность, светлый текст, действие — бирюзой.
            Snackbar.make(anchor, message, Snackbar.LENGTH_LONG)
                .setAnchorView(above)
                .setAction("Отменить") { undo() }
                .setBackgroundTint(ModernUi.color(context, R.color.modern_surface))
                .setTextColor(ModernUi.color(context, R.color.modern_text_primary))
                .setActionTextColor(ModernUi.color(context, R.color.modern_accent))
                .show()
        }

    const val SETUP_ADDRESS = "Адрес в домашней сети, например http://192.168.1.10:8123 или " +
        "http://homeassistant.local:8123. Внешний адрес нужен, если панель будет подключаться через " +
        "интернет (Nabu Casa, DuckDNS и т. п.). Достаточно одного из двух."

    const val SETUP_TOKEN = "Где взять токен: откройте Home Assistant → ваш профиль (внизу слева) → " +
        "вкладка «Безопасность» → «Долгосрочные токены доступа» → «Создать токен». Скопируйте его сюда. " +
        "Токен хранится на планшете в зашифрованном виде."

    fun tileType(type: String): String = when (type) {
        "sensor" -> "Добавьте показания и сразу проверьте результат в предпросмотре. " +
            "Подписи, точность, подробный вид и цвет по условиям настраиваются здесь. Изменения применяются кнопкой «Сохранить»."
        "button" -> "Включает и выключает одно устройство: свет, розетку, реле. Выберите одно устройство."
        "group" -> "Одна кнопка для нескольких устройств. Нажатие переключает все сразу, удержание " +
            "1 секунду открывает отдельные кнопки. Имена и порядок задаются после первого сохранения."
        "battery" -> "Шкала заряда. Первый выбранный датчик — уровень заряда в процентах (0–100). " +
            "Строки с другими значениями — в «Расширенных настройках»."
        BatteryModernConfig.TYPE -> "Современная карточка АКБ: заряд, мощность с направлением, напряжение и подробная диагностика. " +
            "После сохранения нажмите на плитку в режиме редактирования и выберите датчики для каждого показателя."
        PowerModernConfig.TYPE -> "Электропитание: крупные напряжение и мощность, частота и подробная диагностика. " +
            "Цвет плитки задают правила напряжения. После сохранения нажмите на плитку в режиме редактирования " +
            "и выберите датчики этой линии."
        HomeClimateConfig.TYPE -> "Часы, текущая погода и температура до пяти избранных комнат в одной плитке 2:1; " +
            "по нажатию — почасовой прогноз, прогноз на 5 дней и все комнаты. После сохранения нажмите " +
            "на плитку в режиме редактирования и выберите погоду и датчики комнат. Прежние плитки часов и погоды не меняются."
        EnergyConfig.TYPE -> "Энергоцентр: вся энергосистема дома на одной плитке — есть ли сеть, сколько даёт солнце, " +
            "что с батареей и сколько тратит дом; по нажатию — обзор, управление, статистика, диагностика и события. " +
            "После сохранения нажмите на плитку в режиме редактирования и выберите датчики. Прежние плитки не меняются."
        InverterModernConfig.TYPE -> "Инвертор: откуда и куда идёт энергия — солнце, сеть, АКБ и дом, режим и аварии. " +
            "По нажатию — подробности и смена приоритета источника (под PIN). После сохранения нажмите на плитку " +
            "в режиме редактирования и выберите датчики инвертора."
        DoorbellConfig.TYPE -> "Домофон: живое видео с калитки, звонок с мелодией и голосом, окно звонка на весь экран " +
            "с кнопками «Открыть калитку», «Свет у входа» и ответами. После сохранения нажмите на плитку в режиме " +
            "редактирования и выберите камеру, кнопку звонка и остальное."
        DoorbellConfig.CAMERA_TYPE -> "Камера: живое видео, по нажатию — крупно с увеличением пальцами, запись на планшет и архив. " +
            "Подходит любая современная камера: после сохранения нажмите на плитку в режиме редактирования, введите адрес, " +
            "логин и пароль и нажмите «Найти потоки»."
        GateTileConfig.TYPE -> "Калитка или ворота: кнопка со статусом. Удержание 1 секунду — открыть, касание — все кнопки " +
            "(«Открыть», «Закрыть», «Стоп») и положение. Сами проходы настраиваются в Настройках, «Калитки и ворота»."
        "clock" -> "Часы и дата. Датчики выбирать не нужно."
        "weather" -> "Погода из Home Assistant: выберите сущность weather.* (без выбора — weather.home). " +
            "Яндекс Погоду можно включить в настройках приложения."
        else -> ""
    }

    fun showWelcome(context: Context) {
        // Главная панель — со своей темой: окно приветствия явно в стиле диалогов «Сумерки».
        AlertDialog.Builder(context, R.style.ThemeOverlay_Modern_Dialog)
            .setTitle(WELCOME_TITLE)
            .setMessage(WELCOME)
            .setPositiveButton("Понятно", null)
            .show()
    }
}
