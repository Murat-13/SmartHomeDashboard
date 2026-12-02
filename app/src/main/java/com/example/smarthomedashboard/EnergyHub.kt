package com.example.smarthomedashboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Владелец «Энергоцентра» в панели (docs/energy-center.md): одна память, запись истории, оповещения, команды и
 * автоматика на энергосистему ([EnergyConfig.systemId]) — сколько бы плиток её ни показывало и на какой бы странице
 * они ни были. Живёт во ViewModel панели (переживает поворот), экранов не держит. Расчёты — в главном потоке
 * (они лёгкие), база и прогноз — на одном фоновом потоке [io]; видео и звук их не ждут.
 *
 * Демонстрация сюда не попадает: плитки в режиме «ДЕМО» не дают системе ни записи, ни оповещений, ни команд.
 */
internal class EnergyHub {
    class Plant(val id: String, zone: () -> java.util.TimeZone = { java.util.TimeZone.getDefault() }) {
        val memory = EnergyMemory()
        var config = EnergyConfig()
        /** Сутки — по поясу HA (EC-AUD-037). */
        val recorder = EnergyRecorder(zoneOffset = { zone().getOffset(it).toLong() })
        /** Хранилище: null — в порядке; иначе что случилось (не записалось, не читается) — видно в диагностике (EC-AUD-019). */
        var storageProblem: String? = null
            internal set
        /** Накопительные счётчики HA по ключам энергии: последнее показание (кВт·ч) и время. */
        internal val counters = HashMap<String, Pair<Double, Long>>()
        var estimator: EnergyBatteryEstimator? = null
        val alerts = EnergyAlertEngine()
        val automation = EnergyAutomation()
        var state: EnergyState? = null
        var telemetry: EnergyTelemetry? = null
        var nightForecast: EnergyForecast.Result? = null
        var dayForecast: EnergyForecast.Result? = null
        var advice: List<String> = emptyList()
        /** Разброс напряжений ячеек, мВ (наибольший по блокам); null — данных нет. */
        var cellDeltaMv: Double? = null
        internal var loadedFor: String? = null
        internal var processedAt = 0L
        internal var flushedAt = 0L
        internal var maintainedAt = 0L
        internal var forecastAt = 0L
        internal var estimatorSaved = -1
        internal var backfilled = false
        /** Докуда ряды были записаны до первой новой точки этого запуска (или связи): поколение → ряд → время. */
        /** Счётчик энергии показал меньше прежнего: ключ → это показание, ждёт подтверждения сброса. */
        internal val counterDrops = HashMap<String, Double>()
        internal var coveredBefore: Pair<Int, Map<String, Long?>>? = null
        /** Запрос истории для подтверждения заряда идёт: номер АКБ → начало периода. */
        internal val evidenceAsked = HashMap<Int, Long>()
        internal var outageEpisode = ""
        /** Растёт при смене сервера, настроек датчиков или удалении: опоздавшие ответы фонового потока отбрасываются. */
        internal var generation = 0
        /** Плитки этой системы настроены по-разному: история, журнал и автоматика остановлены (EC-AUD-033). */
        var conflict: String? = null
            internal set
        /** Эпоха привязки датчиков: топология и источники ролей; другая — память и обучение начинаются заново. */
        internal var mappingEpoch = ""

        /** Забыть всё, что относилось к прежнему серверу или прежним датчикам. Пишущий код уже сбросил недописанное. */
        internal fun forget() {
            memory.reset(); alerts.reset(); recorder.reset(); automation.reset(); counters.clear(); counterDrops.clear(); estimator = null; estimatorSaved = -1; evidenceAsked.clear()
            state = null; telemetry = null; nightForecast = null; dayForecast = null; advice = emptyList(); cellDeltaMv = null
            loadedFor = null; backfilled = false; outageEpisode = ""; forecastAt = 0L; maintainedAt = 0L
            generation++
        }
    }

    private val systems = LinkedHashMap<String, Plant>()
    private val entityIndex = HashMap<String, MutableSet<String>>()
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    /** Этот планшет ([deviceId]); null — панель ещё не подключила хранилище. */
    var device: String? = null
        private set
    private var store: EnergyStore? = null
    /** Фоновый поток базы и прогноза (в тестах — подмена на прямой вызов). */
    internal var io: Executor = sharedIo
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }
    internal var wallClock: () -> Long = { System.currentTimeMillis() }

    /** Ключ сервера HA ([PowerHistoryRecorder.instanceKey]): до него история и журнал не пишутся. */
    var instance: String? = null
        private set
    /** Последний опознанный сервер: возврат к нему после карантина не стирает память, другой — стирает. */
    private var lastInstance: String? = null
    /** Часовой пояс HA (из get_config); до ответа — пояс планшета. Окна правил и сутки считаются по нему. */
    var zone: java.util.TimeZone = java.util.TimeZone.getDefault()
    var inputs: () -> EnergyInputs = { NO_INPUTS }
    /** Чтение истории HA (только команды чтения): задаёт ViewModel. */
    var reader: ((String, JSONObject, (Any?) -> Unit) -> Unit)? = null
    /** Вызов службы HA (уведомление на телефон). */
    var notify: ((service: String, title: String, message: String) -> Unit)? = null
    /** Команды; создаёт ViewModel (ей принадлежит соединение). */
    var commands: EnergyCommands? = null
        set(value) {
            field = value
            value?.onChange = { systemId, control, status -> commandChanged(systemId, control, status) }
        }
    /** Системы есть, а сервер не опознан: ViewModel спрашивает get_config (без плиток «Энергоцентр» — не спрашивает). */
    var needInstance: (() -> Unit)? = null
    val needsInstance get() = systems.isNotEmpty()

    /** Что-то изменилось у системы помимо показаний (команда, прогноз, обучение): раскрытая карточка перерисовывается. */
    var onChanged: ((systemId: String) -> Unit)? = null

    private var lastConfigs: List<EnergyConfig>? = null
    private val dirty = LinkedHashSet<String>()
    private val runDirty = Runnable { dirty.toList().also { dirty.clear() }.forEach { id -> systems[id]?.let(::process) } }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (systems.isEmpty()) {
                // Систем не осталось, а команда ещё ждёт: тайм-аут всё равно наступит (EC-AUD-034).
                if (commands?.anyPending == true) { commands?.tick(); main.postDelayed(this, HEARTBEAT_MS) }
                return
            }
            systems.values.forEach(::process)
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }

    fun attach(context: Context) {
        if (app != null) return
        app = context.applicationContext
        device = deviceId(context)
    }

    private fun db(): EnergyStore? = store ?: app?.let { context -> backupBeforeUpgrade(context); EnergyStore(context).also { s -> store = s } }

    /** Предел размера базы: наибольший из заданных у систем (по умолчанию 200 МБ). */
    private fun budgetBytes(): Long = (systems.values.maxOfOrNull { it.config.history.limitMb } ?: 200) * 1_048_576L

    /**
     * Перед первым открытием базы прежней версии — копия файла рядом (`energy_center.db.v1.bak`, один раз): миграция не
     * удаляет данных, но копия позволяет вернуть исходное, если что-то пойдёт не так.
     */
    private fun backupBeforeUpgrade(context: Context) {
        try {
            val file = context.getDatabasePath(EnergyStore.DB_NAME)
            val backup = File(file.parentFile, EnergyStore.DB_NAME + ".v1.bak")
            if (!file.exists() || backup.exists()) return
            val version = android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { it.version }
            if (version in 1 until EnergyStore.VERSION) file.copyTo(backup)
        } catch (e: Exception) { Log.w(TAG, "Копия базы перед обновлением не сделана: ${e.javaClass.simpleName}") }
    }
    private fun key(system: Plant): String? = instance?.let { EnergyStore.system(it, system.id) }

    private fun system(systemId: String): Plant = systems.getOrPut(systemId) { Plant(systemId) { zone } }
    /** Память систем без живой плитки (предпросмотр до первой настройки): в запись и оповещения не попадает. */
    private val orphans = HashMap<String, EnergyMemory>()
    fun find(systemId: String): Plant? = systems[systemId]
    fun hasLocalPermissions(systemId: String) = lastConfigs.orEmpty().any {
        it.systemId == systemId && !it.demo.enabled && !it.readOnly && it.hasLocalPermissions
    }

    /**
     * Настройки живых (не демонстрационных) плиток. У одной энергосистемы — настройки первой её плитки: вторая плитка
     * той же системы только показывает, запись, оповещения и команды не дублируются.
     */
    fun setConfigs(configs: List<EnergyConfig>) {
        if (configs == lastConfigs) return
        lastConfigs = configs
        val groups = LinkedHashMap<String, MutableList<EnergyConfig>>()
        configs.filter { !it.demo.enabled }.forEach { groups.getOrPut(it.systemId) { ArrayList() }.add(it) }
        // Удалённая система: недописанное — в базу под её прежним ключом, ответы фонового потока — мимо (EC-AUD-017).
        systems.values.filter { it.id !in groups.keys }.forEach { gone ->
            key(gone)?.let { namespace -> gone.recorder.breakAll(wallClock()); flush(gone, namespace, clock(), force = true) }
            gone.generation++
        }
        systems.keys.retainAll(groups.keys)
        orphans.clear()
        entityIndex.clear()
        groups.forEach { (id, list) ->
            val system = system(id)
            // Одна система — одни настройки: у плиток могут различаться только вид и демонстрация. Иначе ведущей нет:
            // запись, журнал и автоматика системы стоят, пока владелец не сведёт настройки (EC-AUD-033).
            val parts = list.map { it.systemPart() }.distinct()
            system.conflict = if (parts.size > 1) "Плитки энергосистемы «$id» настроены по-разному (${list.size} плитки)" else null
            val config = list.first()
            val epoch = config.mappingEpoch()
            if (system.mappingEpoch.isNotEmpty() && system.mappingEpoch != epoch) {
                // Другие датчики или топология: прежняя память, обучение и открытые минуты к ним не относятся.
                key(system)?.let { namespace -> system.recorder.breakAll(wallClock()); flush(system, namespace, clock(), force = true) }
                system.forget()
            }
            system.mappingEpoch = epoch
            val capacityChanged = system.config.capacityKwh != config.capacityKwh || system.config.battery != config.battery ||
                system.config.batteries.size != config.batteries.size || system.config.batteryFingerprint() != config.batteryFingerprint()
            system.config = config
            if (system.estimator == null || capacityChanged) { system.estimator = null; system.loadedFor = null }
            system.automation.forget(config.rules.mapTo(HashSet()) { it.id })
            list.forEach { c -> c.entityIds.forEach { entity -> entityIndex.getOrPut(entity) { HashSet() }.add(id) } }
        }
        main.removeCallbacks(heartbeat)
        if (systems.isNotEmpty() || commands?.anyPending == true) main.postDelayed(heartbeat, HEARTBEAT_MS)
        commands?.retain(groups.flatMap { (id, list) -> list.flatMap { c -> c.controls.map { "$id|${it.id}" } } }.toSet())
        systems.values.forEach(::schedule)
        if (systems.isNotEmpty() && instance == null) needInstance?.invoke()
    }

    /**
     * Сервер HA текущей сессии; null — карантин: связь новая или адрес другой, сервер ещё не опознан (EC-AUD-004).
     * Недописанное уходит под прежним ключом до смены; другой сервер — память, оповещения, обучение и сутки заново.
     */
    fun setInstance(key: String?) {
        if (instance == key) return
        val previous = instance
        if (previous != null) systems.values.forEach { system ->
            system.recorder.breakAll(wallClock())
            flush(system, EnergyStore.system(previous, system.id), clock(), force = true)
        }
        instance = key
        currentInstance = key
        systems.values.forEach { it.generation++; it.backfilled = false; it.loadedFor = null }
        if (key == null) return
        if (lastInstance != null && lastInstance != key) systems.values.forEach { it.forget() }
        lastInstance = key
        systems.values.forEach(::schedule)
    }

    fun onEntity(entityId: String) {
        commands?.onEntity(entityId)
        entityIndex[entityId]?.forEach { id -> systems[id]?.let(::schedule) }
    }

    fun onSnapshot() = systems.values.forEach(::schedule)

    fun onDisconnected() {
        commands?.disconnected()
        val wall = wallClock()
        systems.values.forEach { it.recorder.breakAll(wall); schedule(it) }
    }

    private fun schedule(system: Plant) {
        dirty += system.id
        main.removeCallbacks(runDirty)
        val wait = (system.processedAt + MIN_PROCESS_MS - clock()).coerceIn(0L, MIN_PROCESS_MS)
        main.postDelayed(runDirty, wait)
    }

    /**
     * Состояние для плитки: тот же расчёт, что у записи и оповещений, но на копии памяти системы — показ не двигает
     * выдержки, гистерезис и среднюю мощность (EC-AUD-033). Плитка с расходящимися настройками видит это в диагностике.
     */
    fun state(config: EnergyConfig, source: EnergyInputs = inputs(), now: Long = clock(), wallNow: Long = wallClock()): EnergyState {
        val system = systems[config.systemId]
        val memory = (system?.memory ?: orphans.getOrPut(config.systemId) { EnergyMemory() }).copy()
        val tele = EnergyTelemetry.read(config, source, memory.sources, now)
        val state = EnergyModel.compute(config, tele, memory, now, wallNow, source = source)
        return system?.conflict?.let { state.copy(conflicts = state.conflicts + it) } ?: state
    }

    /** Один проход: показания → состояние → история, оценка АКБ, оповещения, команды и автоматика. */
    internal fun process(system: Plant) {
        val now = clock()
        val wall = wallClock()
        system.processedAt = now
        val config = system.config
        load(system)
        val source = inputs()
        val tele = EnergyTelemetry.read(config, source, system.memory.sources, now)
        val state = EnergyModel.compute(config, tele, system.memory, now, wall, source = source)
        system.telemetry = tele
        val previous = system.state
        system.state = state
        // Выдержка (возврат сети) идёт в памяти системы: пересчёт — ровно когда она кончится, а не со следующим тактом;
        // плитки перерисовываются при смене статуса сети или связи (показ теперь на копии памяти — EC-AUD-033).
        system.memory.gridTracker.nextCheckAt?.let { at -> main.postDelayed({ systems[system.id]?.let(::schedule) }, (at - now).coerceAtLeast(0L) + 20L) }
        if (previous != null && (previous.grid.status != state.grid.status || previous.link != state.link)) onChanged?.invoke(system.id)
        system.cellDeltaMv = state.battery.cellDeltaMv
        system.estimator?.update(state.battery.soc.live, state.battery.power.live, wall)
        // Расходятся настройки плиток — истории и журнала нет: неизвестно, чьим датчикам верить.
        val namespace = key(system)?.takeIf { system.conflict == null }
        if (namespace != null) {
            counters(system, tele, wall)
            if (state.link == EnergyState.Link.OK) system.recorder.record(EnergyRecorder.values(state), wall) else system.recorder.breakAll(wall)
            flush(system, namespace, now)
            maintain(system, namespace, now, wall, state)
            backfill(system, namespace, wall)
            socEvidence(system, namespace, state, wall)
        }
        // Заряд пропал или не подтверждён — прежний прогноз снимается сразу, а не в следующий такт расчёта (EC-REV-010).
        if (state.battery.soc.live == null) dropForecast(system)
        val hour = Calendar.getInstance(zone).apply { timeInMillis = wall }.get(Calendar.HOUR_OF_DAY)
        // Оповещение о резерве — только по свежему прогнозу (EC-AUD-015).
        val freshNight = system.nightForecast?.takeIf { wall - it.computedAt <= 2 * FORECAST_MS }
        system.alerts.evaluate(state, config, system.cellDeltaMv, freshNight?.reserveShort, now, EnergyAlertEngine.quiet(config.alerts, hour))
            .forEach { fire(system, namespace, it, wall) }
        system.advice = EnergyForecast.advice(state, config, freshNight, tele.of(EnergyRoles.PV_FORECAST).live)
        commands?.let { cmd ->
            cmd.tick()
            if (!cmd.canWrite || system.conflict != null || instance == null) return@let
            system.automation.due(config, state, instance, now, wall, zone, device = device, entityState = { source.state(it) }).forEach { due ->
                val refused = cmd.execute(config, due.control, due.rule.value, "$AUTOMATION_INITIATOR: ${due.rule.name}", automated = true)
                system.automation.outcome(due, refused, now, wall)
                // «Уже установлено» — не ошибка: правило добилось своего раньше.
                if (refused != null && refused != EnergyAutomation.ALREADY) {
                    journal(namespace, wall, "automation", 1, "Автоматика: «${due.rule.name}» не выполнено", refused)
                    fire(system, namespace, EnergyAlertEngine.Fired(EnergyEvent.AUTOMATION, "Автоматика: действие не выполнено", "", "${due.rule.name}: $refused",
                        journal = false, sound = false, voice = false, push = config.alerts.rule(EnergyEvent.AUTOMATION).let { it.enabled && it.push }), wall)
                }
            }
            // Случай окна и итог правила — в базу: после перезапуска в том же окне повтора нет (EC-AUD-012).
            if (system.automation.dirty && system.automation.loaded && namespace != null) {
                val saved = system.automation.save()
                db()?.let { db -> io.execute { try { db.put(namespace, KV_AUTOMATION, saved) } catch (_: RuntimeException) {} } }
            }
        }
    }

    // ---- История ----

    /**
     * Накопительные счётчики HA (EC-AUD-028): если у ключа энергии есть счётчик, сутки этого ключа считает он, а не
     * интеграл мощности — один интервал одним способом. Прибавка — разница показаний; уменьшение — сброс счётчика (новая
     * основа, прибавки нет); показание неизвестно или не подтверждено — разрыв (следующее станет новой основой).
     */
    private fun counters(system: Plant, tele: EnergyTelemetry, wall: Long) {
        val keys = COUNTERS.filterValues { role -> system.config.role(role).configured && system.config.role(role).manual == null }
        // Ключ считает счётчик, пока у него живое показание; нет показания — интеграл мощности, а счётчик после возврата
        // начинает с новой основы (прибавки за пропуск нет): каждый интервал учтён одним способом.
        system.recorder.counted = keys.filterValues { role -> tele.of(role).live != null }.keys
        keys.forEach { (key, role) ->
            val value = tele.of(role).live
            if (value == null) { system.counters.remove(key); system.counterDrops.remove(key); return@forEach }
            val last = system.counters[key]
            if (last != null && value < last.first) {
                // Уменьшение — сброс счётчика, только если подтвердилось следующим показанием: одиночный «0» при
                // переподключении интеграции иначе стал бы новой основой, и следующее показание прибавилось бы целиком.
                if (system.counterDrops.remove(key) != null) system.counters[key] = value to wall else system.counterDrops[key] = value
                return@forEach
            }
            system.counterDrops.remove(key)
            system.counters[key] = value to wall
            if (last == null) return@forEach
            val delta = value - last.first
            // Скачок больше разумного (10 МВт·ч) — не энергия, а смена счётчика.
            if (delta > 10_000) return@forEach
            if (delta > 0) system.recorder.addCounter(key, wall, delta, (wall - last.second).coerceIn(0L, EnergyRecorder.MAX_HOLD_MS))
        }
    }

    /** Первый проход после запуска или смены сервера: обученная ёмкость, энергия за сегодня, незакрытое отключение. */
    private fun load(system: Plant) {
        val namespace = key(system)
        if (system.estimator == null) {
            system.estimator = EnergyBatteryEstimator(system.config.capacityKwh, system.config.battery, system.config.batteryFingerprint())
            system.memory.estimator = { soc, average, idle -> system.estimator?.estimate(soc, average, idle) }
        }
        if (namespace == null || system.loadedFor == namespace) return
        system.loadedFor = namespace
        // Пока сохранённое обучение не прочитано, пустое не пишется поверх него в базу.
        system.estimatorSaved = -1
        val db = db() ?: return
        val config = system.config
        val day = system.recorder.dayOf(wallClock())
        val generation = system.generation
        val writtenBefore = system.recorder.writtenSnapshot()
        io.execute {
            try {
                // Докуда ряды были записаны — до первой новой точки: запись этого прохода стоит в очереди после чтения.
                val covered = BACKFILL_SERIES.associate { (series, _) -> series to db.coveredUntil(namespace, series) }
                val saved = db.get(namespace, KV_ESTIMATOR)
                val today = db.energy(namespace, day, day).mapValues { it.value.first }
                val outage = db.openEpisode(namespace, EnergyEvent.GRID_LOST.key)
                val automation = db.get(namespace, KV_AUTOMATION)
                val openCommand = db.get(namespace, KV_OPEN_COMMAND)?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (openCommand != null) {
                    // По записи на функцию (прежний формат — одна запись).
                    val records = if (openCommand.has("label")) listOf(openCommand) else openCommand.keys().asSequence().mapNotNull { openCommand.optJSONObject(it) }.toList()
                    records.forEach { record ->
                        db.addEvent(namespace, wallClock(), "command", 1, "${record.optString("label")}: ${record.optString("target")} — результат неизвестен",
                            "панель перезапускалась, пока команда ждала подтверждения; повтора не было")
                    }
                    db.put(namespace, KV_OPEN_COMMAND, null)
                }
                main.post {
                    if (system.loadedFor != namespace || system.generation != generation) return@post
                    system.estimator = EnergyBatteryEstimator.restore(saved, config.capacityKwh, config.battery, config.batteryFingerprint())
                    system.estimatorSaved = system.estimator?.windows ?: 0
                    system.recorder.loadToday(day, today, writtenBefore)
                    system.coveredBefore = generation to covered
                    backfill(system, namespace, wallClock())
                    system.automation.load(automation)
                    if (outage != null) adoptOutage(system, namespace, outage)
                    onChanged?.invoke(system.id)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "История «Энергоцентра» не прочитана: ${e.javaClass.simpleName}")
                // Не прочитано — повтор через минуту; до тех пор обучение, автоматика и сутки не пишутся поверх сохранённого.
                main.post { if (system.loadedFor == namespace && system.generation == generation) { system.storageProblem = "история не читается (${e.javaClass.simpleName})"; onChanged?.invoke(system.id) } }
                main.postDelayed({ if (system.loadedFor == namespace && system.generation == generation) system.loadedFor = null }, LOAD_RETRY_MS)
            }
        }
    }

    /**
     * Отключение, открытое до перезапуска. Сети всё ещё нет — эпизод продолжается (время начала — из журнала), а эпизод,
     * который этот запуск успел открыть сам, пока журнал читался, убирается: иначе он остался бы открытым навсегда. Сеть
     * уже есть — эпизод закрывается сейчас: возврат случился, пока панель не работала.
     */
    private fun adoptOutage(system: Plant, namespace: String, outage: EnergyStore.Event) {
        val db = db() ?: return
        when (system.state?.grid?.status) {
            EnergyState.GridStatus.PRESENT, EnergyState.GridStatus.FAULTY -> {
                if (system.outageEpisode.isEmpty()) io.execute { try { db.closeEpisode(namespace, outage.episode, wallClock()) } catch (_: RuntimeException) {} }
            }
            else -> {
                val own = system.outageEpisode
                if (own.isNotEmpty() && own != outage.episode) io.execute { try { db.dropEpisode(namespace, own) } catch (_: RuntimeException) {} }
                system.outageEpisode = outage.episode
                val tracker = system.memory.gridTracker
                if (tracker.outageSince == null || (own.isNotEmpty() && own != outage.episode)) tracker.outageSince = outage.ts
            }
        }
    }

    /**
     * Недописанное — в базу. Ошибка записи (место кончилось, база занята или испорчена) не теряет пачку: она возвращается
     * в очередь (повтор безопасен — запись идемпотентна, очередь ограничена), а в диагностике видно «не записывается»
     * (EC-AUD-019). Пачка своего пространства имён и поколения: после смены сервера или очистки её не возвращают.
     */
    private fun flush(system: Plant, namespace: String, now: Long, force: Boolean = false) {
        if (system.recorder.pending == 0 || (!force && now - system.flushedAt < FLUSH_MS)) return
        system.flushedAt = now
        val batch = system.recorder.drain()
        val db = db() ?: return
        val generation = system.generation
        io.execute {
            val error = try { db.write(namespace, batch.samples, batch.minutes, batch.energy); null }
                catch (e: RuntimeException) { Log.w(TAG, "История «Энергоцентра» не записана: ${e.javaClass.simpleName}"); e }
            main.post {
                if (error == null) { if (system.storageProblem != null) { system.storageProblem = null; onChanged?.invoke(system.id) } }
                else {
                    if (system.generation == generation && key(system) == namespace) system.recorder.requeue(batch)
                    system.storageProblem = if (error is android.database.sqlite.SQLiteFullException) "место на планшете кончилось — история не записывается"
                        else "история не записывается (${error.javaClass.simpleName})"
                    onChanged?.invoke(system.id)
                }
            }
        }
    }

    private fun maintain(system: Plant, namespace: String, now: Long, wall: Long, state: EnergyState) {
        val estimator = system.estimator
        val db = db() ?: return
        if (estimator != null && system.estimatorSaved >= 0 && estimator.windows != system.estimatorSaved) {
            system.estimatorSaved = estimator.windows
            val saved = estimator.save()
            io.execute { try { db.put(namespace, KV_ESTIMATOR, saved) } catch (_: RuntimeException) {} }
            estimator.learnedKwh?.let { journal(namespace, wall, "system", 0, "Ёмкость АКБ уточнена: ${EnergyText.kwh(it)}", "участков обучения: ${estimator.windows}") }
        }
        if (now - system.maintainedAt >= MAINTAIN_MS || system.maintainedAt == 0L) {
            // Первый раз после запуска — за сутки с запасом: час, оборванный остановкой панели, тоже сворачивается.
            val hours = if (system.maintainedAt == 0L) 26 else 3
            system.maintainedAt = now
            val keep = system.config.history
            // Предел считается здесь, в главном потоке: список систем меняется только в нём (EC-REV-013).
            val budget = budgetBytes()
            io.execute {
                try {
                    // Только целые часы: неполный час не заменяет уже посчитанный.
                    val to = wall - wall % EnergyStore.HOUR_MS
                    db.rollHours(namespace, to - hours * EnergyStore.HOUR_MS, to)
                    db.retain(namespace, wall, keep)
                    // Общий предел размера базы — для всех систем и серверов, включая забытые (EC-AUD-027).
                    db.enforceBudget(budget, wall)
                } catch (_: RuntimeException) {}
            }
        }
        if (now - system.forecastAt >= FORECAST_MS || system.forecastAt == 0L) {
            system.forecastAt = now
            forecast(system, namespace, wall, state)
        }
    }

    /** Прежний прогноз больше не верен: не показывается и не питает оповещения (EC-AUD-015). */
    private fun dropForecast(system: Plant) {
        if (system.nightForecast != null || system.dayForecast != null) { system.nightForecast = null; system.dayForecast = null; onChanged?.invoke(system.id) }
    }

    private fun forecast(system: Plant, namespace: String, wall: Long, state: EnergyState) {
        val db = db() ?: return
        val config = system.config
        val soc = state.battery.soc.live
        if (soc == null) { dropForecast(system); return }
        val capacity = system.estimator?.capacityKwh ?: config.capacityKwh
        // «Сеть неисправна» — не «сеть есть»: прогноз её помощь не считает (EC-AUD-026).
        val gridAvailable = state.grid.status == EnergyState.GridStatus.PRESENT
        val zone = zone
        val pvTomorrow = system.telemetry?.of(EnergyRoles.PV_FORECAST)?.live
        val generation = system.generation
        io.execute {
            try {
                val since = wall - 14 * EnergyStore.DAY_MS
                val house = profile(db.hourlyBuckets(namespace, EnergyRecorder.HOUSE, since), zone, wall)
                val pv = profile(db.hourlyBuckets(namespace, EnergyRecorder.PV, since), zone, wall)
                // «До утра» считается для отключения сети: сколько продержимся без неё.
                val night = EnergyForecast.morning(wall, zone, config.smart.morningHour)?.let { end ->
                    EnergyForecast.simulate(soc, capacity, config.battery, house, pv, wall, end, zone, false, pvTomorrow)
                }
                val day = EnergyForecast.simulate(soc, capacity, config.battery, house, pv, wall, wall + EnergyStore.DAY_MS, zone, gridAvailable, pvTomorrow)
                main.post {
                    // Прогноз прежнего сервера или прежних датчиков не показывается (EC-AUD-015, 017).
                    if (system.generation != generation || key(system) != namespace) return@post
                    // Пока считали, заряд пропал — расчёт по прежнему заряду не показывается.
                    if (system.state?.battery?.soc?.live == null) return@post
                    system.nightForecast = night; system.dayForecast = day; onChanged?.invoke(system.id)
                }
            } catch (_: RuntimeException) {}
        }
    }

    /**
     * Профиль по часам суток в поясе HA (каждый час — своим смещением, переход часов не сдвигает профиль): будни и
     * выходные отдельно, если у этого часа хватает наблюдений своего типа дня, иначе — все дни (EC-AUD-026).
     */
    private fun profile(buckets: List<Pair<Long, Double>>, zone: java.util.TimeZone, now: Long): EnergyForecast.Profile {
        val c = Calendar.getInstance(zone)
        fun weekend(ts: Long) = c.apply { timeInMillis = ts }.get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }
        val todayWeekend = weekend(now)
        val all = HashMap<Int, MutableList<Double>>()
        val same = HashMap<Int, MutableList<Double>>()
        buckets.forEach { (ts, avg) ->
            val hour = c.apply { timeInMillis = ts }.get(Calendar.HOUR_OF_DAY)
            all.getOrPut(hour) { ArrayList() } += avg
            if (weekend(ts) == todayWeekend) same.getOrPut(hour) { ArrayList() } += avg
        }
        return EnergyForecast.Profile(all.mapValues { (hour, list) ->
            val pick = same[hour]?.takeIf { it.size >= EnergyForecast.MIN_DAYS } ?: list
            pick.average() to pick.size
        })
    }

    /**
     * Пробел в истории мощности, пока панель не работала, восполняется из истории HA: по одному запросу, отрезками до
     * шести часов, не дальше суток назад. Свои точки не затираются; восстановленные помечены.
     */
    private fun backfill(system: Plant, namespace: String, wall: Long) {
        if (system.backfilled || system.state?.link != EnergyState.Link.OK) return
        val read = reader ?: return
        val db = db() ?: return
        // Докуда ряды были до этого запуска — прочитано вместе с прочим при загрузке; своя свежая точка этого прохода уже
        // в очереди записи, и спрашивать базу сейчас — значит увидеть пробел закрытым.
        val covered = system.coveredBefore?.takeIf { it.first == system.generation }?.second ?: return
        system.backfilled = true
        val config = system.config
        val jobs = BACKFILL_SERIES
            .mapNotNull { (series, role) -> config.role(role).sources.firstOrNull()?.takeIf { it.entityId.isNotBlank() && it.attribute.isBlank() }?.let { Triple(series, role, it) } }
        if (jobs.isEmpty()) return
        val source = inputs()
        val generation = system.generation
        io.execute {
            val queue = ArrayDeque<() -> Unit>()
            fun next() = main.post { queue.removeFirstOrNull()?.invoke() }
            jobs.forEach { (series, role, entity) ->
                val last = covered[series] ?: return@forEach   // истории ещё нет — восполнять нечего
                var from = maxOf(last + 1_000L, wall - BACKFILL_MAX_MS)
                if (wall - from < BACKFILL_MIN_GAP_MS) return@forEach
                val unit = entity.unit.ifBlank { source.attributes(entity.entityId)?.optString("unit_of_measurement").orEmpty() }
                val kind = if (role == EnergyRoles.BAT_SOC) EnergyRoles.Kind.PERCENT else EnergyRoles.Kind.POWER
                while (from < wall) {
                    val start = from
                    val end = minOf(wall, start + BACKFILL_CHUNK_MS)
                    queue += {
                        if (instance?.let { EnergyStore.system(it, system.id) } != namespace || system.generation != generation) queue.clear()
                        else read("history/history_during_period", JSONObject().put("start_time", iso(start)).put("end_time", iso(end))
                            .put("entity_ids", org.json.JSONArray().put(entity.entityId)).put("minimal_response", true).put("no_attributes", true)
                            .put("significant_changes_only", false)) { result ->
                            // Ответ мог прийти после очистки истории, смены сервера или датчиков — тогда он не пишется (EC-REV-008).
                            val current = instance?.let { EnergyStore.system(it, system.id) } == namespace && system.generation == generation
                            if (!current) queue.clear()
                            else {
                                val states = (result as? JSONObject)?.optJSONArray(entity.entityId)
                                if (states != null) { val z = zone; io.execute { try { restore(db, namespace, series, kind, unit, entity.invert, states, start, end, z) } catch (_: RuntimeException) {} } }
                                main.postDelayed({ next() }, BACKFILL_PAUSE_MS)
                            }
                        }
                    }
                    from = end
                }
            }
            next()
        }
    }

    /**
     * Заряд давно не менялся — что за это время делала система, по записанной истории: энергия через АКБ, отключения
     * сети, напряжение АКБ ([EnergyModel.steadySoc]). Так заряд, неподвижный днями при питании от сети, подтверждается
     * по всей картине, а не по одному текущему показанию (EC-REV-001). Ответ кладётся в память системы и пересчитывает
     * состояние; повторно — раз в [EVIDENCE_REFRESH_MS].
     */
    private fun socEvidence(system: Plant, namespace: String, state: EnergyState, wall: Long) {
        val db = db() ?: return
        val absentBelowV = system.config.grid.absentBelowV
        // Солнце без датчика могло кормить дом: тогда отдачу АКБ по балансу не считаем.
        val pvKnown = system.config.mpptCount == 0 || system.config.catalog().any { it.node == EnergyRoles.Node.PV && it.id.endsWith("power") && system.config.role(it.id).configured }
        state.battery.blocks.forEach { block ->
            val soc = block.soc
            val age = soc.ageMs ?: return@forEach
            val waiting = soc.quality == EnergyQuality.UNCONFIRMED && soc.reason.startsWith("не обновлялось")
            val steady = soc.quality == EnergyQuality.VALID && soc.reason.startsWith("не менялся")
            if (!waiting && !steady) return@forEach
            val n = block.index
            val from = wall - age
            val known = system.memory.socEvidence[n]
            if (known != null && kotlin.math.abs(known.fromWall - from) <= 60_000L && wall - known.toWall < EVIDENCE_REFRESH_MS) return@forEach
            if (system.evidenceAsked[n]?.let { kotlin.math.abs(it - from) <= 60_000L } == true) return@forEach
            system.evidenceAsked[n] = from
            val generation = system.generation
            io.execute {
                val result = try { db.socEvidence(namespace, from, wall, absentBelowV, pvKnown) } catch (_: RuntimeException) { null }
                main.post {
                    if (system.evidenceAsked[n] == from) system.evidenceAsked.remove(n)
                    if (result == null || system.generation != generation || key(system) != namespace) return@post
                    system.memory.socEvidence = system.memory.socEvidence + (n to result)
                    schedule(system)
                    onChanged?.invoke(system.id)
                }
            }
        }
    }

    private fun restore(db: EnergyStore, namespace: String, series: String, kind: EnergyRoles.Kind, unit: String, invert: Boolean,
                        states: org.json.JSONArray, start: Long, end: Long, zone: java.util.TimeZone) {
        // В истории HA значение действует до следующей записи, но не дольше получаса: дальше — пробел, а не выдуманная
        // постоянная мощность (EC-AUD-016); «unavailable» рвёт ряд.
        val recorder = EnergyRecorder(zoneOffset = { zone.getOffset(it).toLong() }, maxHoldMs = BACKFILL_HOLD_MS)
        for (i in 0 until states.length()) {
            val item = states.optJSONObject(i) ?: continue
            val seconds = if (item.has("lc")) item.optDouble("lc") else item.optDouble("lu")
            if (!seconds.isFinite()) continue
            val ts = (seconds * 1000).toLong().coerceIn(start, end)
            val value = EnergyTelemetry.parse(kind, item.optString("s"), unit, invert).live
            recorder.record(mapOf(series to value), ts, only = series)
        }
        recorder.tick(end)
        recorder.flushOpenMinutes()
        val batch = recorder.drain()
        db.write(namespace, batch.samples.map { it.copy(restored = true) }, batch.minutes, batch.energy, restored = true)
        db.rollHours(namespace, start - start % EnergyStore.HOUR_MS, end - end % EnergyStore.HOUR_MS)
    }

    private fun iso(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(ms))

    // ---- Оповещения и журнал ----

    private fun fire(system: Plant, namespace: String?, fired: EnergyAlertEngine.Fired, wall: Long) {
        if (fired.journal) {
            val severity = if (fired.recovery) 0 else if (fired.event.critical) 2 else 1
            if (fired.event == EnergyEvent.GRID_LOST && !fired.recovery) {
                // Начало отключения — эпизод: возврат сети закроет его и даст длительность.
                val since = system.memory.gridTracker.outageSince
                if (system.outageEpisode.isEmpty()) {
                    system.outageEpisode = "grid:${since ?: wall}"
                    journal(namespace, since ?: wall, fired.event.key, severity, if (fired.startup && since == null) "Сети нет (начало неизвестно)" else fired.title,
                        fired.detail, system.outageEpisode)
                }
            } else if (fired.event == EnergyEvent.GRID_LOST) {
                val episode = system.outageEpisode
                system.outageEpisode = ""
                journal(namespace, wall, EnergyEvent.GRID_BACK.key, 0, fired.title, "")
                if (namespace != null && episode.isNotEmpty()) db()?.let { db -> io.execute { try { db.closeEpisode(namespace, episode, wall) } catch (_: RuntimeException) {} } }
            } else journal(namespace, wall, fired.event.key, severity, if (fired.startup) "${fired.title} (уже было при запуске)" else fired.title, fired.detail)
        }
        if ((fired.sound || fired.voice) && fired.phrase.isNotBlank() || fired.sound) {
            PanelAlerts.energy(if (fired.voice) fired.phrase.takeIf { it.isNotBlank() } else null, EnergyAlertEngine.shared(fired.event), fired.sound,
                night = system.config.alerts.rule(fired.event).night)
        }
        if (fired.push && commands?.canWrite == true) system.config.alerts.pushService.takeIf { it.startsWith("notify.") }?.let { service ->
            notify?.invoke(service.removePrefix("notify."), "Энергоцентр: ${fired.title}", fired.detail.ifBlank { fired.phrase }.ifBlank { fired.title })
        }
        onChanged?.invoke(system.id)
    }

    private fun journal(namespace: String?, ts: Long, type: String, severity: Int, title: String, detail: String, episode: String = "") {
        namespace ?: return
        val db = db() ?: return
        io.execute { try { db.addEvent(namespace, ts, type, severity, title, detail, episode) } catch (_: RuntimeException) {} }
    }

    private fun commandChanged(systemId: String, control: EnergyControlConfig, status: EnergyCommands.Status) {
        val system = systems[systemId]
        // Ручная команда важнее правил этой группы (EC-AUD-012): правила ждут, а не возвращают прежнее значение.
        if (status.phase == EnergyCommands.Phase.SENDING && !status.initiator.startsWith(AUTOMATION_INITIATOR)) system?.automation?.manual(control.kind.group, wallClock())
        // Незавершённое намерение — в базу (обезличенно: функция, цель, время): после перезапуска панель скажет, что
        // результат команды неизвестен, и не повторит её (EC-AUD-019, C).
        system?.let(::key)?.let { namespace -> db()?.let { db ->
            val open = status.phase == EnergyCommands.Phase.SENDING || status.phase == EnergyCommands.Phase.WAITING
            val record = if (open) JSONObject().put("label", control.label).put("target", status.target).put("at", wallClock()).toString() else null
            // Своя запись у каждой функции: команды разных групп могут ждать одновременно, конец одной не стирает другую.
            val controlId = control.id
            io.execute {
                try {
                    val all = db.get(namespace, KV_OPEN_COMMAND)?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { !it.has("label") } ?: JSONObject()
                    if (record != null) all.put(controlId, JSONObject(record)) else all.remove(controlId)
                    db.put(namespace, KV_OPEN_COMMAND, if (all.length() == 0) null else all.toString())
                } catch (_: RuntimeException) {}
            }
        } }
        if (system != null && status.phase != EnergyCommands.Phase.SENDING && status.phase != EnergyCommands.Phase.WAITING) {
            val value = commands?.label(control, status.target) ?: status.target
            val severity = if (status.phase == EnergyCommands.Phase.DONE) 0 else 1
            journal(key(system), wallClock(), "command", severity, "${control.label}: $value — ${status.phase.title.lowercase()}",
                listOf(status.initiator, status.reason).filter { it.isNotBlank() }.joinToString("; "))
        }
        onChanged?.invoke(systemId)
    }

    /** Запись в журнал от экрана (смена режима автоматики, остановка автоматики). */
    fun note(systemId: String, title: String, detail: String = "", severity: Int = 0) {
        val system = systems[systemId] ?: return
        journal(key(system), wallClock(), "system", severity, title, detail)
    }

    // ---- Запросы экранов (ответ — в главном потоке) ----

    fun series(systemId: String, series: String, from: Long, to: Long, maxPoints: Int, done: (List<EnergyStore.Point>) -> Unit) =
        query(systemId, emptyList(), done) { db, namespace -> db.series(namespace, series, from, to, maxPoints) }

    fun events(systemId: String, minSeverity: Int, before: Long, limit: Int, done: (List<EnergyStore.Event>) -> Unit) =
        query(systemId, emptyList(), done) { db, namespace -> db.events(namespace, minSeverity, before, limit) }

    fun energy(systemId: String, fromDay: Long, toDay: Long, done: (Map<String, Pair<Double, Long>>) -> Unit) =
        query(systemId, emptyMap(), done) { db, namespace -> db.energy(namespace, fromDay, toDay) }

    /**
     * Энергия за полуоткрытый интервал [from, to) (EC-AUD-037): по минутам, если они есть за весь интервал; иначе — по
     * целым суткам внутри интервала ([Pair.second] = true — «по суткам», граница неточна).
     */
    fun energyBetween(systemId: String, from: Long, to: Long, done: (Pair<Map<String, Pair<Double, Long>>, Boolean>) -> Unit) {
        // Пояс — снимок в главном потоке: фоновый поток не читает изменяемое состояние хаба.
        val zone = zone
        query(systemId, emptyMap<String, Pair<Double, Long>>() to false, done) { db, namespace ->
            val earliest = db.earliestEnergyMinute(namespace)
            if (earliest != null && earliest <= from + EnergyStore.MINUTE_MS) db.energyBetween(namespace, from, to) to false
            else {
                // Минут на начало периода нет: целые сутки до первой минуты — итогами суток, дальше — минутами. Оба куска
                // не пересекаются; раньше весь период брался сутками и свежие минуты пропадали (EC-REV-011).
                val recorder = EnergyRecorder(zoneOffset = { zone.getOffset(it).toLong() })
                val split = earliest?.let { recorder.dayOf(it) } ?: Long.MAX_VALUE
                val first = recorder.nextDay(recorder.dayOf(from - 1)).let { if (recorder.dayOf(from) == from) from else it }
                val last = minOf(recorder.dayOf(to), split) - 1
                val days = if (first > last) emptyMap() else db.energy(namespace, first, last)
                val minuteFrom = maxOf(from, split)
                val minutes = if (minuteFrom < to) db.energyBetween(namespace, minuteFrom, to) else emptyMap()
                val total = LinkedHashMap(days)
                minutes.forEach { (k, v) -> total[k] = total[k]?.let { (it.first + v.first) to (it.second + v.second) } ?: v }
                total to days.isNotEmpty()
            }
        }
    }

    fun earliest(systemId: String, done: (Long?) -> Unit) = query(systemId, null, done) { db, namespace -> db.earliest(namespace) }

    /** CSV периода в файл [file]; ответ — число строк или null при ошибке. */
    fun exportCsv(systemId: String, from: Long, to: Long, file: File, done: (Int?) -> Unit) = query(systemId, null, done) { db, namespace ->
        // Файл не пишется (место кончилось, папка недоступна) — ответ null, а не падение панели: IOException не
        // RuntimeException и иначе ушёл бы из фонового потока необработанным.
        try {
            file.parentFile?.mkdirs()
            file.bufferedWriter(Charsets.UTF_8).use { out ->
                out.write(0xFEFF)   // метка UTF-8 для таблиц: числом, а не символом в исходнике
                db.exportCsv(namespace, from, to, out) { series -> EnergyRecorder.SERIES.firstOrNull { it.key == series }?.let { it.title to it.unit } ?: (series to "") }
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "CSV не записан: ${e.javaClass.simpleName}")
            file.delete()
            null
        }
    }

    private fun <T> query(systemId: String, empty: T, done: (T) -> Unit, work: (EnergyStore, String) -> T) {
        val system = systems[systemId]
        val namespace = system?.let(::key)
        val db = db()
        if (system == null || namespace == null || db == null) { done(empty); return }
        // Недописанное — сначала в базу: график и итоги видят последние минуты.
        flush(system, namespace, clock(), force = true)
        io.execute {
            var failed: RuntimeException? = null
            val result = try { work(db, namespace) } catch (e: RuntimeException) { Log.w(TAG, "Запрос истории: ${e.javaClass.simpleName}"); failed = e; empty }
            main.post {
                // Пустой ответ из-за ошибки — не «истории нет»: в диагностике видно, что база не читается (EC-AUD-019).
                failed?.let { system.storageProblem = "история не читается (${it.javaClass.simpleName})"; onChanged?.invoke(system.id) }
                done(result)
            }
        }
    }

    /**
     * Удалить всю историю системы (по явной команде владельца под PIN) — одной транзакцией (EC-AUD-018). Барьер:
     * недописанное в памяти отбрасывается, запись начинается с новой границы (новый сегмент), ответы фонового потока о
     * прежней истории — мимо. [done] получает true, только если база действительно очищена.
     */
    fun clearHistory(systemId: String, done: (Boolean) -> Unit) {
        val system = systems[systemId] ?: return done(false)
        val namespace = key(system) ?: return done(false)
        val db = db() ?: return done(false)
        system.recorder.reset()
        system.counters.clear(); system.counterDrops.clear()
        system.estimator?.reset()
        system.estimatorSaved = 0
        system.generation++
        io.execute {
            val ok = try { db.clear(namespace); true } catch (e: RuntimeException) { Log.w(TAG, "История не очищена: ${e.javaClass.simpleName}"); false }
            main.post {
                system.loadedFor = null
                system.storageProblem = if (ok) null else "история не очищена — попробуйте ещё раз"
                done(ok)
            }
        }
    }

    fun resetLearning(systemId: String) {
        val system = systems[systemId] ?: return
        system.estimator?.reset()
        note(systemId, "Обучение ёмкости АКБ сброшено")
        onChanged?.invoke(systemId)
    }

    /** Энергия за сегодня, кВт·ч, по ключам [EnergyRecorder.ENERGY]; пусто — истории ещё нет. */
    fun today(systemId: String): Map<String, Double> = systems[systemId]?.let { s -> EnergyRecorder.ENERGY.keys.mapNotNull { k -> s.recorder.today(k)?.let { k to it } }.toMap() }.orEmpty()

    /** Панель закрывается: недописанное — в базу. */
    fun release() {
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(runDirty)
        val now = clock()
        systems.values.forEach { system -> key(system)?.let { flush(system, it, now, force = true) } }
    }

    companion object {
        private const val TAG = "EnergyCenter"
        /** Ключ сервера HA текущего подключения панели — редактору, чтобы запомнить, для какого сервера разрешена автоматика. */
        @Volatile var currentInstance: String? = null
            private set

        /**
         * Случайный номер этой установки приложения — только чтобы отличить «свой» планшет от копии его настроек на другом.
         * Хранится отдельно (`energy_center_device`), в копии и на другой планшет не переносится, никуда не отправляется.
         */
        fun deviceId(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences("energy_center_device", Context.MODE_PRIVATE)
            prefs.getString("id", null)?.takeIf { it.isNotBlank() }?.let { return it }
            return java.util.UUID.randomUUID().toString().also { id -> prefs.edit { putString("id", id) } }
        }
        const val MIN_PROCESS_MS = 1_000L
        const val HEARTBEAT_MS = 10_000L
        const val FLUSH_MS = 30_000L
        const val MAINTAIN_MS = 10 * 60_000L
        const val FORECAST_MS = 30 * 60_000L
        const val BACKFILL_MAX_MS = 24 * 3_600_000L
        const val BACKFILL_CHUNK_MS = 6 * 3_600_000L
        const val BACKFILL_MIN_GAP_MS = 5 * 60_000L
        /** Ряды, которые восполняются из истории HA, и их роли. */
        internal val BACKFILL_SERIES = listOf(EnergyRecorder.PV to EnergyRoles.PV_POWER, EnergyRecorder.GRID to EnergyRoles.GRID_POWER,
            EnergyRecorder.HOUSE to EnergyRoles.HOUSE_POWER, EnergyRecorder.BATTERY to EnergyRoles.BAT_POWER, EnergyRecorder.SOC to EnergyRoles.BAT_SOC)
        const val BACKFILL_PAUSE_MS = 2_000L
        /** Как часто пересматривать историю для заряда, который давно не менялся. */
        const val EVIDENCE_REFRESH_MS = 5 * 60_000L
        /** Значение из истории HA держится не дольше этого: дальше — пробел. */
        const val BACKFILL_HOLD_MS = 30 * 60_000L
        /** Ключи энергии и роли накопительных счётчиков HA. */
        val COUNTERS = linkedMapOf(EnergyRecorder.E_IMPORT to EnergyRoles.GRID_IMPORT, EnergyRecorder.E_EXPORT to EnergyRoles.GRID_EXPORT,
            EnergyRecorder.E_PV to EnergyRoles.PV_ENERGY, EnergyRecorder.E_HOUSE to EnergyRoles.HOUSE_ENERGY,
            EnergyRecorder.E_CHARGE to EnergyRoles.BAT_CHARGE_ENERGY, EnergyRecorder.E_DISCHARGE to EnergyRoles.BAT_DISCHARGE_ENERGY)
        const val KV_ESTIMATOR = "battery_estimator"
        const val KV_AUTOMATION = "automation_state"
        const val AUTOMATION_INITIATOR = "автоматика"
        const val KV_OPEN_COMMAND = "open_command"
        const val LOAD_RETRY_MS = 60_000L
        private val sharedIo: Executor by lazy { Executors.newSingleThreadExecutor { Thread(it, "energy-center-io").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } } }
        private val NO_INPUTS = object : EnergyInputs {
            override val connected = false
            override val synced = false
            override fun state(id: String): String? = null
            override fun attributes(id: String): JSONObject? = null
            override fun stale(id: String) = false
        }
    }
}
