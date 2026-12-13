package com.example.smarthomedashboard

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import org.json.JSONObject
import org.json.JSONException
import java.io.IOException
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : PinProtectedActivity() {

    private lateinit var etHaLocalHost: EditText
    private lateinit var etHaRemoteHost: EditText
    private lateinit var cbAllowInsecureRemote: CompoundButton
    private lateinit var etHaToken: EditText
    private lateinit var tvHaTokenStatus: TextView
    private var haTokens: HaTokenAccess? = null
    private var tokenRequest = 0
    private fun tokens() = haTokens ?: HaTokenAccess.create(this).also { haTokens = it }
    private lateinit var tvHaConnectionStatus: TextView
    private lateinit var etAdminPin: EditText
    private lateinit var etPinSessionMinutes: EditText
    private lateinit var etScreenTimeout: EditText
    private lateinit var rgTempUnit: RadioGroup
    private lateinit var tvMotionSensor: TextView
    private lateinit var btnSelectMotionSensor: Button
    private lateinit var btnClearMotionSensor: Button
    private lateinit var cbKioskMode: CompoundButton
    private lateinit var cbUseYandexWeather: CompoundButton
    private lateinit var etYandexApiKey: EditText
    private lateinit var tvYandexKeyStatus: TextView
    private var weatherKeys: WeatherKeyAccess? = null
    private fun weatherAccess() = weatherKeys ?: WeatherKeyAccess.create(this).also { weatherKeys = it }
    private var weatherRequest = 0
    private var weatherRevision = -1L
    private var weatherLoading = false
    private var weatherConfigurationLoaded = false
    /** Идёт чтение настроек Яндекса; сохранение в это время откладывается до его окончания. */
    private var weatherReading = false
    private var saveAfterWeatherRead = false

    /**
     * Откуда запущено сохранение «Соединений»: от этого зависит, что делать при неудаче (0.9.2, этап 4).
     * Раньше неудача при выходе или при адресе из импорта лишь писала строку статуса, и «Сохранить» повторялось по кругу.
     */
    private enum class SaveFlow { NORMAL, LEAVING, IMPORT_ADDRESS }
    private var saveFlow = SaveFlow.NORMAL
    private var weatherFormConfiguration: WeatherKeyAccess.Configuration? = null
    private lateinit var etYandexLat: EditText
    private lateinit var etYandexLon: EditText
    private lateinit var btnExport: Button
    private lateinit var btnImport: Button
    private lateinit var btnSave: Button
    private var btnSaveWeather: Button? = null
    /** Пробное подключение к новому адресу/токену до сохранения; без переподключений. */
    private var probe: HomeAssistantWebSocket? = null
    private var probeAttempt = 0
    private val probeHandler = Handler(Looper.getMainLooper())
    private var settingsRail: SettingsHub.RailList? = null
    private var section = 0
    private val sectionIds = intArrayOf(R.id.sectionConnections, R.id.sectionScreen, R.id.sectionSecurity,
        R.id.sectionDevice, R.id.sectionAbout)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etHaLocalHost = findViewById(R.id.etHaLocalHost)
        etHaRemoteHost = findViewById(R.id.etHaRemoteHost)
        cbAllowInsecureRemote = findViewById(R.id.cbAllowInsecureRemote)
        etHaToken = findViewById(R.id.etHaToken)
        tvHaTokenStatus = findViewById(R.id.tvHaTokenStatus)
        tvHaConnectionStatus = findViewById(R.id.tvHaConnectionStatus)
        etAdminPin = findViewById(R.id.etAdminPin)
        etPinSessionMinutes = findViewById(R.id.etPinSessionMinutes)
        etScreenTimeout = findViewById(R.id.etScreenTimeout)
        rgTempUnit = findViewById(R.id.rgTempUnit)
        tvMotionSensor = findViewById(R.id.tvMotionSensor)
        btnSelectMotionSensor = findViewById(R.id.btnSelectMotionSensor)
        btnClearMotionSensor = findViewById(R.id.btnClearMotionSensor)
        cbKioskMode = findViewById(R.id.cbKioskMode)
        cbUseYandexWeather = findViewById(R.id.cbUseYandexWeather)
        etYandexApiKey = findViewById(R.id.etYandexApiKey)
        tvYandexKeyStatus = findViewById(R.id.tvYandexKeyStatus)
        etYandexLat = findViewById(R.id.etYandexLat)
        etYandexLon = findViewById(R.id.etYandexLon)
        btnExport = findViewById(R.id.btnExport)
        btnImport = findViewById(R.id.btnImport)
        btnSave = findViewById(R.id.btnSave)
        btnSaveWeather = findViewById(R.id.btnSaveWeather)

        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)

        etHaLocalHost.setText(prefs.getString("ha_local_host", ""))
        etHaRemoteHost.setText(prefs.getString("ha_remote_host", ""))
        cbAllowInsecureRemote.isChecked = prefs.getBoolean(HomeAssistantAddress.PREF_ALLOW_INSECURE_REMOTE, false)
        prepareTransportWarning()
        prepareTokenInput()
        loadHaTokenStatus()
        tvHaConnectionStatus.text = "Статус: ${prefs.getString("ha_connection_status", "Не подключено")}"
        etAdminPin.text.clear()
        etAdminPin.isSaveEnabled=false
        etAdminPin.isSaveFromParentEnabled=false
        etAdminPin.excludeFromAutofill()
        etAdminPin.isFocusable=false
        etAdminPin.hint="Управление PIN и восстановлением"
        etAdminPin.setOnClickListener { PinSecurityUi.manage(this) }
        etPinSessionMinutes.setText(prefs.getInt("pin_session_minutes", 60)
            .coerceIn(PinSecurityUi.MIN_SESSION_MINUTES, PinSecurityUi.MAX_SESSION_MINUTES).toString())
        
        val motionSensorId = prefs.getString("motion_sensor_id", "")
        tvMotionSensor.text = if (motionSensorId.isNullOrEmpty()) "Датчик движения: Не выбран" else "Датчик: $motionSensorId"
        etScreenTimeout.setText(prefs.getInt("screen_timeout_minutes", 5).toString())
        findViewById<CompoundButton?>(R.id.cbMotionEnabled)?.isChecked = prefs.getBoolean(MainActivity.PREF_MOTION_ENABLED, true)
        findViewById<EditText?>(R.id.etHomeTimeout)?.setText(prefs.getInt(MainActivity.PREF_HOME_SECONDS, 60).toString())

        prepareWeatherInput()
        loadWeatherConfiguration()

        cbKioskMode.isChecked = prefs.getBoolean("kiosk_mode", false)
        findViewById<CompoundButton?>(R.id.cbModernHaptics)?.isChecked = prefs.getBoolean(ModernHaptics.PREF, true)

        val tempUnit = prefs.getString("temp_unit", "C") ?: "C"
        if (tempUnit == "F") {
            findViewById<RadioButton>(R.id.rbFahrenheit).isChecked = true
        } else {
            findViewById<RadioButton>(R.id.rbCelsius).isChecked = true
        }

        btnSave.setOnClickListener { saveConnections() }
        btnSaveWeather?.setOnClickListener { saveWeatherOnly() }
        findViewById<Button?>(R.id.btnHaFind)?.setOnClickListener { findServer() }
        findViewById<Button?>(R.id.btnHaLogin)?.setOnClickListener { signIn() }
        applyImmediately()

        btnSelectMotionSensor.setOnClickListener {
            val intent = Intent(this, SensorPickerActivity::class.java)
            startActivityForResult(intent, REQUEST_SELECT_MOTION_SENSOR)
        }

        btnClearMotionSensor.setOnClickListener {
            prefs.edit { remove("motion_sensor_id") }
            tvMotionSensor.text = "Датчик движения: Не выбран"
            Toast.makeText(this, "Датчик удален", Toast.LENGTH_SHORT).show()
        }

        btnExport.setOnClickListener { exportConfig() }
        btnImport.setOnClickListener { importConfig() }
        findViewById<Button?>(R.id.btnCopyOut)?.setOnClickListener { startActivity(android.content.Intent(this, CopyOutActivity::class.java)) }
        findViewById<Button>(R.id.btnHelp).setOnClickListener { UserHints.showWelcome(this) }
        findViewById<Button>(R.id.btnRestoreHints).setOnClickListener {
            UserHints.restoreAll(this)
            updateRestoreHintsButton()
            Toast.makeText(this, "Подсказки снова будут показываться", Toast.LENGTH_SHORT).show()
        }
        updateRestoreHintsButton()
        setupHomeScreenMode()

        findViewById<TextView>(R.id.tvAppVersion).text = versionText()
        setupUpdates()
        setupBackups()
        findViewById<Button?>(R.id.btnEndAdmin)?.setOnClickListener {
            if (!pinEnabled) {
                Toast.makeText(this, "PIN отключён — админ-режим не используется", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            PinSecurityUi.session.revoke()
            Toast.makeText(this, "Админ-режим завершён. Следующее изменение попросит PIN", Toast.LENGTH_LONG).show()
        }
        setupNavigation(savedInstanceState?.getInt(STATE_SECTION) ?: intent.getIntExtra(EXTRA_SECTION, 0))

        findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar).setNavigationOnClickListener { leave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave()
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SECTION, section)
    }

    /**
     * Левое меню — общее меню настроек «Сумерки» ([SettingsHub]): разделы этого экрана и отдельные экраны
     * («Голос», «Калитки и ворота», «Планшет», «Сбои») одним списком. В книжной ориентации — узкая полоса.
     */
    private fun setupNavigation(initial: Int) {
        val scroll = findViewById<android.widget.ScrollView?>(R.id.settingsNavScroll) ?: return
        val compact = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        if (compact) scroll.layoutParams.width = resources.getDimensionPixelSize(R.dimen.modern_nav_width_compact)
        scroll.removeAllViews()
        val rail = SettingsHub.railList(this, SettingsHub.pageForSection(initial)?.key ?: "connections", ::showSection)
        rail.id = R.id.settingsNav
        settingsRail = rail
        scroll.addView(rail)
        SettingsHub.keepRailScroll(this, scroll)
        // Открыты с отдельного экрана меню: свечение начинается с его цвета и перетекает в цвет раздела.
        fromPage(intent)?.let { ModernBackdrop.of(this)?.setHue(ModernUi.color(this, it.hue), animate = false); sectionShownOnce = true }
        showSection(initial.coerceIn(sectionIds.indices))
    }

    private fun fromPage(intent: Intent?) =
        intent?.getStringExtra(SettingsHub.EXTRA_FROM_KEY)?.let { k -> SettingsHub.pages.firstOrNull { it.key == k } }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Возврат из отдельного экрана меню (SettingsHub) в нужный раздел: бегунок скользит с пункта того экрана,
        // свечение перетекает с его цвета.
        if (intent.hasExtra(EXTRA_SECTION)) {
            fromPage(intent)?.let { from ->
                settingsRail?.moveTo(SettingsHub.pages.indexOf(from), animate = false)
                ModernBackdrop.of(this)?.setHue(ModernUi.color(this, from.hue), animate = false)
            }
            showSection(intent.getIntExtra(EXTRA_SECTION, section).coerceIn(sectionIds.indices))
        }
    }

    private fun showSection(index: Int) {
        val animate = sectionShownOnce
        section = index
        sectionIds.forEachIndexed { i, id -> findViewById<View?>(id)?.visibility = if (i == index) View.VISIBLE else View.GONE }
        findViewById<android.widget.ScrollView?>(R.id.settingsScroll)?.let { scroll ->
            scroll.scrollTo(0, 0)
            // «Мягкая смена»: новый раздел проявляется с лёгким подъёмом, а не появляется скачком.
            if (animate) scroll.getChildAt(0)?.let { SettingsHub.reveal(it) }
        }
        val page = SettingsHub.pageForSection(index) ?: return
        settingsRail?.let { SettingsHub.select(this, it, page.key, animate) }
        // Заголовок раздела и цвет свечения: у каждого раздела свой, чтобы сразу было видно, где вы.
        val hue = ModernUi.color(this, page.hue)
        findViewById<TextView?>(R.id.settingsHeading)?.text = page.title
        findViewById<TextView?>(R.id.settingsSubheading)?.text = page.subtitle
        findViewById<android.widget.ImageView?>(R.id.settingsHeadingIcon)?.setImageDrawable(ModernUi.iconTile(this, page.icon, hue, 52))
        ModernBackdrop.of(this)?.setHue(hue, animate = sectionShownOnce, context = this)
        sectionShownOnce = true
    }

    private var sectionShownOnce = false

    private fun setupBackups() {
        updateBackupStatus()
        findViewById<Button?>(R.id.btnBackupRestore)?.setOnClickListener { chooseCopyToRestore() }
        findViewById<Button?>(R.id.btnStarterUndo)?.apply {
            visibility = if (StarterTiles.untouched(this@SettingsActivity)) View.VISIBLE else View.GONE
            setOnClickListener { confirmStarterUndo() }
        }
        findViewById<Button?>(R.id.btnPowerHistoryRestore)?.setOnClickListener { choosePowerHistoryCopy() }
        findViewById<Button?>(R.id.btnBackupFolder)?.setOnClickListener {
            pickFile(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), REQUEST_BACKUP_FOLDER)
        }
        findViewById<Button?>(R.id.btnBackupNow)?.setOnClickListener { button ->
            if (!isPinAccessAllowed()) return@setOnClickListener
            button.isEnabled = false
            lifecycleScope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    // Заодно — копия истории мощности: та же папка, тот же порядок, что ночью.
                    AutoBackup.run(applicationContext).also { runCatching { PowerHistoryBackup.run(applicationContext) } }
                }
                button.isEnabled = true
                updateBackupStatus()
                Toast.makeText(this@SettingsActivity, when (outcome) {
                    AutoBackup.Outcome.CREATED -> "Копия создана"
                    AutoBackup.Outcome.UNCHANGED -> "Изменений нет — последняя копия актуальна"
                    AutoBackup.Outcome.FAILED -> "Не удалось записать копию; прежние копии сохранены"
                    AutoBackup.Outcome.DAMAGED -> "Плитки повреждены — копия не создана, прежние копии сохранены"
                }, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Канал и ручная проверка обновлений; установка — следующим этапом. */
    private fun setupUpdates() {
        updateUpdateStatus()
        val group = findViewById<RadioGroup?>(R.id.rgUpdateChannel) ?: return
        group.check(if (AppUpdater.channel(this) == UpdateChannel.TEST) R.id.rbUpdateTest else R.id.rbUpdateStable)
        group.setOnCheckedChangeListener { _, id ->
            val chosen = if (id == R.id.rbUpdateTest) UpdateChannel.TEST else UpdateChannel.STABLE
            if (chosen == AppUpdater.channel(this)) return@setOnCheckedChangeListener
            if (!isPinAccessAllowed()) {
                group.check(if (AppUpdater.channel(this) == UpdateChannel.TEST) R.id.rbUpdateTest else R.id.rbUpdateStable)
                return@setOnCheckedChangeListener
            }
            AppUpdater.setChannel(this, chosen)
            checkUpdatesNow()
        }
        findViewById<Button?>(R.id.btnCheckUpdates)?.setOnClickListener {
            if (isPinAccessAllowed()) checkUpdatesNow()
        }
        findViewById<Button?>(R.id.btnInstallUpdate)?.setOnClickListener {
            if (requireAdmin()) UpdateInstallUi.start(this) { updateUpdateStatus() }
        }
        findViewById<Button?>(R.id.btnUpdateLog)?.setOnClickListener { UpdateInstallUi.showLog(this) }
        findViewById<Button?>(R.id.btnSupport)?.setOnClickListener { startActivity(Intent(this, SupportActivity::class.java)) }
        findViewById<CompoundButton?>(R.id.cbNightInstall)?.let { night ->
            night.isChecked = UpdateInstaller.nightEnabled(this)
            if (!UpdateInstaller.silentSupported()) {
                night.isEnabled = false
                findViewById<TextView?>(R.id.tvNightInstallHint)?.text = "Недоступно: тихая установка работает с Android 12."
            }
            night.setOnCheckedChangeListener { button, checked ->
                if (checked == UpdateInstaller.nightEnabled(this)) return@setOnCheckedChangeListener
                if (isPinAccessAllowed()) UpdateInstaller.setNightEnabled(this, checked) else button.isChecked = !checked
            }
        }
    }

    private fun checkUpdatesNow() {
        val button = findViewById<Button?>(R.id.btnCheckUpdates)
        button?.isEnabled = false
        findViewById<TextView?>(R.id.tvUpdateStatus)?.text = "Проверка обновлений…"
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { AppUpdater.check(applicationContext, manual = true) }
            button?.isEnabled = true
            updateUpdateStatus()
        }
    }

    private fun updateUpdateStatus() {
        findViewById<TextView?>(R.id.tvUpdateStatus)?.text =
            "Канал: ${AppUpdater.channel(this).label} · ${AppUpdater.statusText(this).second}"
        findViewById<View?>(R.id.btnInstallUpdate)?.visibility =
            if (AppUpdater.status(this).state == AppUpdater.State.READY) View.VISIBLE else View.GONE
        findViewById<TextView?>(R.id.tvUpdateInstall)?.let { line ->
            val text = UpdateInstaller.statusLine(this)
            line.text = text.orEmpty()
            line.visibility = if (text == null) View.GONE else View.VISIBLE
        }
    }

    /** Восстановление из автокопии или копии «перед обновлением»: выбор → подтверждение → тот же путь, что импорт файла. */
    private fun chooseCopyToRestore() {
        if (!requireAdmin()) return
        lifecycleScope.launch {
            val copies = withContext(Dispatchers.IO) { AutoBackup.restorableCopies(applicationContext) }
            if (isFinishing || isDestroyed) return@launch
            if (copies.isEmpty()) {
                AlertDialog.Builder(this@SettingsActivity).setTitle("Копий нет")
                    .setMessage("Автокопий на планшете не найдено. Можно восстановить настройки из файла.")
                    .setPositiveButton("Импорт из файла") { _, _ -> importConfig() }
                    .setNegativeButton("Отмена", null).show()
                return@launch
            }
            AlertDialog.Builder(this@SettingsActivity).setTitle("Восстановить из копии")
                .setItems(copies.map { it.label }.toTypedArray()) { _, index -> confirmRestore(copies[index]) }
                .setNegativeButton("Отмена", null).show()
        }
    }

    private fun confirmStarterUndo() {
        if (!requireAdmin()) return
        ModernUi.dangerDialog(this, "Убрать предложенные плитки?",
            "Плитки и проходы, которые создал мастер первой настройки, будут убраны; панель перезапустится. Настройки, вход и " +
                "устройства Home Assistant не меняются.", "Убрать") {
            if (!requireAdmin()) return@dangerDialog
            if (StarterTiles.undo(this)) restartAfterImport()
            else Toast.makeText(this, "Панель уже изменили — плитки не тронуты", Toast.LENGTH_LONG).show()
        }.show()
    }

    private fun confirmRestore(copy: AutoBackup.Copy) {
        ModernUi.dangerDialog(this, "Восстановить настройки?",
            "${copy.label}\n\nПлитки и настройки панели будут заменены содержимым копии; панель перезапустится. " +
                "Токен Home Assistant, ключ Яндекса и PIN не меняются. Другой адрес HA из копии применяется только " +
                "по вашему согласию и после проверки подключения.", "Восстановить") {
            if (!requireAdmin()) return@dangerDialog
            lifecycleScope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching { copy.store.read(copy.name)?.also { ConfigImport.parse(it) } }.getOrNull()
                }
                if (isFinishing || isDestroyed) return@launch
                if (text == null) {
                    Toast.makeText(this@SettingsActivity, "Не удалось прочитать копию", Toast.LENGTH_LONG).show()
                    return@launch
                }
                val backup = withContext(Dispatchers.IO) {
                    AutoBackup.run(applicationContext, protect = copy.name)
                }
                if (isFinishing || isDestroyed || !requireAdmin()) return@launch
                // Повреждённые плитки не копируем, но разрешаем восстановить из исправной копии.
                if (backup == AutoBackup.Outcome.FAILED) {
                    Toast.makeText(this@SettingsActivity, "Не удалось сохранить текущие настройки. Восстановление отменено", Toast.LENGTH_LONG).show()
                    return@launch
                }
                importText(text)
            }
        }.show()
    }

    /** Применение текста настроек (файл или копия). Неверный формат — сообщение, ничего не записывается. */
    private fun importText(text: String) {
        try {
            val outcome = ConfigImport.apply(this, ConfigImport.parse(text))
            refreshFormAfterImport()
            val message = if (outcome.skipped) {
                "Настройки импортированы. Данные доступа, PIN и другие неподдерживаемые поля пропущены."
            } else {
                "Конфиг успешно импортирован."
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            if (outcome.local != null || outcome.remote != null) {
                offerImportedAddress(outcome.local.orEmpty(), outcome.remote.orEmpty())
                return
            }
        } catch (e: ConfigImport.WriteFailure) {
            Toast.makeText(this, e.userMessage, Toast.LENGTH_LONG).show()
            return
        } catch (e: Exception) {
            if (e !is JSONException && e !is IllegalArgumentException) throw e
            // Сообщение парсера может содержать секрет из старого файла, поэтому его не показываем.
            Toast.makeText(this, "Не удалось импортировать файл: проверьте формат настроек", Toast.LENGTH_LONG).show()
            return
        }
        restartAfterImport()
    }

    private fun updateBackupStatus() {
        val place = if (getSharedPreferences("dashboard_prefs", MODE_PRIVATE).getString(AutoBackup.PREF_TREE, null) != null)
            "в выбранной папке" else "внутри приложения (выберите папку, чтобы копии пережили удаление)"
        findViewById<TextView?>(R.id.tvBackupStatus)?.text = "${AutoBackup.statusText(this).second} · $place"
        findViewById<TextView?>(R.id.tvPowerBackupStatus)?.text = PowerHistoryBackup.statusText(this)
    }

    /**
     * Восстановление истории мощности — отдельно от настроек: выбор копии → проверка файла и перечень
     * датчиков → подтверждение → добавление без перезаписи имеющихся данных.
     */
    private fun choosePowerHistoryCopy() {
        if (!requireAdmin()) return
        val store = AutoBackup.store(applicationContext)
        lifecycleScope.launch {
            val copies = withContext(Dispatchers.IO) { PowerHistoryBackup.copies(store) }
            if (isFinishing || isDestroyed) return@launch
            if (copies.isEmpty()) {
                Toast.makeText(this@SettingsActivity, "Копий истории мощности не найдено", Toast.LENGTH_LONG).show()
                return@launch
            }
            AlertDialog.Builder(this@SettingsActivity).setTitle("Восстановить историю мощности")
                .setItems(copies.map(PowerHistoryBackup::label).toTypedArray()) { _, index -> confirmPowerHistory(store, copies[index]) }
                .setNegativeButton("Отмена", null).show()
        }
    }

    private fun confirmPowerHistory(store: AutoBackup.Store, name: String) {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) { PowerHistoryBackup.summary(store, name) }
            if (isFinishing || isDestroyed) return@launch
            if (summary == null) {
                Toast.makeText(this@SettingsActivity, "Копия повреждена или другого формата — ничего не изменено", Toast.LENGTH_LONG).show()
                return@launch
            }
            val server = PowerHistoryRecorder.get(applicationContext).instance
            val format = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale("ru"))
            val period = if (summary.from != null && summary.to != null)
                "${format.format(java.util.Date(summary.from))} — ${format.format(java.util.Date(summary.to))}" else "—"
            val sensors = summary.sources.joinToString("\n") { (instance, entity) ->
                "• $entity" + if (server != null && instance != server) " (другой сервер HA)" else ""
            }
            ModernUi.dangerDialog(this@SettingsActivity, "Восстановить историю?",
                "${PowerHistoryBackup.label(name)}\nПериод: $period\nДатчики:\n$sensors\n\n" +
                    "Записи добавляются к имеющимся; уже сохранённые и более новые данные не заменяются. " +
                    "Настройки и плитки не меняются.", "Восстановить") {
                if (!requireAdmin()) return@dangerDialog
                lifecycleScope.launch {
                    val history = PowerHistoryRecorder.get(applicationContext)
                    val added = withContext(Dispatchers.IO) { PowerHistoryBackup.restore(store, name, history.store) }
                    if (isFinishing || isDestroyed) return@launch
                    history.reloadAll()
                    Toast.makeText(this@SettingsActivity,
                        if (added == null) "Не удалось восстановить — копия повреждена" else "История восстановлена: добавлено записей $added",
                        Toast.LENGTH_LONG).show()
                }
            }.show()
        }
    }

    private fun versionText(): String = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        val build = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "Версия ${info.versionName} · сборка $build"
    } catch (_: Exception) {
        "Версия неизвестна"
    }

    /**
     * Безопасные параметры применяются сразу; адрес HA, токен и ключ погоды — только кнопкой своего блока.
     * Подключается после заполнения полей, чтобы начальные значения не записывались повторно.
     */
    private fun applyImmediately() {
        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
        fun apply(block: android.content.SharedPreferences.Editor.() -> Unit) {
            if (isPinAccessAllowed()) prefs.edit(action = block)
        }
        etScreenTimeout.addTextChangedListener(afterText {
            val minutes = it.toIntOrNull()
            if (minutes == null || minutes < 1) etScreenTimeout.error = "Не меньше 1 минуты"
            else apply { putInt("screen_timeout_minutes", minutes) }
        })
        etPinSessionMinutes.addTextChangedListener(afterText {
            val minutes = it.toIntOrNull()
            if (minutes == null || minutes !in PinSecurityUi.MIN_SESSION_MINUTES..PinSecurityUi.MAX_SESSION_MINUTES)
                etPinSessionMinutes.error = SESSION_RANGE_ERROR
            else apply { putInt("pin_session_minutes", minutes) }
        })
        findViewById<EditText?>(R.id.etHomeTimeout)?.let { field ->
            field.addTextChangedListener(afterText {
                val seconds = it.toIntOrNull()
                if (seconds == null || seconds < 10) field.error = "Не меньше 10 секунд"
                else apply { putInt(MainActivity.PREF_HOME_SECONDS, seconds) }
            })
        }
        rgTempUnit.setOnCheckedChangeListener { _, id ->
            apply { putString("temp_unit", if (id == R.id.rbFahrenheit) "F" else "C") }
        }
        cbKioskMode.setOnCheckedChangeListener { _, checked -> apply { putBoolean("kiosk_mode", checked) } }
        findViewById<CompoundButton?>(R.id.cbMotionEnabled)?.setOnCheckedChangeListener { _, checked ->
            apply { putBoolean(MainActivity.PREF_MOTION_ENABLED, checked) }
        }
        // «Голос», «Калитки и ворота» и «Планшет» — разделы общего меню слева (SettingsHub), отдельных кнопок нет.
        // Советы по камерам и планшету — первыми строками «Соединений»: их видно сразу при входе в настройки.
        findViewById<android.widget.LinearLayout?>(R.id.sectionConnections)?.let { section ->
            // «Камеры: есть советы» (docs/diagnostics-tz.md, решение 1) — первой строкой раздела, только когда советы есть.
            section.findViewWithTag<View>("rowCameraAdvice")?.let { section.removeView(it) }
            CameraWatch.text()?.let { text ->
                val tileId = CameraWatch.advice.first().tileId
                section.addView(ModernUi.statusRow(this, ModernUi.Status.WARNING, text).apply {
                    tag = "rowCameraAdvice"
                    isClickable = true
                    setOnClickListener {
                        startActivity(android.content.Intent(this@SettingsActivity, DoorbellEditorActivity::class.java)
                            .putExtra("tile_id", tileId).putExtra(DoorbellEditorActivity.EXTRA_DIAGNOSTICS, true))
                    }
                }, 0)
            }
            // «Планшет: есть советы» (docs/setup-tz.md, часть 4) — так же, первой строкой.
            section.findViewWithTag<View>("rowTabletAdvice")?.let { section.removeView(it) }
            TabletWatch.text()?.let { text ->
                section.addView(ModernUi.statusRow(this, ModernUi.Status.WARNING, text).apply {
                    tag = "rowTabletAdvice"
                    isClickable = true
                    setOnClickListener { startActivity(android.content.Intent(this@SettingsActivity, TabletActivity::class.java)) }
                }, 0)
            }
        }
        findViewById<CompoundButton?>(R.id.cbModernHaptics)?.setOnCheckedChangeListener { _, checked ->
            apply { putBoolean(ModernHaptics.PREF, checked) }
        }
    }

    private fun afterText(action: (String) -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) = action(s.toString().trim())
    }

    private fun haChanged(): Boolean {
        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
        return etHaLocalHost.text.toString().trim() != prefs.getString("ha_local_host", "").orEmpty().trim() ||
            etHaRemoteHost.text.toString().trim() != prefs.getString("ha_remote_host", "").orEmpty().trim() ||
            insecureRemoteAllowed() != prefs.getBoolean(HomeAssistantAddress.PREF_ALLOW_INSECURE_REMOTE, false) ||
            etHaToken.text.toString().isNotBlank()
    }

    /** Есть несохранённые данные подключения или погоды (остальное уже применено). */
    private fun hasUnsavedChanges() = haChanged() || weatherChanged()

    private fun weatherChanged(): Boolean {
        if (etYandexApiKey.text.toString().isNotBlank()) return true
        val loaded = weatherFormConfiguration ?: return false
        return etYandexLat.text.toString() != loaded.latitude || etYandexLon.text.toString() != loaded.longitude ||
            cbUseYandexWeather.isChecked != loaded.enabled
    }

    private fun leave() {
        if (!hasUnsavedChanges()) { finish(); return }
        ModernUi.leaveDialog(this, "Адрес, токен или настройки погоды ещё не записаны.",
            onSave = { saveFlow = SaveFlow.LEAVING; saveConnections() }, onDiscard = { finish() }).show()
    }

    /** Сохранение не удалось: причина видна всегда, а при выходе и импорте есть понятный следующий шаг. */
    private fun saveFailed(message: String) {
        val flow = saveFlow
        saveFlow = SaveFlow.NORMAL
        if (isFinishing || isDestroyed) return
        when (flow) {
            SaveFlow.IMPORT_ADDRESS -> {
                // Адрес из файла применяется только после успешной проверки: форма возвращается к сохранённому.
                val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
                etHaLocalHost.setText(prefs.getString(ConfigBackup.HA_LOCAL, ""))
                etHaRemoteHost.setText(prefs.getString(ConfigBackup.HA_REMOTE, ""))
                AlertDialog.Builder(this).setTitle("Адрес из файла не применён")
                    .setMessage("$message.\n\nОстаётся текущий адрес Home Assistant. Плитки и настройки из файла уже " +
                        "восстановлены — панель перезапустится.")
                    .setCancelable(false)
                    .setPositiveButton("Продолжить") { _, _ -> restartAfterImport() }
                    .show()
            }
            SaveFlow.LEAVING -> AlertDialog.Builder(this).setTitle("Не удалось сохранить")
                .setMessage(message)
                .setPositiveButton("Остаться", null)
                .setNegativeButton("Выйти без сохранения") { _, _ -> finish() }
                .show()
            SaveFlow.NORMAL -> Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    /** Сохранение прошло: после импорта — перезапуск панели с восстановленными данными, иначе выход. */
    private fun saveSucceeded() {
        val flow = saveFlow
        saveFlow = SaveFlow.NORMAL
        if (flow == SaveFlow.IMPORT_ADDRESS) restartAfterImport() else finish()
    }

    /**
     * После импорта форма показывает импортированные значения: иначе «Сохранить» записало бы поверх них
     * устаревшие значения полей, открытых до импорта. Адрес HA здесь не трогается — у него своя проверка.
     */
    private fun refreshFormAfterImport() {
        // Форма ещё не построена (импорт без экрана) — обновлять нечего.
        if (!::etPinSessionMinutes.isInitialized || !::tvYandexKeyStatus.isInitialized) return
        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
        etPinSessionMinutes.setText(prefs.getInt("pin_session_minutes", 60)
            .coerceIn(PinSecurityUi.MIN_SESSION_MINUTES, PinSecurityUi.MAX_SESSION_MINUTES).toString())
        etScreenTimeout.setText(prefs.getInt("screen_timeout_minutes", 5).toString())
        findViewById<EditText?>(R.id.etHomeTimeout)?.setText(prefs.getInt(MainActivity.PREF_HOME_SECONDS, 60).toString())
        rgTempUnit.check(if (prefs.getString("temp_unit", "C") == "F") R.id.rbFahrenheit else R.id.rbCelsius)
        cbKioskMode.isChecked = prefs.getBoolean("kiosk_mode", false)
        findViewById<CompoundButton?>(R.id.cbModernHaptics)?.isChecked = prefs.getBoolean(ModernHaptics.PREF, true)
        findViewById<CompoundButton?>(R.id.cbMotionEnabled)?.isChecked = prefs.getBoolean(MainActivity.PREF_MOTION_ENABLED, true)
        val motion = prefs.getString("motion_sensor_id", "")
        tvMotionSensor.text = if (motion.isNullOrEmpty()) "Датчик движения: Не выбран" else "Датчик: $motion"
        // Координаты и флаг Яндекса — перечитать заново (тот же путь, что при открытии экрана).
        weatherConfigurationLoaded = false
        loadWeatherConfiguration()
    }

    /**
     * Сохранение блоков «Соединения»: если адрес или токен HA изменены, сначала пробное
     * подключение (как в SetupActivity), и только после auth_ok — прежнее защищённое сохранение.
     */
    private fun saveConnections() {
        if (!isPinAccessAllowed()) return
        if (!haChanged()) { saveValidatedConnection(); return }
        val local = etHaLocalHost.text.toString().trim()
        val remote = etHaRemoteHost.text.toString().trim()
        val replacement = etHaToken.text.toString().trim()
        val hosts = listOf(local, remote).filter { it.isNotEmpty() }.distinct()
        if (hosts.isEmpty()) {
            tvHaConnectionStatus.text = "Укажите локальный или внешний адрес Home Assistant"
            saveFailed(tvHaConnectionStatus.text.toString())
            return
        }
        cancelProbe()
        val attempt = probeAttempt
        setSavePending(true)
        tvHaConnectionStatus.text = "Проверка подключения…"
        fun active() = attempt == probeAttempt && !isFinishing && !isDestroyed
        fun fail(message: String) {
            if (!active()) return
            cancelProbe()
            setSavePending(false)
            tvHaConnectionStatus.text = "$message. Прежнее подключение не изменено"
            saveFailed(tvHaConnectionStatus.text.toString())
        }
        lifecycleScope.launch {
            val stored = withContext(Dispatchers.IO) { tokens().read() }
            if (!active()) return@launch
            val token = replacement.ifEmpty { stored.value.orEmpty() }
            if (token.isBlank()) { fail(if (HaTokenAccess.isCurrent(stored)) stored.message else "Токен HA изменён"); return@launch }
            probe = HomeAssistantWebSocket(
                host = hosts.first(), token = token, alternateHosts = hosts.drop(1), autoReconnect = false,
                allowInsecureRemote = insecureRemoteAllowed(),
                onStateChanged = { _, _, _ -> },
                onConnected = {
                    if (active()) {
                        cancelProbe()
                        tvHaConnectionStatus.text = "Подключение проверено"
                        setSavePending(false)
                        saveValidatedConnection()
                    }
                },
                onDisconnected = {},
                // Ошибка одного адреса — ещё не итог: дальше пробуется второй; конец — «Ошибка: …», как в мастере (HaConnector).
                onError = { if (active()) tvHaConnectionStatus.text = it },
                onStatus = {
                    if (it.startsWith("Ошибка:")) fail(it.removePrefix("Ошибка:").trim()) else if (active()) tvHaConnectionStatus.text = it
                }
            )
            probe?.connect()
            probeHandler.postDelayed({ fail("Нет ответа от Home Assistant") }, PROBE_TIMEOUT_MS)
        }
    }

    private fun saveValidatedConnection() {
        if (saveFlow == SaveFlow.LEAVING) { saveCurrentSettings(); return }
        val local = etHaLocalHost.text.toString().trim()
        val remote = etHaRemoteHost.text.toString().trim()
        val token = etHaToken.text.toString().trim()
        val allowInsecure = insecureRemoteAllowed()
        val revision = HaTokenAccess.revision
        val request = ++tokenRequest
        setSavePending(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { if (token.isEmpty()) tokens().read() else tokens().replace(token, revision) }
            if (request != tokenRequest || isFinishing || isDestroyed || !isPinAccessAllowed()) return@launch
            setSavePending(false)
            if (!validTokenResult(result)) return@launch
            persistConnection(local, remote, allowInsecure, result)
            if (saveFlow == SaveFlow.IMPORT_ADDRESS || !weatherChanged()) saveSucceeded()
            else Toast.makeText(this@SettingsActivity, "Подключение Home Assistant сохранено", Toast.LENGTH_SHORT).show()
        }
    }

    private fun validTokenResult(result: HaTokenAccess.Result): Boolean {
        if (HaTokenAccess.isCurrent(result) && result.status in listOf(HaTokenAccess.Status.READY, HaTokenAccess.Status.ABSENT)) return true
        tvHaTokenStatus.text = if (HaTokenAccess.isCurrent(result)) result.message else "Токен HA изменён. Повторите сохранение"
        saveFailed(tvHaTokenStatus.text.toString())
        return false
    }

    private fun persistConnection(local: String, remote: String, allowInsecure: Boolean, result: HaTokenAccess.Result) {
        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
        prefs.edit {
            if (local != prefs.getString("ha_local_host", "").orEmpty().trim()) remove(HaConnector.KEY_UUID)
            putString("ha_local_host", local)
            putString("ha_remote_host", remote)
            putBoolean(HomeAssistantAddress.PREF_ALLOW_INSECURE_REMOTE, allowInsecure)
            if (result.status == HaTokenAccess.Status.READY && (local.isNotEmpty() || remote.isNotEmpty())) putBoolean(HaConnector.KEY_DONE, true)
        }
        etHaToken.text.clear()
        tvHaTokenStatus.text = result.message
    }

    /** «Найти в сети»: выбранный адрес — в поле, сохраняется только проверкой или входом. */
    private fun findServer() {
        if (!requireAdmin()) return
        val items = mutableListOf<HaFound>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        val dialog = AlertDialog.Builder(this).setTitle("Ищу Home Assistant в сети…")
            .setAdapter(adapter) { _, which -> items.getOrNull(which)?.let { picked ->
                etHaLocalHost.setText(picked.address)
                if (etHaRemoteHost.text.isBlank() && picked.external.isNotEmpty()) etHaRemoteHost.setText(picked.external)
            } }
            .setNegativeButton("Отмена", null).create()
        val search = newDiscovery(this) { found ->
            items.clear(); items.addAll(found)
            adapter.clear(); adapter.addAll(found.map { listOf(it.title, it.version, it.address).filter(String::isNotBlank).joinToString(" · ") })
            dialog.setTitle("Выберите Home Assistant")
        }
        dialog.setOnDismissListener { search.stop(); if (networkSearch?.second === search) networkSearch = null }
        dialog.show()
        search.start()
        networkSearch = dialog to search
    }
    /** Идущий поиск и его окно: экран закрылся сам (возврат на панель) — поиск останавливается с ним. */
    private var networkSearch: Pair<AlertDialog, HaDiscovery>? = null
    internal var newDiscovery: (Context, (List<HaFound>) -> Unit) -> HaDiscovery = { context, onChange -> HaDiscovery(context, onChange) }

    /** «Войти заново»: страница Home Assistant или QR; адреса — из полей, сохраняются вместе с новым доступом. */
    private fun signIn() {
        if (!requireAdmin()) return
        val local = etHaLocalHost.text.toString().trim()
        val remote = etHaRemoteHost.text.toString().trim()
        if (local.isEmpty() && remote.isEmpty()) {
            tvHaConnectionStatus.text = "Укажите локальный или внешний адрес Home Assistant"
            return
        }
        if (try { HaServer.origin(local.ifEmpty { remote }).isEmpty() } catch (_: IllegalArgumentException) { true }) {
            tvHaConnectionStatus.text = "Адрес указан неверно"
            return
        }
        startActivityForResult(HaLoginActivity.intent(this, HaConnector.Target(local, remote), ""), REQUEST_LOGIN)
    }

    private fun cancelProbe() {
        probeAttempt++
        probeHandler.removeCallbacksAndMessages(null)
        probe?.disconnect()
        probe = null
    }

    private fun setupHomeScreenMode() {
        findViewById<CompoundButton>(R.id.cbHomeScreen).setOnCheckedChangeListener { _, checked ->
            HomeScreenMode.setEnabled(this, checked)
            if (checked && !HomeScreenMode.isDefaultHome(this)) {
                Toast.makeText(this, "Выберите SmartHomeDashboard главным экраном", Toast.LENGTH_LONG).show()
                HomeScreenMode.openHomeSettings(this)
            }
            updateHomeScreenStatus()
        }
        findViewById<TextView>(R.id.tvHomeScreenStatus).setOnClickListener {
            if (HomeScreenMode.isEnabled(this) && !HomeScreenMode.isDefaultHome(this)) HomeScreenMode.openHomeSettings(this)
        }
        updateHomeScreenStatus()
    }

    /** Состояние может измениться в системных настройках, поэтому перечитываем его при возврате. */
    private fun updateHomeScreenStatus() {
        val checkBox = findViewById<CompoundButton>(R.id.cbHomeScreen) ?: return
        val enabled = HomeScreenMode.isEnabled(this)
        if (checkBox.isChecked != enabled) {
            // Программная синхронизация не должна снова открывать системный выбор.
            checkBox.setOnCheckedChangeListener(null)
            checkBox.isChecked = enabled
            setupHomeScreenMode()
            return
        }
        findViewById<TextView>(R.id.tvHomeScreenStatus).text = when {
            !enabled -> "После перезагрузки планшета и по кнопке «Домой» будет открываться панель. " +
                "Android попросит выбрать её главным экраном."
            HomeScreenMode.isDefaultHome(this) -> "Готово: панель — главный экран. Чтобы вернуть обычный рабочий стол, снимите отметку."
            else -> "Осталось выбрать SmartHomeDashboard главным экраном — нажмите здесь."
        }
    }

    private fun updateRestoreHintsButton() {
        // Кнопка активна, только когда есть что возвращать.
        findViewById<Button>(R.id.btnRestoreHints).isEnabled = UserHints.canRestore(this)
    }

    /**
     * Предупреждение и разрешение для внешнего адреса без шифрования. Локальный http — норма и молчит.
     * Разрешение видно только при таком адресе, включается через окно с объяснением риска и сохраняется
     * вместе с адресами («Проверить и сохранить»).
     */
    private fun prepareTransportWarning() {
        val warning = findViewById<TextView>(R.id.tvHaTransportWarning)
        fun update() {
            val message = HomeAssistantAddress.transportWarning(hostFields())
            warning.text = message.orEmpty()
            warning.visibility = if (message == null) View.GONE else View.VISIBLE
            cbAllowInsecureRemote.visibility = warning.visibility
        }
        etHaLocalHost.addTextChangedListener(afterText { update() })
        etHaRemoteHost.addTextChangedListener(afterText { update() })
        var confirmed = false
        cbAllowInsecureRemote.setOnCheckedChangeListener { button, checked ->
            if (!checked || confirmed) return@setOnCheckedChangeListener
            // Включение — только осознанно (касание, клавиатура, спецвозможности): до подтверждения выключено.
            button.isChecked = false
            AlertDialog.Builder(this).setTitle(R.string.insecure_remote_title)
                .setMessage(R.string.insecure_remote_message)
                .setPositiveButton(R.string.insecure_remote_allow) { _, _ ->
                    confirmed = true
                    button.isChecked = true
                    confirmed = false
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        update()
    }

    private fun hostFields() = listOf(etHaLocalHost.text.toString(), etHaRemoteHost.text.toString())

    /**
     * Разрешение действует, только пока в форме есть адрес, которому оно нужно; иначе сохраняется как false.
     * Без переключателя на экране (частичная сборка формы) — сохранённое значение, ничего не меняется.
     */
    private fun insecureRemoteAllowed(): Boolean {
        if (!::cbAllowInsecureRemote.isInitialized) return getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
            .getBoolean(HomeAssistantAddress.PREF_ALLOW_INSECURE_REMOTE, false)
        return cbAllowInsecureRemote.isChecked && hostFields().any { HomeAssistantAddress.needsInsecureConsent(it) }
    }

    private fun prepareWeatherInput() {
        etYandexApiKey.isSaveEnabled = false
        etYandexApiKey.isSaveFromParentEnabled = false
        etYandexApiKey.text.clear()
    }

    private fun setWeatherPending(pending: Boolean) {
        weatherLoading = pending
        etYandexApiKey.isEnabled = !pending
        etYandexLat.isEnabled = !pending
        etYandexLon.isEnabled = !pending
        cbUseYandexWeather.isEnabled = !pending
    }

    private fun setSavePending(pending: Boolean) {
        btnSave.isEnabled = !pending
        btnSaveWeather?.isEnabled = !pending
        etHaToken.isEnabled = !pending
        etHaLocalHost.isEnabled = !pending
        etHaRemoteHost.isEnabled = !pending
        if (::cbAllowInsecureRemote.isInitialized) cbAllowInsecureRemote.isEnabled = !pending
        setWeatherPending(pending)
    }

    private fun loadWeatherConfiguration() {
        val request = ++weatherRequest
        weatherReading = true
        setWeatherPending(true)
        tvYandexKeyStatus.text = "Чтение настроек Яндекса..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { weatherAccess().read() }
            if (request != weatherRequest || isFinishing || isDestroyed) return@launch
            weatherReading = false
            setWeatherPending(false)
            applyWeatherResult(result)
            // Отложенное сохранение — только после того, как прочитанные значения попали в форму.
            if (saveAfterWeatherRead) {
                saveAfterWeatherRead = false
                saveCurrentSettings()
            }
        }
    }

    private fun applyWeatherResult(result: WeatherKeyAccess.Result) {
        if (!WeatherKeyAccess.isCurrent(result) ||
            weatherConfigurationLoaded && result.revision != weatherRevision) {
            tvYandexKeyStatus.text = "Настройки Яндекса изменились. Откройте экран повторно"
            return
        }
        weatherRevision = result.revision
        tvYandexKeyStatus.text = result.message
        if (!weatherConfigurationLoaded && result.configuration != null) {
            etYandexLat.setText(result.configuration.latitude)
            etYandexLon.setText(result.configuration.longitude)
            cbUseYandexWeather.isChecked = result.configuration.enabled
            weatherConfigurationLoaded = true
            weatherFormConfiguration = result.configuration
        }
    }

    private fun saveWeatherOnly() {
        if (!isPinAccessAllowed() || weatherReading || weatherLoading || !weatherConfigurationLoaded) return
        val key = etYandexApiKey.text.toString().trim().takeIf { it.isNotEmpty() }
        val config = weatherDraft()
        val revision = weatherRevision
        val request = ++weatherRequest
        setSavePending(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { weatherAccess().save(key, config, revision) }
            if (request != weatherRequest || isFinishing || isDestroyed || !isPinAccessAllowed()) return@launch
            setSavePending(false)
            if (!acceptWeatherSave(result)) return@launch
            val saved = result.configuration ?: config
            etYandexLat.setText(saved.latitude)
            etYandexLon.setText(saved.longitude)
            cbUseYandexWeather.isChecked = saved.enabled
            weatherFormConfiguration = saved
            etYandexApiKey.text.clear()
            tvYandexKeyStatus.text = result.message
            Toast.makeText(this@SettingsActivity, "Настройки погоды сохранены", Toast.LENGTH_SHORT).show()
        }
    }

    private fun weatherDraft(): WeatherKeyAccess.Configuration {
        val latitude = etYandexLat.text.toString()
        val longitude = etYandexLon.text.toString()
        return WeatherKeyAccess.Configuration(
            if (latitude == weatherFormConfiguration?.latitude) latitude else latitude.trim(),
            if (longitude == weatherFormConfiguration?.longitude) longitude else longitude.trim(), cbUseYandexWeather.isChecked)
    }

    private fun acceptWeatherSave(weather: WeatherKeyAccess.Result): Boolean {
        if (weather.usable && WeatherKeyAccess.isCurrent(weather)) {
            weatherRevision = weather.revision
            return true
        }
        if (weather.status != WeatherKeyAccess.Status.STALE && WeatherKeyAccess.isCurrent(weather)) weatherRevision = weather.revision
        tvYandexKeyStatus.text = if (WeatherKeyAccess.isCurrent(weather)) weather.message else "Настройки Яндекса изменились"
        saveFailed("Погода: ${tvYandexKeyStatus.text}")
        return false
    }

    private fun saveCurrentSettings() {
        if(!isPinAccessAllowed())return
        // Чтение ещё идёт (например, после импорта) — сохранение продолжится, когда оно закончится.
        if (weatherReading) {
            saveAfterWeatherRead = true
            setSavePending(true)
            return
        }
        if (weatherLoading || !weatherConfigurationLoaded) {
            tvYandexKeyStatus.text = "Дождитесь чтения корректных настроек Яндекса"
            saveFailed("Настройки Яндекса не прочитаны: ${tvYandexKeyStatus.text}")
            return
        }
        val newWeatherKey = etYandexApiKey.text.toString().trim().takeIf { it.isNotEmpty() }
        val weatherConfiguration = weatherDraft()
        val expectedWeatherRevision = weatherRevision
        val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
        val haLocal = etHaLocalHost.text.toString().trim()
        val haRemote = etHaRemoteHost.text.toString().trim()
        val haToken = etHaToken.text.toString().trim()
        val allowInsecure = insecureRemoteAllowed()

        val sessionMinutes = etPinSessionMinutes.text.toString().toIntOrNull()
        if (sessionMinutes == null || sessionMinutes !in PinSecurityUi.MIN_SESSION_MINUTES..PinSecurityUi.MAX_SESSION_MINUTES) {
            etPinSessionMinutes.error = SESSION_RANGE_ERROR
            saveFailed("Безопасность: $SESSION_RANGE_ERROR")
            return
        }
        val screenTimeout = etScreenTimeout.text.toString().toIntOrNull() ?: 5

        val tempUnit = if (rgTempUnit.checkedRadioButtonId == R.id.rbFahrenheit) "F" else "C"

        val request = ++tokenRequest
        val revision = HaTokenAccess.revision
        setSavePending(true)
        lifecycleScope.launch {
            // Сначала погода, затем токен: токен и адрес HA пишутся вместе в конце. Раньше новый токен
            // записывался до погоды, и отказ погоды оставлял новый токен при старом адресе.
            val weather = withContext(Dispatchers.IO) {
                weatherAccess().save(newWeatherKey, weatherConfiguration, expectedWeatherRevision)
            }
            if (request != tokenRequest || isFinishing || isDestroyed || !isPinAccessAllowed()) return@launch
            if (!acceptWeatherSave(weather)) { setSavePending(false); return@launch }
            val result = withContext(Dispatchers.IO) {
                if (haToken.isEmpty()) tokens().read() else tokens().replace(haToken, revision)
            }
            if (request != tokenRequest || isFinishing || isDestroyed || !isPinAccessAllowed()) return@launch
            setSavePending(false)
            if (!validTokenResult(result)) return@launch
            persistConnection(haLocal, haRemote, allowInsecure, result)
            prefs.edit {
                putInt("pin_session_minutes", sessionMinutes)
                putInt("screen_timeout_minutes", screenTimeout)
                putString("temp_unit", tempUnit)
                putBoolean("kiosk_mode", cbKioskMode.isChecked)
                findViewById<CompoundButton?>(R.id.cbModernHaptics)?.let { putBoolean(ModernHaptics.PREF, it.isChecked) }
            }

            etYandexApiKey.text.clear()
            tvYandexKeyStatus.text = weather.message
            Toast.makeText(this@SettingsActivity, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            saveSucceeded()
        }

    }

    private fun prepareTokenInput() {
        etHaToken.isSaveEnabled = false
        etHaToken.isSaveFromParentEnabled = false
        etHaToken.text.clear()
    }

    private fun loadHaTokenStatus() {
        val request = ++tokenRequest
        tvHaTokenStatus.text = "Проверка токена HA..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { tokens().read() }
            if (request == tokenRequest && !isFinishing && !isDestroyed && HaTokenAccess.isCurrent(result)) {
                tvHaTokenStatus.text = result.message
            }
        }
    }

    override fun onPause() {
        tokenRequest++
        weatherRequest++
        // Незавершённая проверка не сохраняет адрес после ухода с экрана.
        if (probe != null) { cancelProbe(); setSavePending(false) }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if(::etAdminPin.isInitialized)etAdminPin.text.clear()
        // Возврат из системного выбора главного экрана: показываем актуальное состояние.
        if (::etAdminPin.isInitialized) updateHomeScreenStatus()
        if (::tvHaTokenStatus.isInitialized) {
            btnSave.isEnabled = true
            etHaToken.isEnabled = true
            etHaLocalHost.isEnabled = true
            etHaRemoteHost.isEnabled = true
            if (::cbAllowInsecureRemote.isInitialized) cbAllowInsecureRemote.isEnabled = true
            loadHaTokenStatus()
        }
        if (::tvYandexKeyStatus.isInitialized) loadWeatherConfiguration()
        // Возврат из настроек Android или окна установки: статус обновления мог измениться.
        updateUpdateStatus()
    }

    override fun onDestroy() {
        tokenRequest++
        weatherRequest++
        cancelProbe()
        networkSearch?.let { (dialog, search) -> search.stop(); dialog.dismiss() }
        super.onDestroy()
    }

    private fun exportConfig() {
        AlertDialog.Builder(this)
            .setTitle("Экспорт настроек")
            .setMessage("В файл входят плитки (названия и связанные устройства дома), адреса Home Assistant (локальный и " +
                "внешний), координаты погоды и настройки панели. Из файла исключены токен Home Assistant, ключ Яндекса и PIN. " +
                "Звук, телефон для напоминаний о проходе и назначение автозакрытия задаются отдельно на каждом планшете. Храните файл как личные данные: по адресам и координатам можно " +
                "найти дом." + if (ConfigBackup.hasAddressSecrets(buildExportConfig())) "\n\nВнимание: в адресах плиток или калиток есть " +
                "пароль (или ключ) — в файл он попадёт открытым текстом." else "")
            .setPositiveButton("Продолжить") { _, _ ->
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "smarthome_config.json")
                }
                pickFile(intent, 200)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun buildExportConfig(): JSONObject = ConfigBackup.build(this)

    /** Перезапуск панели после импорта, как раньше. */
    private fun restartAfterImport() {
        val restartIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        restartIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(restartIntent)
        finishAffinity()
    }

    /**
     * Другой адрес HA из файла применяется только по согласию и после успешной проверки подключения
     * (тот же путь, что «Проверить и сохранить»); при отказе остаётся текущий адрес.
     */
    private fun offerImportedAddress(local: String, remote: String) {
        AlertDialog.Builder(this).setTitle("В файле другой адрес Home Assistant")
            .setMessage("Плитки и настройки уже восстановлены. Применить адрес из файла? Он будет сохранён, " +
                "только если подключение к нему удастся.")
            .setCancelable(false)
            .setPositiveButton("Проверить и применить") { _, _ ->
                showSection(0)
                etHaLocalHost.setText(local)
                etHaRemoteHost.setText(remote)
                saveFlow = SaveFlow.IMPORT_ADDRESS
                saveConnections()
            }
            .setNegativeButton("Оставить текущий") { _, _ -> restartAfterImport() }
            .show()
    }

    private fun importConfig() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }
        pickFile(intent, 201)
    }

    /** На планшете может не быть программы выбора файлов (урезанная прошивка): сообщение вместо закрытия приложения (STAB-08). */
    private fun pickFile(intent: Intent, code: Int) {
        try { startActivityForResult(intent, code) } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "На планшете нет программы выбора файлов — установите «Файлы»", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return

        when (requestCode) {
            REQUEST_BACKUP_FOLDER -> {
                val tree = data?.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    getSharedPreferences("dashboard_prefs", MODE_PRIVATE).edit { putString(AutoBackup.PREF_TREE, tree.toString()) }
                } catch (_: SecurityException) {
                    Toast.makeText(this, "Нет доступа к этой папке", Toast.LENGTH_LONG).show()
                }
                updateBackupStatus()
            }
            REQUEST_LOGIN -> {
                val prefs = getSharedPreferences("dashboard_prefs", MODE_PRIVATE)
                etHaLocalHost.setText(prefs.getString("ha_local_host", ""))
                etHaRemoteHost.setText(prefs.getString("ha_remote_host", ""))
                etHaToken.text.clear()
                tvHaConnectionStatus.text = "Вход выполнен, подключение проверено"
            }
            REQUEST_SELECT_MOTION_SENSOR -> {
                val selected = data?.getStringArrayListExtra("selected_sensors")
                if (!selected.isNullOrEmpty()) {
                    val sensorId = selected[0]
                    getSharedPreferences("dashboard_prefs", MODE_PRIVATE).edit {
                        putString("motion_sensor_id", sensorId)
                    }
                    tvMotionSensor.text = "Датчик: $sensorId"
                }
            }
            200 -> {
                data?.data?.let { uri ->
                    try {
                        val config = buildExportConfig().toString(4)
                        val output = contentResolver.openOutputStream(uri) ?: throw IOException()
                        output.use { it.write(config.toByteArray(Charsets.UTF_8)) }
                        Toast.makeText(this, "Конфиг сохранен", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        if (e !is IOException && e !is JSONException && e !is SecurityException) throw e
                        Toast.makeText(this, "Не удалось сохранить файл настроек", Toast.LENGTH_LONG).show()
                    }
                }
            }
            201 -> {
                data?.data?.let { uri ->
                    val text = try {
                        val input = contentResolver.openInputStream(uri) ?: throw IOException()
                        ConfigImport.readText(input)
                    } catch (e: Exception) {
                        if (e !is IOException && e !is SecurityException && e !is IllegalArgumentException) throw e
                        Toast.makeText(this, "Не удалось импортировать файл: проверьте формат настроек", Toast.LENGTH_LONG).show()
                        return
                    }
                    importText(text)
                }
            }
        }
    }

    companion object {
        private const val REQUEST_SELECT_MOTION_SENSOR = 1004
        private const val REQUEST_BACKUP_FOLDER = 1005
        private const val REQUEST_LOGIN = 1006
        private const val STATE_SECTION = "settings_section"
        /** Открыть раздел по номеру (3 — «Устройство», где восстановление из копий). */
        const val EXTRA_SECTION = "settings_section_extra"
        const val SECTION_DEVICE = 3
        private const val SESSION_RANGE_ERROR = "Время сессии — от 1 до 1000 минут"
        private const val PROBE_TIMEOUT_MS = 30_000L
    }
}
