package com.example.smarthomedashboard

import android.content.ContextWrapper

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.core.content.res.ResourcesCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import org.json.JSONObject
import org.json.JSONArray
import androidx.core.content.edit

/** Дерево панели и его обработчики. Живёт ровно столько же, сколько экран. */
internal class DashboardPanelController(
    private val activity: Activity,
    private val viewModel: MainViewModel,
    private val host: Host
) : ContextWrapper(activity) {
    interface Host : DashboardContentController.Sources {
        val dim: View
        val hasPanel: Boolean
        val hasDim: Boolean
        val motionEntity: String?
        fun readPreferences()
        fun updateHint()
        fun wake()
        fun editTile(id: String)
        fun requestEdit()
        fun exitEdit()
        fun settings()
        fun addTile()
        /** Админ-действие режима редактирования: true — можно сохранить сейчас; [retry] — если позже выяснится, что PIN отключён. */
        fun adminAction(retry: () -> Unit): Boolean
        /** Сменилась текущая страница (точки, панель). */
        fun pageChanged() {}
    }
    private val bottomPanel get() = host.panel
    private val dimOverlay get() = host.dim
    private val tileManager get() = host.tiles
    private val motionSensorId get() = host.motionEntity
    // Размер окна «как до Android 15» (без полосы навигации): раскладка плиток прежняя при targetSdk 35.
    private val windowSize by lazy { SystemBarInsets.legacyWindowSize(activity) }
    private val screenW get() = windowSize.first
    private val screenH get() = windowSize.second
    private fun <T : View> findViewById(id: Int): T = activity.findViewById(id)

    private val handler = Handler(Looper.getMainLooper())
    private var longPressRunnable: Runnable? = null
    private var collapseChildrenRunnable: Runnable? = null

    // Только представления данных владельца: отдельных копий в Activity нет.
    private val groupStates get() = viewModel.devices.groupStates
    private val singleStates get() = viewModel.devices.singleStates
    private val isEditMode get() = viewModel.uiState.value.isEditMode

    private val expandedChildButtons = mutableListOf<Button>()
    private val closingChildButtons = mutableSetOf<Button>()
    private var expandedGroupId: String? = null
    private var expandedSourceButton: Button? = null
    private var expandedTile: TileEntity? = null

    // Раскрытая Modern-группа: собственный overlay и таймер, те же команды ViewModel.
    internal val modernGroup by lazy {
        ModernGroupPanel(activity, { activity.findViewById(android.R.id.content) }, object : ModernGroupPanel.Host {
            override fun childModel(tileId: String, entityId: String, name: String) = modernChildModel(tileId, entityId, name)
            override fun parentModel(tileId: String) =
                tileManager.getAllTiles().find { it.id == tileId && it.type == "group" }?.let(::modernModel)
            override fun childTapped(tileId: String, entityId: String, view: View) {
                if (isEditMode) return
                ModernPress.haptic(view)
                viewModel.commands.toggleMember(tileId, entityId)
                updateGroupButtonAppearance(tileId)
            }
            override fun closed(tileId: String) {
                if (viewModel.openModernGroup == tileId) viewModel.openModernGroup = null
            }
        })
    }

    private val sensorExpansion = SensorExpansionSession(handler)
    private val expandedSensorView: View? get() = sensorExpansion.current
    private val contentController by lazy {
        DashboardContentController(activity, viewModel.devices, host, { expandedSensorView }, ::resetSensorCollapseTimer,
            ::renderModernBattery)
    }

    // «АКБ Modern» раскрывается отдельной View поверх панели; обычные датчики — прежним способом.
    internal val modernExpansion by lazy {
        BatteryModernExpansion(handler, { activity.findViewById(android.R.id.content) },
            { if (host.hasPanel) bottomPanel else null }, BatteryModernExpansion.blurAvailable(activity))
    }
    private val modernWindowInput by lazy {
        SensorWindowTouchHandler(
            { modernExpansion.card?.takeIf { modernExpansion.isOpen } },
            { view -> view.parent != null && tileManager.getAllTiles().any { it.id == modernExpansion.tileId } },
            modernExpansion::touch, ::clearModernExpansion, ::collapseModernBattery,
            android.view.ViewConfiguration.get(activity).scaledTouchSlop,
            { card, x, y -> (card as? ModernInteractiveArea)?.interactiveAt(x, y) == true }
        )
    }
    private val weatherForecastScroll get() = contentController.weatherForecastScroll
    private var isResizing = false
    private val resizeHandlers = mutableListOf<SensorResizeHandler>()
    private val sensorWindowInput by lazy {
        SensorWindowTouchHandler(
            { expandedSensorView },
            { source -> source.parent === bottomPanel && tileManager.getAllTiles().any { it.id == source.tag } },
            ::resetSensorCollapseTimer, ::clearSensorExpansion, ::collapseSensor,
            android.view.ViewConfiguration.get(activity).scaledTouchSlop
        )
    }

    private val editDragHandlers = mutableMapOf<View, TileEditDragHandler>()

    private var dependencyIndex = PanelDependencyIndex(emptyList())
    private val renderedViews = mutableMapOf<String, View>()
    private var panelEntityTiles: List<TileEntity>? = null
    private var panelEntityMotionSensor: String? = null
    private var panelEntityIds: Set<String> = emptySet()
    companion object {
        /** Архив проявляется 220 мс ([R.anim.archive_in]); раскрытая карточка сворачивается уже под ним. */
        private const val ARCHIVE_COLLAPSE_MS = 400L
        /** Вход в редактирование долгим нажатием на пустое место (было 3 с). */
        internal const val EDIT_LONG_PRESS_MS = 1500L
        internal const val PREF_PAGE_COUNT = "page_count"
        /** Подтверждение смены приоритета инвертора закрывается само без команды. */
        internal const val PRIORITY_DIALOG_MS = 30_000L
        /** Пауза после касания Modern-плитки до сборки раскрытой карточки (0.9.16): листание успевает отменить. */
        internal const val PREPARE_DELAY_MS = 40L
        /** Заранее собранная карточка годна не дольше (долгое удержание — карточка удаляется). */
        internal const val PREPARED_MAX_AGE_MS = 1_500L
    }

    fun dispatchTouch(event: MotionEvent): Boolean? =
        modernWindowInput.dispatch(event) ?: sensorWindowInput.dispatch(event)

    fun backgroundTouch(event: MotionEvent) {
        if (event.action == MotionEvent.ACTION_DOWN) {
            val hit = findViewAt(event.x, event.y)
            if (hit == null || hit == dimOverlay) {
                if (isEditMode) host.exitEdit()
                else {
                    longPressRunnable = Runnable { host.requestEdit() }
                    handler.postDelayed(longPressRunnable!!, EDIT_LONG_PRESS_MS)
                }
            }
        } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
            longPressRunnable?.let { handler.removeCallbacks(it) }
        }
    }

    /** Под точкой есть плитка (а не пустое место или затемнение). */
    fun hasTileAt(x: Float, y: Float) = findViewAt(x, y).let { it != null && it != dimOverlay }

    /** Текущая страница (0 — главная); хранится во ViewModel и переживает поворот. */
    var currentPage: Int
        get() = viewModel.currentPage
        private set(value) { viewModel.currentPage = value }

    /** Число страниц: явно созданные (в том числе пустые) и все, где есть плитки; минимум одна. */
    fun pageCount(): Int = maxOf(1, pagePrefs().getInt(PREF_PAGE_COUNT, 1),
        (tileManager.getAllTiles().maxOfOrNull { it.page } ?: 0) + 1).coerceAtMost(ConfigImport.MAX_PAGES)

    /** Новая пустая страница справа; возвращает её номер. */
    fun addPage(): Int {
        val index = pageCount()
        // Предел страниц общий с импортом настроек: сверх него — последняя, новая не создаётся.
        if (index >= ConfigImport.MAX_PAGES) return index - 1
        pagePrefs().edit { putInt(PREF_PAGE_COUNT, index + 1) }
        return index
    }

    private fun pagePrefs() = activity.getSharedPreferences("dashboard_prefs", android.content.Context.MODE_PRIVATE)

    fun showPage(page: Int) {
        currentPage = page.coerceIn(0, pageCount() - 1)
        currentPart = 0
        refreshBottomPanel()
        host.pageChanged()
    }

    // ===== Экраны: страницы и их продолжения в вертикальном положении (0.9.19, docs/adaptive-layout.md) =====
    private val screens by lazy { PanelScreens(activity.resources.displayMetrics.density) }

    /** Часть страницы в портрете (0 — первая); в горизонтали всегда 0. */
    private var currentPart: Int
        get() = viewModel.currentPart
        set(value) { viewModel.currentPart = value }

    private fun plan(page: Int) = screens.plan(tileManager.getAllTiles(), page, screenW, screenH)

    /** Все экраны по порядку листания: (страница, часть). */
    private fun screenList(): List<Pair<Int, Int>> =
        (0 until pageCount()).flatMap { page -> (0 until (plan(page)?.parts ?: 1)).map { page to it } }

    fun screenCount() = screenList().size

    fun screenIndex(): Int = screenList().indexOf(currentPage to currentPart).coerceAtLeast(0)

    /**
     * [keepVideo] — листание: плитки камер ушедшей страницы не закрываются сразу, а ждут в [DoorbellMove] ([DoorbellMove.HOLD_MS]):
     * вернулись — видео на месте, без нового подключения и чёрной плитки.
     */
    fun showScreen(index: Int, keepVideo: Boolean = false) {
        val list = screenList()
        val (page, part) = list[index.coerceIn(0, list.size - 1)]
        currentPage = page
        currentPart = part
        keepParkedVideo = keepVideo
        try { refreshBottomPanel() } finally { keepParkedVideo = false }
        host.pageChanged()
    }
    private var keepParkedVideo = false

    /**
     * Листание закончилось на странице из превью [container]: её плитки камер уже показывают видео — страница возьмёт их же
     * ([DoorbellMove]), а не создаст новые с чёрной картинкой. Плитка превью убирается целиком: под ней сразу настоящая.
     */
    fun parkPeekVideo(container: FrameLayout) {
        for (i in container.childCount - 1 downTo 0) {
            val tile = container.getChildAt(i) as? ViewGroup ?: continue
            val id = tile.tag as? String ?: continue
            val card = tile.findViewWithTag<DoorbellCard>("door_compact") ?: continue
            DoorbellMove.park(id, card)
            container.removeView(tile)
        }
    }

    /** Плитки контейнера на экране (страница, часть) — с местом и размером этого экрана. */
    private fun tilesOnScreen(container: String, page: Int, part: Int): List<TileEntity> {
        val base = tileManager.getTilesByContainer(container).filter { it.page == page }
        val plan = plan(page) ?: return base
        return base.mapNotNull { tile ->
            val place = plan.places[tile.id] ?: return@mapNotNull null
            if (PortraitLayout.visible(place, part)) screens.effective(tile, place) else null
        }
    }

    /** В портрете открыта своя раскладка страницы — её можно вернуть к автоматической. */
    fun hasCustomPortrait() = plan(currentPage)?.custom == true

    fun resetPortraitLayout() {
        val page = currentPage
        val tiles = tileManager.loadTiles().map { if (it.page == page && it.portrait.isNotEmpty()) it.copy(portrait = "") else it }
        tileManager.saveTiles(tiles)
        currentPart = 0
        refreshBottomPanel()
        host.pageChanged()
    }

    /**
     * Правка в портрете: при первой правке страницы её текущая (автоматическая) раскладка целиком становится своей
     * (иначе остальные плитки «поехали» бы), затем меняется место плитки [id]. Горизонтальные x/y не трогаются.
     */
    private fun writePortrait(id: String, change: (PortraitLayout.Place) -> PortraitLayout.Place): Boolean {
        val plan = plan(currentPage) ?: return false
        val tiles = tileManager.loadTiles().toMutableList()
        var found = false
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.page != currentPage || !tile.enabled) continue
            val place = plan.places[tile.id] ?: continue
            val next = if (tile.id == id) change(place).also { found = true } else place
            if (tile.id == id || tile.portrait.isEmpty()) tiles[i] = tile.copy(portrait = next.json())
        }
        if (!found) return false
        tileManager.saveTiles(tiles)
        return true
    }

    /**
     * Превью соседней страницы на время листания: те же плитки и уже известные данные, но без регистрации
     * в панели — после листания страница строится заново обычным путём.
     */
    fun renderPeek(screen: Int, container: FrameLayout) {
        container.removeAllViews()
        val (page, part) = screenList().let { it[screen.coerceIn(0, it.size - 1)] }
        tilesOnScreen("grid", page, part).forEach { tile ->
            val card = createSensorView(tile)
            placeTile(card, tile.x.toFloat(), tile.y.toFloat(), card.layoutParams.width, card.layoutParams.height)
            container.addView(card)
        }
        tilesOnScreen("bottom_panel", page, part).forEach { tile ->
            val button = createTileButton(tile)
            val size = getButtonSize(tile)
            button.layoutParams = FrameLayout.LayoutParams(size, size)
            placeTile(button, tile.x.toFloat(), tile.y.toFloat(), size, size)
            container.addView(button)
        }
        contentController.updateSensorDisplay(container)
        contentController.updateClockViews(container)
    }

    /** Перенос плитки на соседнюю страницу (удержание у края в режиме редактирования). */
    private fun moveTileToPage(id: String, direction: Int) {
        if (plan(currentPage) != null) { moveTileToScreen(id, direction); return }
        val target = currentPage + direction
        if (target < 0 || target >= pageCount()) return
        if (!host.adminAction { if (writePage(id, target, direction)) showPage(target) }) return
        if (writePage(id, target, direction)) showPage(target)
    }

    /**
     * Портрет: соседний экран той же страницы — меняется только часть (своя раскладка, у края, с которого пришла);
     * другая страница — как в горизонтали, а на новой странице плитка встаёт на свободное место.
     */
    private fun moveTileToScreen(id: String, direction: Int) {
        val list = screenList()
        val target = list.getOrNull(screenIndex() + direction) ?: return
        val apply = {
            val ok = if (target.first == currentPage) {
                writePortrait(id) { place ->
                    val x = if (direction > 0) screens.margin else screenW - place.w - screens.margin
                    if (place.part == PortraitLayout.ALL_PARTS) place else place.copy(x = x, part = target.second)
                }
            } else writePage(id, target.first, direction, clearPortrait = true)
            if (ok) showScreen(screenList().indexOf(target).coerceAtLeast(0))
        }
        if (!host.adminAction { apply() }) return
        apply()
    }

    /** Страница и x — одной записью; на новой странице плитка встаёт у края, с которого пришла. */
    private fun writePage(id: String, target: Int, direction: Int, clearPortrait: Boolean = false): Boolean {
        val tiles = tileManager.loadTiles().toMutableList()
        val index = tiles.indexOfFirst { it.id == id }
        if (index < 0) return false
        val tile = tiles[index]
        // x — горизонтальный: в портрете ширина горизонтального экрана — бо́льшая сторона.
        val landscapeW = maxOf(screenW, screenH)
        val width = TilePlacement.displaySize(tile.container, tile.config, landscapeW, minOf(screenW, screenH)).width
        val x = if (direction > 0) 20 else landscapeW - width - 20
        tiles[index] = tile.copy(page = target, x = x, portrait = if (clearPortrait) "" else tile.portrait)
        tileManager.saveTiles(tiles)
        return true
    }

    /**
     * Перед пересозданием экрана (поворот): раскрытая Modern-карточка запоминается и открывается снова на новом
     * экране — как у Apple Home / Google Home карточка не закрывается от поворота (0.9.19).
     */
    fun rememberForRecreation(changingConfigurations: Boolean) {
        viewModel.reopenExpansion = modernExpansion.tileId
            ?.takeIf { changingConfigurations && modernExpansion.isOpen && !isEditMode }
        if (changingConfigurations) parkVideoCards()
    }

    /**
     * Поворот: карточки домофона и камер (раскрытая и плитки этой страницы) не закрываются со старым экраном, а
     * переезжают на новый ([DoorbellMove]) — видео не подключается заново, разговор не обрывается. Сначала раскрытая:
     * раскрытие при этом возвращает плитке обычный вид.
     */
    private fun parkVideoCards() {
        val open = viewModel.reopenExpansion
        if (open != null) (modernExpansion.card as? DoorbellCard)?.let { card ->
            // В пути — до снятия с экрана: иначе снятие закрыло бы плеер и разговор (найдено на эмуляторе).
            card.prepareMove()
            if (modernExpansion.release() === card) DoorbellMove.park(open, card)
        }
        parkCompactCards()
    }

    /** Плитки домофона и камер этой панели — в [DoorbellMove]: новая раскладка возьмёт их с живым видео. */
    private fun parkCompactCards() {
        renderedViews.forEach { (tileId, view) ->
            (view as? ViewGroup)?.findViewWithTag<DoorbellCard>("door_compact")?.let { DoorbellMove.park(tileId, it) }
        }
    }

    private fun reopenAfterRecreation() {
        val id = viewModel.reopenExpansion ?: return
        viewModel.reopenExpansion = null
        // После первого кадра нового экрана: снимок фона для размытия берётся уже с нарисованной панели.
        bottomPanel.postOnAnimation {
            bottomPanel.postOnAnimation {
                val view = renderedViews[id]?.takeIf { it.parent === bottomPanel }
                val tile = tileManager.getAllTiles().find { it.id == id && isModern(it.type) }
                if (!isEditMode && !hasExpansion() && view != null && tile != null) expandModernBattery(tile, view)
                // Раскрытая карточка домофона, которую не взяли (не раскрылась, плитка на другой части экрана), — закрыть
                // сразу: иначе её звук и разговор шли бы ещё несколько секунд без экрана (независимое ревью 24.11.2026).
                DoorbellMove.dropExpanded("после поворота панель её не раскрыла")
            }
        }
    }

    /** Раскрыт виджет или идёт изменение размера: навигационные жесты в это время не работают. */
    fun hasExpansion() = isResizing || expandedGroupId != null || expandedSensorView != null ||
        modernExpansion.isOpen || modernGroup.isOpen

    private fun findViewAt(x: Float, y: Float): View? {
        for (i in bottomPanel.childCount - 1 downTo 0) {
            val child = bottomPanel.getChildAt(i)
            if (child.isVisible &&
                x >= child.x && x <= child.x + child.width &&
                y >= child.y && y <= child.y + child.height
            ) return child
        }
        return null
    }

    fun refreshBottomPanel() {
        // Форматирование нового дерева должно учитывать уже изменённые настройки.
        host.readPreferences()
        // Открытая Modern-панель переживает перестроение дерева и пересоздание экрана (поворот).
        val keepModernGroup = (if (modernGroup.isOpen) modernGroup.tileId else viewModel.openModernGroup)
            ?.takeIf { !isEditMode }
            ?.let { id -> tileManager.getAllTiles().find { it.id == id && it.type == "group" && TileButtonStyle.isModern(it.type, it.config) } }
        // Плитки видео переживают перестроение: панель строится заново и при возврате на экран (onResume), и после
        // поворота — видео не подключается заново. Не понадобились (плитку удалили, другая страница) — закрываются ниже.
        parkCompactCards()
        clearPanel(keepModernGroup = keepModernGroup != null && modernGroup.isOpen)
        bottomPanel.removeAllViews()

        val page = currentPage
        // После поворота в горизонталь (или удаления плиток) части может уже не быть.
        currentPart = currentPart.coerceIn(0, (plan(page)?.parts ?: 1) - 1)
        val part = currentPart
        val tiles = tilesOnScreen("bottom_panel", page, part)
        // Состояния удалённых плиток «Электропитание Modern» не накапливаются.
        viewModel.retainPowerTrackers(tileManager.getAllTiles().filter { it.type == PowerModernConfig.TYPE }.mapTo(HashSet()) { it.id })
        viewModel.retainInverterTrackers(tileManager.getAllTiles().filter { it.type == InverterModernConfig.TYPE }.mapTo(HashSet()) { it.id })
        // «Энергоцентр»: запись истории, оповещения и автоматика идут по настройкам плиток, на какой бы странице они ни были.
        viewModel.energy.attach(activity.applicationContext)
        tileManager.getAllTiles().filter { it.type == EnergyConfig.TYPE }.map { it.id }.toSet().let { ids -> viewModel.energyTabs.keys.retainAll(ids) }   // вкладки удалённых плиток не копятся (EC-AUD-034)
        viewModel.energy.setConfigs(tileManager.getAllTiles().filter { it.type == EnergyConfig.TYPE }.map { energyConfigs.of(it) })
        viewModel.energy.onChanged = ::energyChanged

        // Сенсоры
        tilesOnScreen("grid", page, part).forEach { tile ->
            val card = createSensorView(tile)
            placeTile(card, tile.x.toFloat(), tile.y.toFloat(), card.layoutParams.width, card.layoutParams.height)
            bottomPanel.addView(card)
            renderedViews[tile.id] = card
        }

        // Кнопки
        tiles.forEach { tile ->
            val btn = createTileButton(tile)
            val sz = getButtonSize(tile)
            btn.layoutParams = FrameLayout.LayoutParams(sz, sz)
            placeTile(btn, tile.x.toFloat(), tile.y.toFloat(), sz, sz)
            bottomPanel.addView(btn)
            renderedViews[tile.id] = btn
        }

        // Настройки и «+» теперь в боковой панели (SideDrawer), поверх плиток их больше нет.

        if (keepModernGroup == null) {
            viewModel.openModernGroup = null
        } else {
            (renderedViews[keepModernGroup.id] as? ModernTileView)?.let { source ->
                val entries = modernEntries(keepModernGroup)
                if (modernGroup.isOpen) modernGroup.reattach(source, keepModernGroup.title, entries)
                // После пересоздания Activity — сразу открытая панель, без повторного вступления.
                else bottomPanel.post {
                    if (source.parent === bottomPanel && !isEditMode && viewModel.openModernGroup == keepModernGroup.id) {
                        modernGroup.open(keepModernGroup.id, keepModernGroup.title, entries, source, animate = false)
                    }
                }
            } ?: modernGroup.clear()
        }

        // Используем уже полученные значения, не ожидая следующего события или тика часов.
        contentController.updateSensorDisplay()
        contentController.updateClockViews()
        host.updateHint()
        if (!keepParkedVideo) DoorbellMove.closeUnusedTiles()
        reopenAfterRecreation()
    }

    private fun getButtonSize(tile: TileEntity): Int =
        TilePlacement.displaySize("bottom_panel", tile.config, screenW, screenH).width

    private fun placeTile(view: View, x: Float, y: Float, width: Int = view.width, height: Int = view.height) {
        val (safeX, safeY) = TilePlacement.position(x, y, width, height, screenW, screenH)
        view.x = safeX
        view.y = safeY
    }

    private fun createSensorView(tile: TileEntity): View {
        val (savedWidth, savedHeight) = TilePlacement.displaySize("grid", tile.config, screenW, screenH)
        if (isModern(tile.type)) return createModernBatteryView(tile, savedWidth, savedHeight)

        val card = SensorCardFactory.createBase(activity, tile.id, tile.type, savedWidth, savedHeight)
        if (tile.type == "battery") {
            // Устанавливаем заполнение из уже известных состояний, не дожидаясь нового события HA.
            contentController.updateBatteryWidget(tile, card)
        }
        val views = SensorCardFactory.addContent(
            activity, card, tile.type, tile.title, tile.fontSize, savedHeight, isEditMode
        )
        val resizeHandle = views.resizeHandle

        // Перетаскивание и раскрытие
        setupSensorTouch(card, tile)

        resizeHandlers += SensorResizeHandler(
            card, resizeHandle, tile.type, screenW, screenH,
            onResizingChanged = { isResizing = it },
            saveSize = { width, height -> saveSensorSize(tile.id, width, height) }
        )

        return card
    }

    private fun saveSensorSize(tileId: String, width: Int, height: Int): Boolean {
        // Без действующего доступа размер откатывается (false); при отключённом PIN применяется после проверки.
        if (!host.adminAction { if (writeSensorSize(tileId, width, height)) refreshBottomPanel() }) return false
        return writeSensorSize(tileId, width, height)
    }

    private fun writeSensorSize(tileId: String, width: Int, height: Int): Boolean {
        if (plan(currentPage) != null) return writePortrait(tileId) { it.copy(w = width, h = height) }
        // Читаем актуальную плитку на UP, не сохраняя старую копию из начала жеста.
        val tiles = tileManager.loadTiles().toMutableList()
        val idx = tiles.indexOfFirst { it.id == tileId }
        if (idx < 0) return false
        val currentTile = tiles[idx]
        val config = try {
            JSONObject(currentTile.config)
        } catch (_: org.json.JSONException) {
            Toast.makeText(activity, "Не удалось сохранить размер: повреждены настройки плитки", Toast.LENGTH_SHORT).show()
            return false
        }
        config.put("button_size", width)
        config.put("widget_height", height)
        tiles[idx] = currentTile.copy(config = config.toString())
        tileManager.saveTiles(tiles)
        return true
    }

    private fun expandSensor(tile: TileEntity, source: View) {
        val original = SensorExpansionSession.Bounds.of(source)

        val idsToShow = contentController.getExpandedSensorIds(tile)

        // Обновляем содержимое виджета (табличный вид)
        val container = source.findViewWithTag<LinearLayout>("sensor_text_container")
        if (container != null) {
            if (tile.type == "weather") {
                contentController.buildWeatherDetailedContent(tile, container)
            } else {
                contentController.buildSensorContent(tile, idsToShow, true, container)
            }
        }

        // Ограничиваем максимальные размеры (90% экрана)
        val maxW = (screenW * 0.9f).toInt()
        val maxH = (screenH * 0.8f).toInt()

        // Измеряем контент с ограничением
        container.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
        )

        val neededW = container.measuredWidth + 60
        val neededH = container.measuredHeight + 60

        // Вычисляем целевую позицию (стараемся центрировать относительно исходной точки)
        var targetX = original.x - (neededW - original.width) / 2f
        var targetY = original.y - (neededH - original.height) / 2f

        // Сохраняем прежние отступы от краёв экрана в px.
        if (targetX < 10f) targetX = 10f
        if (targetX + neededW > screenW - 10) targetX = (screenW - neededW - 10).toFloat()
        if (targetY < 10f) targetY = 10f
        if (targetY + neededH > screenH - 70) targetY = (screenH - neededH - 70).toFloat()

        sensorExpansion.expand(source,
            SensorExpansionSession.Bounds(neededW, neededH, targetX, targetY), ::collapseSensor)
    }

    private fun resetSensorCollapseTimer() = sensorExpansion.touch()

    private fun collapseSensor() {
        val source = expandedSensorView ?: return
        sensorWindowInput.clear()
        weatherForecastScroll.clear()
        val tile = tileManager.getAllTiles().find { it.id == source.tag as? String }
        if (tile == null) {
            clearSensorExpansion()
            return
        }
        val target = checkNotNull(sensorExpansion.original)
        val idsToShow = contentController.getCollapsedSensorIds(tile)

        val container = source.findViewWithTag<LinearLayout>("sensor_text_container")
        if (container != null) {
            if (tile.type == "weather") {
                // В начале сворачивания высота View ещё развёрнутая; шрифт нужен для исходной высоты.
                SensorCardFactory.buildCollapsedWeatherContent(activity, container, target.height)
            } else {
                contentController.buildSensorContent(tile, idsToShow, false, container)
            }
        }

        sensorExpansion.collapse { view ->
            // Только живое дерево с актуальной плиткой снова получает ввод.
            if (view.parent === bottomPanel) {
                tileManager.getAllTiles().find { it.id == tile.id }?.let {
                    setupSensorTouch(view, it)
                }
            }
        }
        if (tile.type == "weather") {
            // Только после сброса режима раскрытия, иначе updateWeatherViews снова построит прогноз.
            contentController.updateWeatherViews()
        }
    }

    private fun setupSensorTouch(card: View, tile: TileEntity) {
        val editDrag = bindEditDrag(card, tile.id)
        var startX = 0f
        var startY = 0f
        var hasMoved = false
        var gestureActive = false

        card.setOnTouchListener { view, event ->
            if (isResizing) return@setOnTouchListener true
            if (isEditMode) return@setOnTouchListener editDrag.onTouch(event)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    gestureActive = true
                    hasMoved = false
                    startX = event.rawX
                    startY = event.rawY
                    if (isModern(tile.type)) startPreparing(tile.id, view)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gestureActive) return@setOnTouchListener true
                    if (kotlin.math.abs(event.rawX - startX) > 10 ||
                        kotlin.math.abs(event.rawY - startY) > 10) {
                        if (!hasMoved) cancelPreparing(view)
                        hasMoved = true
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!gestureActive) return@setOnTouchListener true
                    gestureActive = false
                    if (hasMoved) cancelPreparing(view)
                    view.performClick()
                    if (!hasMoved && isModern(tile.type)) {
                        // Актуальная плитка: настройки могли измениться после построения дерева.
                        if (expandedSensorView != null) collapseSensor()
                        else tileManager.getAllTiles().find { it.id == tile.id }?.let { expandModernBattery(it, view) }
                    } else if (!hasMoved && tile.type != "clock") {
                        if (expandedSensorView != null && expandedSensorView != view) collapseSensor()
                        else expandSensor(tile, view)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    gestureActive = false
                    hasMoved = false
                    cancelPreparing(view)
                    true
                }
                else -> false
            }
        }
    }

    private fun createTileButton(tile: TileEntity): View {
        val sz = getButtonSize(tile)
        if (TileButtonStyle.isModern(tile.type, tile.config)) return createModernTile(tile, sz)
        return TileButtonFactory.create(activity, tile.title, tile.id, sz, ButtonCommandAppearance.OFF).apply {
            renderTileButton(this, tile)
            if (tile.type == "group") setupGroupTouch(tile, this)
            else setupButtonTouch(tile, this)
        }
    }

    private fun createModernTile(tile: TileEntity, size: Int): View {
        val kind = if (tile.type == "group") ModernTileView.Kind.GROUP else ModernTileView.Kind.SINGLE
        return ModernTileView(activity, kind).apply {
            tag = tile.id
            layoutParams = FrameLayout.LayoutParams(size, size)
            editOutline = isEditMode
            bind(modernModel(tile), animate = false)
            if (tile.type == "group") setupGroupTouch(tile, this)
            else setupButtonTouch(tile, this)
        }
    }

    /** Устройства группы в порядке конфигурации; повреждённая конфигурация — пустой список. */
    // Настройки плиток разбираются один раз на версию, а не на каждое событие HA.
    private val iconConfigs = ParsedTileConfig { ModernIcon.fromConfig(it) }
    private val buttonEntities = ParsedTileConfig { TileButtonConfig.entityId(it) }
    private val groupEntries = ParsedTileConfig { config ->
        val group = (TileButtonConfig.group(config) as? ButtonConfigResult.Valid)?.value
        group?.entityIds?.mapIndexed { i, id -> ModernGroupPanel.Entry(id, group.childNames[i]) }.orEmpty()
    }
    private val livePower = ParsedTileConfig { config -> LivePowerConfig.read(config) }
    private val childPower = ParsedTileConfig { config ->
        val json = runCatching { JSONObject(config).optJSONObject("child_power") }.getOrNull()
        json?.keys()?.asSequence()?.associateWith { LivePowerConfig.read(json.optJSONObject(it)) }.orEmpty()
    }
    private val batteryConfigs = ParsedTileConfig { BatteryModernConfig.from(it) }
    private val powerConfigs = ParsedTileConfig { PowerModernConfig.from(it) }
    private val climateConfigs = ParsedTileConfig { HomeClimateConfig.from(it) }
    private val inverterConfigs = ParsedTileConfig { InverterModernConfig.from(it) }
    private val energyConfigs = ParsedTileConfig { EnergyConfig.from(it) }
    private val parsedConfigs = listOf(iconConfigs, buttonEntities, groupEntries, livePower, childPower,
        batteryConfigs, powerConfigs, climateConfigs, inverterConfigs, energyConfigs)

    private fun modernEntries(tile: TileEntity): List<ModernGroupPanel.Entry> = groupEntries.of(tile)

    private fun modernIcon(entityId: String, hint: String? = null) =
        ModernIcon.forEntity(entityId, viewModel.devices.entityAttributes[entityId], hint)

    private fun recentFailure(entityId: String) =
        viewModel.commands.recentFailure(entityId, ModernTileView.ERROR_MS)

    /**
     * Только подтверждённые факты HA: Modern не рисует предполагаемый ON/OFF. Ожидание и ошибка —
     * отдельные признаки по entity ID, цвет от них не меняется.
     */
    internal fun modernModel(tile: TileEntity): ModernTileView.Model {
        // Выбор пользователя из редактора; без него — прежний автоподбор.
        val chosen = iconConfigs.of(tile)
        if (tile.type == "group") {
            val ids = modernEntries(tile).map { it.entityId }
            val states = ids.map { viewModel.devices.confirmedState(it) }
            // Пока не все участники подтвердили общую команду, родитель показывает её цель (0.9.20): поздний или
            // застрявший ответ одного реле не «откатывает» всю группу. Ожидание — только на миниатюре этого реле.
            val state = when (viewModel.commands.groupTarget(tile.id)) {
                "on" -> ConfirmedState.ON
                "off" -> ConfirmedState.OFF
                else -> when {
                    ConfirmedState.ON in states -> ConfirmedState.ON
                    ConfirmedState.OFF in states || ids.isEmpty() -> ConfirmedState.OFF
                    else -> ConfirmedState.UNAVAILABLE
                }
            }
            val items = ids.mapIndexed { i, id ->
                ModernTileView.Item(chosen ?: modernIcon(id), states[i], recentFailure(id), viewModel.commands.pendingFor(id)?.startedAtMs)
            }
            return ModernTileView.Model(tile.title, ModernIcon.EMPTY_GRID, state, null, null, items, groupIcon = chosen)
        }
        val id = (buttonEntities.of(tile) as? ButtonConfigResult.Valid)?.value
            ?: return ModernTileView.Model(tile.title, chosen ?: ModernIcon.POWER, ConfirmedState.OFF)
        // Gson оставляет null в поле, которого нет в старой записи, даже если тип не nullable.
        val hint = (tile.icon as String?)?.takeIf { it.isNotBlank() }
        return ModernTileView.Model(
            tile.title, chosen ?: modernIcon(id, hint), viewModel.devices.confirmedState(id),
            viewModel.commands.pendingFor(id)?.startedAtMs, recentFailure(id),
            powerText = powerText(livePower.of(tile))
        )
    }

    /** Дочерняя кнопка панели: свой spinner — и при индивидуальной, и при общей команде группы (0.9.20). */
    private fun modernChildModel(tileId: String, entityId: String, name: String): ModernTileView.Model {
        val tile = tileManager.getAllTiles().find { it.id == tileId }
        val icon = tile?.takeIf { it.type == "group" }?.let { iconConfigs.of(it) }
        return ModernTileView.Model(
            name, icon ?: modernIcon(entityId), viewModel.devices.confirmedState(entityId),
            viewModel.commands.pendingFor(entityId)?.startedAtMs, recentFailure(entityId),
            powerText = powerText(tile?.let { childPower.of(it)[entityId] } ?: LivePowerConfig())
        )
    }

    private fun powerText(config: LivePowerConfig) = config.text(viewModel.devices.singleStates,
        viewModel.devices.entityAttributes, viewModel.devices.staleEntities)

    private fun renderTileButton(button: Button, tile: TileEntity) {
        val ids = if (tile.type == "group") {
            val result = TileButtonConfig.group(tile.config)
            if (result is ButtonConfigResult.Valid) {
                viewModel.groupIsOn(tile.id, result.value.entityIds)
                result.value.entityIds
            } else emptyList()
        } else listOfNotNull(buttonEntityId(tile))
        val confirmed = when {
            ids.isEmpty() -> ConfirmedState.OFF // Пустая/повреждённая конфигурация не является устройством.
            ids.any { viewModel.devices.confirmedState(it) == ConfirmedState.ON } -> ConfirmedState.ON
            ids.all { viewModel.devices.confirmedState(it) == ConfirmedState.OFF } -> ConfirmedState.OFF
            else -> ConfirmedState.UNAVAILABLE
        }
        if (tile.type == "group") {
            // Classic-группа: родитель показывает цель общей команды, без «Выполняется…» за всех (0.9.20);
            // ожидание и «нет данных» видны у дочерних кнопок раскрытой группы.
            val shown = when (viewModel.commands.groupTarget(tile.id)) {
                "on" -> ConfirmedState.ON
                "off" -> ConfirmedState.OFF
                else -> confirmed
            }
            ButtonCommandAppearance.render(button, tile.title, shown, null, isGroup = true)
            return
        }
        val pending = ids.firstNotNullOfOrNull { viewModel.commands.pendingFor(it) }
        ButtonCommandAppearance.render(button, tile.title, confirmed, pending, isGroup = false)
    }

    private fun buttonEntityId(tile: TileEntity, reportError: Boolean = false): String? {
        return when (val result = TileButtonConfig.entityId(tile.config)) {
            is ButtonConfigResult.Valid -> result.value.also {
                if (it == null && reportError) {
                    Toast.makeText(activity, "У кнопки не выбрано устройство.", Toast.LENGTH_SHORT).show()
                }
            }
            ButtonConfigResult.Invalid -> {
                if (reportError) showButtonConfigError()
                null
            }
        }
    }

    private fun groupForAction(tile: TileEntity): TileButtonConfig.Group? {
        return when (val result = TileButtonConfig.group(tile.config)) {
            is ButtonConfigResult.Valid -> {
                if (result.value.entityIds.isEmpty()) {
                    Toast.makeText(activity, "В группе не выбраны устройства.", Toast.LENGTH_SHORT).show()
                    null
                } else result.value
            }
            ButtonConfigResult.Invalid -> {
                showButtonConfigError()
                null
            }
        }
    }

    private fun showButtonConfigError() {
        Toast.makeText(activity, "Не удалось прочитать конфигурацию плитки. Откройте настройки.",
            Toast.LENGTH_SHORT).show()
    }

    private fun setupGroupTouch(tile: TileEntity, button: View) {
        val editDrag = bindEditDrag(button, tile.id)
        val modern = button is ModernTileView
        var pressRunnable: Runnable? = null
        var startX = 0f
        var startY = 0f
        var hasMoved = false
        var gestureActive = false
        var holdFired = false
        // Системная длительность долгого нажатия (меняется в специальных возможностях Android).
        val holdMs = android.view.ViewConfiguration.getLongPressTimeout().toLong()
        fun hold(view: View) {
            holdFired = true
            if (view is ModernTileView) {
                if (modernGroup.isOpen && modernGroup.tileId == tile.id) modernGroup.close()
                else expandModernGroup(tile, view)
            } else if (expandedGroupId == tile.id) collapseChildButtons()
            else expandChildButtons(tile, view as Button)
        }

        button.setOnTouchListener { view, event ->
            if (isEditMode) return@setOnTouchListener editDrag.onTouch(event)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    pressRunnable?.let { handler.removeCallbacks(it) }
                    gestureActive = true
                    hasMoved = false
                    holdFired = false
                    startX = event.rawX
                    startY = event.rawY
                    if (modern) ModernPress.handle(view, event, enabled = true)
                    pressRunnable = Runnable {
                        if (gestureActive) hold(view)
                    }.also { handler.postDelayed(it, holdMs) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gestureActive) return@setOnTouchListener true
                    if (kotlin.math.abs(event.rawX - startX) > 10 ||
                        kotlin.math.abs(event.rawY - startY) > 10) {
                        hasMoved = true
                        pressRunnable?.let { handler.removeCallbacks(it) }
                        if (modern) ModernPress.release(view)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!gestureActive) return@setOnTouchListener true
                    gestureActive = false
                    if (modern) ModernPress.handle(view, event, enabled = true)
                    view.performClick()
                    pressRunnable?.let { handler.removeCallbacks(it) }
                    pressRunnable = null
                    // Удержание дольше порога — всегда раскрытие, даже если главный поток не успел выполнить таймер;
                    // иначе долгое нажатие переключало бы устройства группы.
                    if (!hasMoved && !holdFired && event.eventTime - event.downTime >= holdMs) hold(view)
                    val expanded = if (modern) modernGroup.tileId == tile.id else expandedGroupId == tile.id
                    if (!hasMoved && !expanded && !holdFired) {
                        if (modern) ModernPress.haptic(view)
                        toggleGroup(tile.id)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (modern) ModernPress.handle(view, event, enabled = true)
                    pressRunnable?.let { handler.removeCallbacks(it) }
                    pressRunnable = null
                    gestureActive = false
                    hasMoved = false
                    true
                }
                else -> false
            }
        }
    }

    // Обработчик касаний возвращает false: клик идёт штатно через View.onTouchEvent → performClick.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupButtonTouch(
        tile: TileEntity,
        button: View
    ) {
        val modern = button is ModernTileView
        button.setOnClickListener {
            if (!isEditMode) {
                val eid = buttonEntityId(tile, reportError = true)
                if (eid != null) {
                    if (modern) ModernPress.haptic(button)
                    viewModel.commands.toggleSingle(eid)
                }
            }
        }

        val editDrag = bindEditDrag(button, tile.id)
        button.setOnTouchListener { view, event ->
            if (isEditMode) editDrag.onTouch(event)
            else {
                if (modern) ModernPress.handle(view, event, enabled = true)
                false
            }
        }
    }

    private fun expandModernGroup(tile: TileEntity, source: ModernTileView) {
        // Тот же разбор конфигурации, что и у Classic; пустая группа открывает панель с подписью.
        if (TileButtonConfig.group(tile.config) is ButtonConfigResult.Invalid) { showButtonConfigError(); return }
        collapseChildButtons()
        collapseSensor()
        collapseModernBattery()
        ModernPress.release(source)
        ModernPress.haptic(source)
        viewModel.openModernGroup = tile.id
        modernGroup.open(tile.id, tile.title, modernEntries(tile), source, animate = true)
    }

    private fun bindEditDrag(view: View, tileId: String): TileEditDragHandler {
        editDragHandlers.remove(view)?.dispose()
        return TileEditDragHandler(view, handler, screenW, screenH,
            onTap = { host.editTile(tileId) },
            onDrop = { x, y -> savePosition(tileId, x, y) },
            onEdge = { direction -> handler.post { moveTileToPage(tileId, direction) } }
        ).also { editDragHandlers[view] = it }
    }

    /** false — перенос не сохранён (нет доступа), плитка возвращается на место. */
    private fun savePosition(id: String, x: Int, y: Int): Boolean {
        if (!host.adminAction { writePosition(id, x, y); refreshBottomPanel() }) return false
        writePosition(id, x, y)
        return true
    }

    private fun writePosition(id: String, x: Int, y: Int) {
        if (plan(currentPage) != null) { writePortrait(id) { it.copy(x = x, y = y) }; return }
        val tiles = tileManager.loadTiles().toMutableList()
        val idx = tiles.indexOfFirst { it.id == id }
        if (idx >= 0) {
            tiles[idx] = tiles[idx].copy(x = x, y = y)
            tileManager.saveTiles(tiles)
        }
    }

    fun createSettingsButton(): Button {
        return Button(activity).apply {
            text = "⚙"
            elevation = 8f
            background = ResourcesCompat.getDrawable(resources, R.drawable.bg_button_rounded, null)
            background?.setTint(ContextCompat.getColor(activity, R.color.modern_pill))
            setTextColor(DuskTile.TEXT)
            textSize = 28f
            gravity = Gravity.CENTER
            setOnClickListener {
                host.settings()
            }
        }
    }

    fun createAddButton(): Button {
        return Button(activity).apply {
            text = "+"
            elevation = 8f
            background = ResourcesCompat.getDrawable(resources, R.drawable.bg_button_rounded, null)
            background?.setTint(ContextCompat.getColor(activity, R.color.modern_accent))
            setTextColor(ContextCompat.getColor(activity, R.color.modern_on_accent))
            textSize = 32f
            gravity = Gravity.CENTER
            setOnClickListener {
                host.addTile()
            }
        }
    }

    private fun expandChildButtons(tile: TileEntity, src: Button) {
        // Проверяем весь список до изменения интерфейса и создания обработчиков дочерних кнопок.
        val group = groupForAction(tile) ?: return
        val ids = group.entityIds
        collapseChildButtons()

        expandedGroupId = tile.id
        expandedSourceButton = src
        expandedTile = tile

        val bs = getButtonSize(tile)
        val loc = IntArray(2)
        src.getLocationOnScreen(loc)
        val cx = loc[0] + src.width / 2
        val top = loc[1]

        val cnt = ids.size
        val max = 5
        val fst = if (cnt <= max) cnt else (cnt + 1) / 2
        val snd = cnt - fst

        var s1 = cx - fst * (bs + 12) / 2
        var s2 = cx - snd * (bs + 12) / 2
        if (s1 < 0) s1 = 8
        if (s1 + fst * (bs + 12) > screenW) s1 = screenW - fst * (bs + 12) - 8
        if (s2 < 0) s2 = 8
        if (s2 + snd * (bs + 12) > screenW) s2 = screenW - snd * (bs + 12) - 8

        val rws = if (cnt <= max) 1 else 2
        val fy = top - (bs + 12) * rws - 12
        val sy = fy + bs + 12
        val afy = if (fy < 50) top + src.height + 12 else fy
        val asy = if (fy < 50) afy + bs + 12 else sy

        expandedChildButtons.clear()
        val rt = findViewById<FrameLayout>(android.R.id.content)

        for (i in 0 until cnt) {
            val eid = ids[i]
            val nm = group.childNames[i]

            val btn = Button(activity).apply {
                text = nm
                tag = eid
                layoutParams = FrameLayout.LayoutParams(bs, bs)
                alpha = 0f; scaleX = 0.5f; scaleY = 0.5f; elevation = 12f
                background = ResourcesCompat.getDrawable(resources, R.drawable.bg_button_rounded, null)
                ButtonCommandAppearance.render(this, nm, viewModel.devices.confirmedState(eid), viewModel.commands.pendingFor(eid))
                typeface = DuskTile.font(activity, 500); textSize = 14f
                gravity = Gravity.CENTER; isAllCaps = false
                setOnClickListener {
                    viewModel.commands.toggleMember(tile.id, eid)
                    updateGroupButtonAppearance(tile.id)
                    resetCollapseTimer()
                }
            }

            val r = if (i < fst) 0 else 1
            val c = if (r == 0) i else i - fst
            btn.x = (if (r == 0) s1 + c * (bs + 12) else s2 + c * (bs + 12)).toFloat()
            btn.y = (if (r == 0) afy else asy).toFloat()

            rt.addView(btn)
            expandedChildButtons.add(btn)

            btn.animate().alpha(0.8f).scaleX(1f).scaleY(1f)
                .setDuration(250).setStartDelay(i * 50L)
                .setInterpolator(DecelerateInterpolator()).start()
        }

        dimOverlay.isVisible = true
        dimOverlay.animate().alpha(0.4f).setDuration(300).start()
        resetCollapseTimer()
    }

    private fun resetCollapseTimer() {
        collapseChildrenRunnable?.let { handler.removeCallbacks(it) }
        collapseChildrenRunnable = Runnable { collapseChildButtons() }
        handler.postDelayed(collapseChildrenRunnable!!, 10000L)
    }

    private fun collapseChildButtons() {
        expandedGroupId = null; expandedSourceButton = null; expandedTile = null
        val rt = findViewById<FrameLayout>(android.R.id.content)
        expandedChildButtons.forEachIndexed { i, b ->
            closingChildButtons.add(b)
            b.animate().alpha(0f).scaleX(0.5f).scaleY(0.5f)
                .setDuration(200).setStartDelay(i * 30L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { rt.removeView(b); closingChildButtons.remove(b) }.start()
        }
        expandedChildButtons.clear()
        dimOverlay.animate().alpha(0f).setDuration(300)
            .withEndAction { dimOverlay.isVisible = false }.start()
        collapseChildrenRunnable?.let { handler.removeCallbacks(it) }
    }

    /** На панели что-то раскрыто: карточка, группа или сенсор. */
    fun isAnythingExpanded() = expandedGroupId != null || expandedSensorView != null || modernExpansion.isOpen || modernGroup.isOpen

    /**
     * «Назад» при раскрытой карточке или группе сворачивает её, а не закрывает панель (найдено агентом 05.11.2026:
     * раньше «Назад» при раскрытой АКБ уводил с панели). false — сворачивать нечего.
     */
    fun collapseOnBack(): Boolean {
        if (!isAnythingExpanded()) return false
        collapseAll()
        return true
    }

    fun collapseAll() {
        collapseSensor()
        collapseModernBattery()
        collapseChildButtons()
        modernGroup.close()
    }

    /** Modern-плитки (АКБ, Электропитание, Часы · Погода · Климат): общие раскрытие, resize, перемещение и редактирование. */
    private fun isModern(type: String) =
        type == BatteryModernConfig.TYPE || type == PowerModernConfig.TYPE || type == HomeClimateConfig.TYPE ||
            type == InverterModernConfig.TYPE || DoorbellConfig.isVideo(type) || type == GateTileConfig.TYPE || type == EnergyConfig.TYPE

    private fun createModernBatteryView(tile: TileEntity, savedWidth: Int, savedHeight: Int): View {
        // «Часы · Погода · Климат» — всегда 2:1 внутри сохранённого прямоугольника; config не переписывается.
        val doorbellAspect = if (DoorbellConfig.isVideo(tile.type)) DoorbellConfig.from(tile.config).aspect else null
        val (width, height) = when {
            tile.type == HomeClimateConfig.TYPE -> HomeClimateConfig.fit(savedWidth, savedHeight)
            // «Домофон» — всегда в пропорции видео (4:3), меняется только размер.
            doorbellAspect != null -> DoorbellConfig.fit(savedWidth, savedHeight, doorbellAspect)
            else -> savedWidth to savedHeight
        }
        val (card, resizeHandle) = when (tile.type) {
            PowerModernConfig.TYPE -> PowerModernCard.createTile(activity, tile.id, width, height, isEditMode)
            HomeClimateConfig.TYPE -> HomeClimateCompactView.createTile(activity, tile.id, width, height, isEditMode)
            InverterModernConfig.TYPE -> InverterModernCard.createTile(activity, tile.id, width, height, isEditMode)
            EnergyConfig.TYPE -> EnergyCenterCard.createTile(activity, tile.id, width, height, isEditMode)
            DoorbellConfig.TYPE -> DoorbellCard.createTile(activity, tile.id, width, height, isEditMode)
            DoorbellConfig.CAMERA_TYPE -> DoorbellCard.createTile(activity, tile.id, width, height, isEditMode, camera = true)
            GateTileConfig.TYPE -> GateTileCard.createTile(activity, tile.id, width, height, isEditMode)
            else -> BatteryModernCard.createTile(activity, tile.id, width, height, isEditMode)
        }
        // «Калитка или ворота» (docs/gate-tz.md, решение 3): удержание — открыть (PIN по выбору), касание — раскрыть.
        card.findViewWithTag<GateTileCard>("gate_compact")?.let { gateCard ->
            gateCard.bind(GateTileConfig.gateId(tile.config), editMode = isEditMode)
            gateCard.onAction = { gate, action -> runGate(gate, action, inRingWindow = false) }
            gateCard.onTap = {
                if (expandedSensorView != null) collapseSensor()
                else tileManager.getAllTiles().find { it.id == tile.id }?.let { expandModernBattery(it, card) }
            }
        }
        // Новая View сразу получает уже подтверждённое оформление (без повторной анимации).
        renderModern(tile, card, animate = false)
        setupSensorTouch(card, tile)
        resizeHandlers += SensorResizeHandler(
            card, resizeHandle, tile.type, screenW, screenH,
            onResizingChanged = { isResizing = it },
            saveSize = { w, h -> saveSensorSize(tile.id, w, h) },
            aspectRatio = if (tile.type == HomeClimateConfig.TYPE) HomeClimateConfig.ASPECT else doorbellAspect
        )
        return card
    }

    private fun modernReadings() = BatteryReadings.from(viewModel.uiState.value.haSession, viewModel.devices)

    private fun renderModernBattery(tile: TileEntity, view: FrameLayout) = renderModern(tile, view, animate = true)

    /** Только отрисовка: таймер автосворачивания событиями HA не перезапускается. */
    private fun renderModern(tile: TileEntity, view: FrameLayout?, animate: Boolean) {
        if (tile.type == HomeClimateConfig.TYPE) {
            renderClimate(tile, view)
            return
        }
        val readings = modernReadings()
        if (tile.type == PowerModernConfig.TYPE) {
            renderPower(tile, view, readings, animate)
            return
        }
        if (tile.type == InverterModernConfig.TYPE) {
            renderInverter(tile, view, readings, animate)
            return
        }
        if (tile.type == EnergyConfig.TYPE) {
            renderEnergy(tile, view)
            return
        }
        if (DoorbellConfig.isVideo(tile.type)) {
            renderDoorbell(tile, view, readings, animate)
            return
        }
        if (tile.type == GateTileConfig.TYPE) {
            // Плитка сама слушает проходы (GateHub); здесь — только после изменения настроек плитки.
            view?.findViewWithTag<GateTileCard>("gate_compact")?.render()
            return
        }
        val config = batteryConfigs.of(tile)
        view?.findViewWithTag<BatteryModernCard>("bm_compact")?.bind(tile.title, config, readings, host.temperatureUnit)
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) {
            (modernExpansion.card as? BatteryModernCard)?.bind(tile.title, config, readings, host.temperatureUnit)
        }
    }

    /** Показания, прогнозы и статус связи — из данных панели; часы тикают внутри самих карточек. */
    private fun renderClimate(tile: TileEntity, view: FrameLayout?) {
        val snapshot = HomeClimateSnapshot.from(tile.title, climateConfigs.of(tile),
            viewModel.uiState.value.haSession, viewModel.devices, viewModel.uiState.value.yandexWeather)
        view?.findViewWithTag<HomeClimateCompactView>("hc_compact")?.bind(snapshot)
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) {
            (modernExpansion.card as? HomeClimateExpandedCard)?.bind(snapshot)
        }
    }

    /** Отложенные проверки подтверждения диапазона: не больше одной на плитку. */
    private val powerChecks = mutableMapOf<String, Runnable>()

    /**
     * Цифры — сразу; цвет — по трекеру этой плитки (только её собственное напряжение).
     * Если новый диапазон ещё не подтверждён, плитка перерисуется к моменту подтверждения.
     */
    private fun renderPower(tile: TileEntity, view: FrameLayout?, readings: BatteryReadings, animate: Boolean) {
        val config = powerConfigs.of(tile)
        val tracker = viewModel.powerTracker(tile.id)
        val voltage = readings.of(config.row(PowerModernConfig.ROLE_VOLTAGE))
        val now = android.os.SystemClock.uptimeMillis()
        val confirmed = tracker.update((voltage as? BatteryReading.Value)?.number, config, now)
        val visual = PowerVisual.of(config, voltage, readings, confirmed)
        view?.findViewWithTag<PowerModernCard>("pm_compact")?.bind(tile.title, config, readings, visual, animate)
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) {
            (modernExpansion.card as? PowerModernCard)?.let { card ->
                card.bind(tile.title, config, readings, visual, animate)
                card.graph?.bind(config.graphSource)
            }
        }
        powerChecks.remove(tile.id)?.let(handler::removeCallbacks)
        val at = tracker.nextCheckAt ?: return
        val check = Runnable {
            powerChecks.remove(tile.id)
            tileManager.getAllTiles().find { it.id == tile.id }?.let { renderModern(it, viewForTile(it.id) as? FrameLayout, true) }
        }
        powerChecks[tile.id] = check
        handler.postDelayed(check, (at - now).coerceAtLeast(0L))
    }

    /**
     * «Домофон»: картинка и подписи из показаний HA, звонки и пропущенные — из [DoorbellHub].
     * Подпись «Звонок: N мин назад» обновляется раз в минуту, пока на панели есть домофон.
     */
    private fun renderDoorbell(tile: TileEntity, view: FrameLayout?, readings: BatteryReadings, animate: Boolean) {
        val config = DoorbellConfig.from(tile.config)
        val snapshot = DoorbellModel.snapshot(config, readings)
        val now = System.currentTimeMillis()
        val offline = DoorbellHub.offline(tile.id)
        val missed = DoorbellHub.missed(tile.id)
        val last = DoorbellHub.lastRing(tile.id)
        // Охрана (docs/guard-tz.md): null — на этом планшете не включена в редакторе.
        val guard = DoorbellGuard.settings(activity, tile.id).let { g -> if (g.enabled) DoorbellGuard.armed(g, now) else null }
        view?.findViewWithTag<DoorbellCard>("door_compact")?.let {
            it.bind(tile.title, config, snapshot, offline, missed, last, now, animate); it.guard(guard)
            it.gateMark(config.gateIds(tile.id))
        }
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) {
            (modernExpansion.card as? DoorbellCard)?.let {
                it.bind(tile.title, config, snapshot, offline, missed, last, now, animate); it.guard(guard)
                if (tile.type == DoorbellConfig.CAMERA_TYPE && config.light.isNotBlank()) it.floodlight(CameraLight.haState(config))
                // Калитки и ворота (docs/gate-tz.md): кнопки проходов этой плитки — и без звонка.
                it.gates(GateHub.forTile(activity, tile.id, config))
            }
        }
        handler.removeCallbacks(doorbellTick)
        handler.postDelayed(doorbellTick, 60_000L)
    }

    private val doorbellTick = Runnable { renderDoorbells() }

    /** Кнопка прохода: при выбранном PIN — сначала PIN (тот же, что у настроек и архива), потом команда. */
    private fun runGate(gate: Gate, action: Gate.Action, inRingWindow: Boolean) {
        modernExpansion.touch()
        if (!GateStore.pin(activity).required(action, inRingWindow)) { GateHub.run(gate.id, action); return }
        val owner = activity as? androidx.appcompat.app.AppCompatActivity ?: return
        PinSecurityUi.authorize(owner, { GateHub.run(gate.id, action) })
    }

    /** Звонок, пропущенные, окно звонка открылось/закрылось: перерисовать плитки домофона текущей страницы. */
    fun renderDoorbells() {
        if (!host.hasPanel) return
        tileManager.getAllTiles().filter { DoorbellConfig.isVideo(it.type) }.forEach { tile ->
            renderModern(tile, viewForTile(tile.id) as? FrameLayout, animate = true)
        }
    }

    /** Видео плитки домофона на экране (для бесшовного начала окна звонка); null — плитки не видно. */
    fun tileVideo(tileId: String): DoorbellVideoView? =
        (viewForTile(tileId)?.takeIf { it.isShown } as? ViewGroup)?.findViewWithTag<DoorbellCard>("door_compact")?.video

    /** Прямоугольник плитки в окне — окно звонка растёт из неё. */
    fun tileBounds(tileId: String): android.graphics.RectF? {
        val view = viewForTile(tileId) ?: return null
        if (!view.isShown || view.width <= 0) return null
        val location = IntArray(2)
        view.getLocationInWindow(location)
        return android.graphics.RectF(location[0].toFloat(), location[1].toFloat(),
            location[0] + view.width.toFloat(), location[1] + view.height.toFloat())
    }

    /** «Энергоцентр»: состояние считает [EnergyHub] (одна память на энергосистему), плитка и раскрытая карточка только показывают. */
    private fun renderEnergy(tile: TileEntity, view: FrameLayout?) {
        val config = energyConfigs.of(tile)
        val inputs = EnergyInputs.from(viewModel.uiState.value.haSession, viewModel.devices)
        val card = (view ?: viewForTile(tile.id) as? FrameLayout)?.findViewWithTag<EnergyCenterCard>("ec_compact")
        if (card != null && view != null) {
            card.refresh = { tileManager.getAllTiles().find { it.id == tile.id }?.let { renderModern(it, viewForTile(it.id) as? FrameLayout, true) } }
            card.bind(config) { viewModel.energy.state(config, inputs) }
        }
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) (modernExpansion.card as? EnergyExpandedCard)?.let { expanded ->
            expanded.bindHomePresence(energyHomePresence(config))
            // В демонстрации раскрытая карточка показывает тот же выдуманный сценарий, что и плитка; данные дома не читаются.
            val state = if (config.demo.enabled) card?.flow?.boundState ?: return@let else viewModel.energy.state(config, inputs)
            // Демонстрация — без живого хаба: ни ёмкости, ни советов, ни фактов дома во вкладках (EC-AUD-040).
            expanded.bind(tile.title, config, state, if (config.demo.enabled) null else viewModel.energy)
        }
    }

    private fun energyHomePresence(config: EnergyConfig) = if (config.demo.enabled) null else
        EnergyHomePresence.read(config.display, viewModel.uiState.value.haSession, viewModel.devices)

    private fun renderOpenEnergyPresence(changedPerson: String? = null) {
        val expanded = modernExpansion.card as? EnergyExpandedCard ?: return
        if (!modernExpansion.isOpen) return
        val config = modernExpansion.tileId?.let(::currentEnergy)?.second ?: return
        if (changedPerson != null && changedPerson !in config.display.homePersonIds) return
        expanded.bindHomePresence(energyHomePresence(config))
    }

    /** У энергосистемы что-то изменилось помимо показаний (команда, прогноз, событие): обновить открытую карточку. */
    private fun energyChanged(systemId: String) {
        // Плитки этой системы на экране — тоже: статус сети мог смениться без нового события HA (выдержка возврата).
        tileManager.getAllTiles().filter { it.type == EnergyConfig.TYPE && energyConfigs.of(it).systemId == systemId }.forEach { tile ->
            (viewForTile(tile.id) as? FrameLayout)?.let { view -> renderEnergy(tile, view) }
        }
        val id = modernExpansion.tileId ?: return
        if (!modernExpansion.isOpen) return
        val tile = tileManager.getAllTiles().find { it.id == id && it.type == EnergyConfig.TYPE } ?: return
        if (energyConfigs.of(tile).systemId != systemId) return
        renderEnergy(tile, null)
        (modernExpansion.card as? EnergyExpandedCard)?.refresh()
    }

    private fun expandEnergy(tile: TileEntity, source: View, preparedCard: EnergyExpandedCard?) {
        val target = expandedTarget(tile) ?: return
        val card = preparedCard ?: EnergyExpandedCard(activity)
        card.onTouch = modernExpansion::touch
        card.onClose = ::collapseModernBattery
        card.onTab = { viewModel.energyTabs[tile.id] = it }
        card.onCommand = { control, value -> confirmEnergyCommand(tile.id, control, value) }
        card.onStopAutomation = { stopEnergyAutomation(tile.id) }
        card.onResetLearning = {
            askEnergy("Сбросить обучение ёмкости АКБ?", "Оценка ёмкости по наблюдениям начнётся заново. Паспортная ёмкость и история не изменятся.", "Сбросить", pin = true) {
                currentEnergy(tile.id)?.let { viewModel.energy.resetLearning(it.second.systemId) }
            }
        }
        card.onClearHistory = {
            askEnergy("Удалить историю энергосистемы?", "Графики, энергия за дни, журнал событий и обученная ёмкость будут удалены с этого планшета. " +
                "Записи камер и история Home Assistant не затрагиваются. Вернуть удалённое нельзя.", "Удалить", pin = true) {
                currentEnergy(tile.id)?.let { current ->
                    viewModel.energy.clearHistory(current.second.systemId) { ok ->
                        Toast.makeText(activity, if (ok) "История энергосистемы удалена" else "Историю удалить не удалось — она не изменилась", Toast.LENGTH_LONG).show()
                        energyChanged(current.second.systemId)
                    }
                }
            }
        }
        card.onExport = { from, to -> exportEnergy(tile.id, from, to) }
        viewModel.energyTabs[tile.id]?.let { card.select(it, notify = false) }
        modernExpansion.expand(tile.id, source, card, target)
        renderEnergy(tile, viewForTile(tile.id) as? FrameLayout)
    }

    private fun currentEnergy(tileId: String): Pair<TileEntity, EnergyConfig>? =
        tileManager.getAllTiles().find { it.id == tileId && it.type == EnergyConfig.TYPE }?.let { it to energyConfigs.of(it) }

    /** Подтверждение действия «Энергоцентра»; с [pin] — ещё и PIN (если он включён). Забытый диалог закрывается сам. */
    private fun askEnergy(title: String, message: String, action: String, pin: Boolean, run: () -> Unit) {
        modernExpansion.touch()
        closePriorityDialog()
        priorityDialog = ModernUi.dangerDialog(activity, title, message, action) {
            if (!pin || host.adminAction(run)) run()
        }.apply {
            setOnDismissListener { if (priorityDialog === this) { priorityDialog = null; handler.removeCallbacks(priorityDialogTimeout) } }
            show()
        }
        handler.postDelayed(priorityDialogTimeout, PRIORITY_DIALOG_MS)
    }

    /**
     * Команда из раскрытой карточки: проверка → подтверждение и PIN по защите функции → повторная проверка → одна
     * отправка в HA. «Выполнено» карточка покажет только когда HA вернёт нужное значение.
     */
    private fun confirmEnergyCommand(tileId: String, control: EnergyControlConfig, value: String) {
        val (_, config) = currentEnergy(tileId) ?: return
        val commands = viewModel.energy.commands ?: return
        modernExpansion.touch()
        // Намерение фиксирует то, что покажет диалог (EC-AUD-023): после согласия сверяется с текущими настройками и связью.
        val (intent, refused) = commands.prepare(config, control, value)
        if (intent == null) { Toast.makeText(activity, refused ?: "Нельзя отправить", Toast.LENGTH_LONG).show(); return }
        fun send(pinVerified: Boolean) {
            // Только из открытой карточки этой плитки и по свежим настройкам: пока шёл диалог, всё могло измениться.
            if (!modernExpansion.isOpen || modernExpansion.tileId != tileId) return
            val (_, fresh) = currentEnergy(tileId) ?: return
            commands.commit(intent, fresh, pinVerified, "вручную с панели")?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
            energyChanged(fresh.systemId)
        }
        val from = commands.label(control, commands.current(control))
        val to = commands.label(control, value)
        val text = "Сейчас: $from.\nБудет: $to.\n\nКоманда уйдёт в Home Assistant (${control.entityId}). Оборудование может переключить питание дома."
        when (control.policy) {
            EnergyPolicy.FREE -> send(pinVerified = false)
            EnergyPolicy.CONFIRM -> askEnergy("${control.label}?", text, "Отправить", pin = false) { send(pinVerified = false) }
            // askEnergy с pin выполняет действие только после успешного PIN (или если PIN выключен явно).
            EnergyPolicy.PIN -> askEnergy("${control.label}?", text, "Отправить", pin = true) { send(pinVerified = true) }
            EnergyPolicy.FORBIDDEN -> Toast.makeText(activity, "Эта команда запрещена в настройках плитки", Toast.LENGTH_LONG).show()
        }
    }

    /** Снять разрешения со всех локальных экземпляров этой энергосистемы одной записью. */
    private fun stopEnergyAutomation(tileId: String) {
        val (_, config) = currentEnergy(tileId) ?: return
        if (config.demo.enabled || config.readOnly) return
        val tiles = tileManager.loadTiles()
        val stopped = tiles.map { tile ->
            if (tile.type != EnergyConfig.TYPE) return@map tile
            val current = energyConfigs.of(tile)
            if (current.systemId != config.systemId || current.demo.enabled || current.readOnly || !current.hasLocalPermissions) return@map tile
            tile.copy(config = current.stopLocalRulesIn(tile.config))
        }
        if (stopped == tiles) return
        if (!tileManager.saveTiles(stopped)) {
            Toast.makeText(activity, "Не удалось сохранить остановку правил на планшете", Toast.LENGTH_LONG).show()
            return
        }
        viewModel.energy.setConfigs(tileManager.getAllTiles().filter { it.type == EnergyConfig.TYPE }.map { energyConfigs.of(it) })
        viewModel.energy.note(config.systemId, "Разрешения на планшете сняты", "Состояние правил Home Assistant не изменялось")
        Toast.makeText(activity, "Разрешения на планшете сняты. Серверные правила управляются в Home Assistant.", Toast.LENGTH_LONG).show()
        tileManager.getAllTiles().find { it.id == tileId }?.let { renderEnergy(it, viewForTile(it.id) as? FrameLayout) }
    }

    /** CSV периода — во временный файл приложения и в «Поделиться» (как ролик архива): наружу уходит только эта копия. */
    private fun exportEnergy(tileId: String, from: Long, to: Long) {
        val (_, config) = currentEnergy(tileId) ?: return
        if (config.demo.enabled) { Toast.makeText(activity, "В демонстрации сохранять нечего", Toast.LENGTH_SHORT).show(); return }
        val name = "energy_" + java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(java.util.Date(to)) + ".csv"
        val file = java.io.File(java.io.File(activity.cacheDir, "archive_share"), name)
        viewModel.energy.exportCsv(config.systemId, from, to, file) { rows ->
            if (rows == null || rows == 0) { Toast.makeText(activity, if (rows == null) "Не удалось сохранить CSV" else "За этот период данных нет", Toast.LENGTH_LONG).show(); return@exportCsv }
            modernExpansion.touch()
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
                activity.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/csv")
                    .putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "Сохранить CSV ($rows строк)"))
            } catch (_: Exception) { Toast.makeText(activity, "Некуда отправить файл", Toast.LENGTH_LONG).show() }
        }
    }

    /** Отложенные проверки подтверждения цвета «Инвертора»: не больше одной на плитку. */
    private val inverterChecks = mutableMapOf<String, Runnable>()

    /** Схема и цифры — сразу; цвет — по трекеру плитки (смена держится 1,8 с, без мерцания у границ). */
    private fun renderInverter(tile: TileEntity, view: FrameLayout?, readings: BatteryReadings, animate: Boolean) {
        val config = inverterConfigs.of(tile)
        val snapshot = InverterModel.snapshot(config, readings)
        val tracker = viewModel.inverterTracker(tile.id)
        val now = android.os.SystemClock.uptimeMillis()
        val look = tracker.update(snapshot.look, now)
        view?.findViewWithTag<InverterModernCard>("inv_compact")?.bind(tile.title, config, readings, snapshot, look, animate)
        if (modernExpansion.isOpen && modernExpansion.tileId == tile.id) {
            val pending = config.row(InverterModernConfig.ROLE_PRIORITY)?.entityId?.takeIf { it.isNotBlank() }
                ?.let { viewModel.commands.pendingFor(it)?.expectedState }
            (modernExpansion.card as? InverterModernCard)?.bind(tile.title, config, readings, snapshot, look, animate, pending)
        }
        inverterChecks.remove(tile.id)?.let(handler::removeCallbacks)
        val at = tracker.nextCheckAt ?: return
        val check = Runnable {
            inverterChecks.remove(tile.id)
            tileManager.getAllTiles().find { it.id == tile.id }?.let { renderModern(it, viewForTile(it.id) as? FrameLayout, true) }
        }
        inverterChecks[tile.id] = check
        handler.postDelayed(check, (at - now).coerceAtLeast(0L))
    }

    /**
     * Смена приоритета источника (решение владельца): подтверждение → PIN → `select.select_option`.
     * Ожидание показывается на карточке до факта HA; повтор при ожидании не отправляется.
     */
    private var priorityDialog: android.app.AlertDialog? = null
    private val priorityDialogTimeout = Runnable { closePriorityDialog() }

    private fun confirmPriority(tileId: String, option: String) {
        modernExpansion.touch()
        closePriorityDialog()
        val label = InverterModel.priorityLabel(option)
        priorityDialog = ModernUi.dangerDialog(activity, "Сменить приоритет источника?",
            "Инвертор переключится на «$label». Дом может перейти на другой источник питания.", "Сменить") {
            if (host.adminAction { sendPriority(tileId, option) }) sendPriority(tileId, option)
        }.apply {
            setOnDismissListener { if (priorityDialog === this) { priorityDialog = null; handler.removeCallbacks(priorityDialogTimeout) } }
            show()
        }
        // Забытое подтверждение на стене не висит: через 30 с закрывается само, команды нет.
        handler.postDelayed(priorityDialogTimeout, PRIORITY_DIALOG_MS)
    }

    private fun closePriorityDialog() {
        handler.removeCallbacks(priorityDialogTimeout)
        priorityDialog?.let { priorityDialog = null; if (it.isShowing) it.dismiss() }
    }

    private fun sendPriority(tileId: String, option: String) {
        // Только из открытой карточки этой плитки: после сворачивания или перестройки панели команда не уходит.
        if (!modernExpansion.isOpen || modernExpansion.tileId != tileId) return
        val tile = tileManager.getAllTiles().find { it.id == tileId } ?: return
        val entity = inverterConfigs.of(tile).row(InverterModernConfig.ROLE_PRIORITY)?.entityId?.takeIf { it.isNotBlank() } ?: return
        viewModel.commands.selectOption(entity, option)
        renderModern(tile, viewForTile(tile.id) as? FrameLayout, animate = true)
    }

    /** Смена связи/синхронизации меняет достоверность всех показаний Modern без событий сущностей. */
    fun renderSessionState() {
        if (!host.hasPanel) return
        tileManager.getAllTiles().filter { isModern(it.type) }.forEach { tile ->
            (viewForTile(tile.id) as? FrameLayout)?.let { renderModernBattery(tile, it) }
        }
    }

    /** Окно не в фокусе (системный диалог, шторка): автосворачивание приостанавливается. */
    fun setInteractive(interactive: Boolean) {
        if (interactive) modernExpansion.resume() else modernExpansion.pause()
    }

    /** Метка для системного трейса (atrace/Perfetto): старт раскрытия по частям; без записи трейса почти бесплатна. */
    private inline fun <T> traced(name: String, block: () -> T): T {
        android.os.Trace.beginSection(name)
        try {
            return block()
        } finally {
            android.os.Trace.endSection()
        }
    }

    private fun expandModernBattery(tile: TileEntity, source: View) = traced("SHD expand ${tile.type}") {
        expandModernBatteryTraced(tile, source)
    }

    /**
     * Раскрытая карточка, собранная, пока палец ещё на плитке (0.9.16). Трейс на Huawei MatePad SE (0.9.15):
     * от касания до первого кадра раскрытия 40–140 мс уходило на создание карточки, заполнение данными и первую
     * разметку (масштаб карточек применяется после первой разметки ещё одним проходом). Обычное нажатие длится
     * 70–150 мс: эту работу можно сделать за это время. Карточка добавляется в overlay невидимой (INVISIBLE —
     * не рисуется и не получает касаний), размечается обычным проходом; по отпусканию [BatteryModernExpansion.expand]
     * только показывает её. Сдвиг пальца, отмена, перестроение панели или ожидание дольше [PREPARED_MAX_AGE_MS] —
     * карточка удаляется. Домофон не готовится заранее (видео одалживается в момент раскрытия), только снимок фона.
     */
    private class Prepared(val tileId: String, val config: String, val type: String, val source: View,
                           val target: BatteryModernExpansion.Bounds) {
        val startedAt = android.os.SystemClock.uptimeMillis()
        var card: View? = null
        /** Данные уже в карточке (АКБ, климат): по отпусканию не заполнять повторно. */
        var bound = false
        var graphState: PowerGraphState? = null
    }
    private var prepared: Prepared? = null
    private val prepareCreate = Runnable { prepared?.let(::prepareCreate) }
    private val prepareBind = Runnable { prepared?.let(::prepareBind) }
    private val preparedExpired = Runnable { discardPrepared() }

    private fun canPrepare(): Boolean = !isEditMode && !isResizing && expandedSensorView == null &&
        modernExpansion.card == null && !modernGroup.isOpen

    private fun startPreparing(tileId: String, source: View) {
        discardPrepared()
        if (!canPrepare()) return
        val tile = tileManager.getAllTiles().find { it.id == tileId } ?: return
        // Снимок фона — сразу: копия кадра идёт на фоновом потоке, главный поток почти не занят (0.9.15).
        modernExpansion.prefetch(source)
        val target = expandedTarget(tile) ?: return
        prepared = Prepared(tile.id, tile.config, tile.type, source, target)
        // Небольшая пауза: если это начало листания страницы, палец за это время уходит дальше порога сдвига,
        // и карточка не собирается вовсе (иначе сборка на главном потоке притормозила бы начало листания).
        handler.postDelayed(prepareCreate, PREPARE_DELAY_MS)
        handler.postDelayed(preparedExpired, PREPARED_MAX_AGE_MS)
    }

    private fun cancelPreparing(source: View) {
        if (prepared?.source === source) discardPrepared()
        modernExpansion.cancelPrefetch(source)
    }

    private fun prepareCreate(p: Prepared) = traced("SHD prepare create") {
        if (prepared !== p || p.card != null || !canPrepare()) return@traced
        val tile = tileManager.getAllTiles().find { it.id == p.tileId && it.config == p.config } ?: return@traced discardPrepared()
        p.card = when (tile.type) {
            EnergyConfig.TYPE -> EnergyExpandedCard(activity)
            HomeClimateConfig.TYPE -> HomeClimateExpandedCard(activity)
            InverterModernConfig.TYPE -> InverterModernCard(activity, expanded = true)
            PowerModernConfig.TYPE -> {
                val card = PowerModernCard(activity, expanded = true)
                val prefs = activity.getSharedPreferences("dashboard_prefs", android.content.Context.MODE_PRIVATE)
                val state = PowerGraphState(PowerGraphPanel.savedPeriod(prefs, tile.id))
                p.graphState = state
                card.attachGraph(PowerGraphPanel(activity, viewModel.powerHistory, tile.id, state, prefs,
                    onExpand = { openPowerGraph(card, tile.id, state) }, onTouch = modernExpansion::touch))
                card.graph?.bind(PowerModernConfig.from(tile.config).graphSource)
                card
            }
            BatteryModernConfig.TYPE -> BatteryModernCard(activity, expanded = true)
            else -> null
        }
        if (p.card == null) return@traced discardPrepared()
        // Заполнение и разметка — следующим шагом, чтобы не занимать главный поток одним куском.
        handler.post(prepareBind)
    }

    private fun prepareBind(p: Prepared) = traced("SHD prepare bind") {
        val card = p.card ?: return@traced
        if (prepared !== p || card.parent != null) return@traced
        val tile = tileManager.getAllTiles().find { it.id == p.tileId && it.config == p.config } ?: return@traced discardPrepared()
        when (card) {
            is EnergyExpandedCard -> {
                // Только разметка обзора. Запросы истории и команды доступны после открытия.
                val tab = viewModel.energyTabs[tile.id] ?: EnergyExpandedCard.Tab.OVERVIEW
                card.select(tab, notify = false)
                if (tab == EnergyExpandedCard.Tab.OVERVIEW) {
                    val config = energyConfigs.of(tile)
                    val compact = p.source.findViewWithTag<EnergyCenterCard>("ec_compact")
                    card.bindHomePresence(energyHomePresence(config))
                    compact?.flow?.boundState?.let { card.bind(tile.title, config, it, null) }
                }
            }
            is HomeClimateExpandedCard -> {
                card.bind(HomeClimateSnapshot.from(tile.title, climateConfigs.of(tile), viewModel.uiState.value.haSession,
                    viewModel.devices, viewModel.uiState.value.yandexWeather))
                p.bound = true
            }
            is BatteryModernCard -> {
                card.bind(tile.title, BatteryModernConfig.from(tile.config), modernReadings(), host.temperatureUnit)
                p.bound = true
            }
        }
        val overlay = activity.findViewById<FrameLayout>(android.R.id.content) ?: return@traced discardPrepared()
        card.visibility = View.INVISIBLE
        // Разметка обычным проходом, в том числе отложенный пересчёт масштаба карточки после первого размера.
        overlay.addView(card, FrameLayout.LayoutParams(p.target.width, p.target.height))
    }

    /** Заранее собранная карточка для раскрытия [tile] из [source]; null — собирать как обычно. */
    private fun takePrepared(tile: TileEntity, source: View): Prepared? {
        val p = prepared ?: return null
        prepared = null
        handler.removeCallbacks(prepareCreate)
        handler.removeCallbacks(prepareBind)
        handler.removeCallbacks(preparedExpired)
        val fresh = android.os.SystemClock.uptimeMillis() - p.startedAt <= PREPARED_MAX_AGE_MS
        if (p.card != null && fresh && p.tileId == tile.id && p.config == tile.config && p.source === source &&
            p.target == expandedTarget(tile)) return p
        release(p)
        return null
    }

    private fun discardPrepared() {
        handler.removeCallbacks(prepareCreate)
        handler.removeCallbacks(prepareBind)
        handler.removeCallbacks(preparedExpired)
        val p = prepared ?: return
        prepared = null
        release(p)
    }

    private fun release(p: Prepared) {
        val card = p.card ?: return
        p.card = null
        (card as? ModernOverlayCard)?.dispose()
        (card.parent as? ViewGroup)?.removeView(card)
    }

    /** Размер и место раскрытой карточки — одно правило и для заранее собранной, и для обычной. */
    private fun expandedTarget(tile: TileEntity): BatteryModernExpansion.Bounds? {
        val (width, height) = when (tile.type) {
            HomeClimateConfig.TYPE -> {
                val width = minOf((screenW * 0.92f).toInt(), 1700)
                width to (if (screenW < screenH) (screenH * 0.92f).toInt()
                    else minOf((screenH * 0.92f).toInt(), (width * 0.74f).toInt()).coerceAtLeast((screenH * 0.6f).toInt()))
            }
            InverterModernConfig.TYPE -> {
                val width = minOf((screenW * 0.9f).toInt(), 1600)
                width to minOf((screenH * 0.9f).toInt(), (width * 0.64f).toInt()).coerceAtLeast(screenH / 2)
            }
            EnergyConfig.TYPE -> {
                val width = minOf((screenW * 0.95f).toInt(), 2000)
                width to (if (screenW < screenH) (screenH * 0.92f).toInt()
                    else minOf((screenH * 0.93f).toInt(), (width * 0.62f).toInt()).coerceAtLeast((screenH * 0.7f).toInt()))
            }
            PowerModernConfig.TYPE -> {
                val width = minOf((screenW * 0.9f).toInt(), 1700)
                width to minOf((screenH * 0.9f).toInt(), (width * 0.68f).toInt()).coerceAtLeast(screenH / 2)
            }
            BatteryModernConfig.TYPE -> {
                val width = minOf((screenW * 0.92f).toInt(), 1600)
                width to minOf((screenH * 0.9f).toInt(), (width * 0.8f).toInt().coerceAtLeast(screenH / 2))
            }
            else -> return null
        }
        return BatteryModernExpansion.Bounds((screenW - width) / 2f, (screenH - height) / 2f, width, height)
    }

    private fun expandModernBatteryTraced(tile: TileEntity, source: View) {
        val ready = takePrepared(tile, source)
        try {
            expandModern(tile, source, ready)
        } finally {
            // Заранее собранная карточка не пригодилась (другой тип, ошибка) — не оставлять её невидимой в overlay.
            if (ready != null && ready.card != null && ready.card !== modernExpansion.card) release(ready)
        }
    }

    private fun expandModern(tile: TileEntity, source: View, ready: Prepared?) {
        // Снимок фона копируется на фоновом потоке, пока ниже собирается карточка (0.9.15); начатый при касании
        // плитки (0.9.16) — переиспользуется.
        traced("SHD prefetch") { modernExpansion.prefetch(source, reuseFresh = true) }
        traced("SHD close others") {
            collapseChildButtons()
            modernGroup.close()
        }
        if (tile.type == EnergyConfig.TYPE) {
            expandEnergy(tile, source, ready?.card as? EnergyExpandedCard)
            return
        }
        if (tile.type == HomeClimateConfig.TYPE) {
            // Та же механика: рост из плитки к центру, blur панели, автосворачивание, закрытие тапом.
            val target = expandedTarget(tile) ?: return
            val card = ready?.card as? HomeClimateExpandedCard ?: traced("SHD card create") { HomeClimateExpandedCard(activity) }
            traced("SHD expansion") { modernExpansion.expand(tile.id, source, card, target) }
            if (ready?.bound != true) traced("SHD card bind") { renderModern(tile, null, animate = false) }
            return
        }
        if (DoorbellConfig.isVideo(tile.type)) {
            // Видео крупно со звуком (только слушать). Касание сворачивает; автосворачивание — по настройке плитки.
            // Плитка «Камера» (docs/camera-tz.md) — то же без звонка: ни «Звонки», ни фраз, ни автоответа.
            val camera = tile.type == DoorbellConfig.CAMERA_TYPE
            val config = DoorbellConfig.from(tile.config)
            var height = (screenH * 0.9f).toInt()
            var width = (height * config.aspect).toInt()
            if (width > screenW * 0.94f) { width = (screenW * 0.94f).toInt(); height = (width / config.aspect).toInt() }
            val target = BatteryModernExpansion.Bounds((screenW - width) / 2f, (screenH - height) / 2f, width, height)
            if (!camera) DoorbellHub.acknowledge(tile.id)
            // После поворота — та же раскрытая карточка, что была на прежнем экране ([DoorbellMove]): видео, звук,
            // разговор и увеличение продолжаются; она встаёт на место сразу, без роста из плитки.
            val moved = DoorbellMove.take(tile.id, expanded = true, camera = camera, activity = activity)
            val expanded = moved ?: DoorbellCard(Movable.context(activity), expanded = true, camera = camera)
            expanded.tileId = tile.id
            // Архив записей (docs/recording.md): архив проявляется поверх раскрытой карточки, начиная с её последнего кадра;
            // карточка сворачивается уже под ним. Раньше сворачивание и смена экрана шли одновременно — «дёргано» (23.11.2026).
            expanded.onArchive = {
                ArchiveActivity.open(activity, tile.id, frame = runCatching { expanded.video.currentFrame() }.getOrNull())
                handler.postDelayed({ modernExpansion.collapse() }, ARCHIVE_COLLAPSE_MS)
            }
            // Разговор (docs/talk-tz.md): пока держат «Говорить», карточка не сворачивается по таймеру.
            expanded.onActivity = { modernExpansion.touch() }
            // Видео можно увеличивать пальцами: касание по неувеличенному видео сворачивает карточку само.
            expanded.onCollapse = { modernExpansion.collapse() }
            if (!camera) {
                expanded.onCalls = { modernExpansion.collapse(); ArchiveActivity.open(activity, tile.id, calls = true) }
                expanded.phrases = DoorbellPhrases.ready(activity, tile.id)
            }
            // Охрана — и у камер (docs/camera-tz.md, часть 2).
            expanded.onGuard = { DoorbellGuard.toggle(activity, tile.id) }
            // Калитки и ворота (docs/gate-tz.md): PIN — по выбору владельца («Вне окна звонка» и «Всегда»).
            expanded.onGate = { gate, action -> runGate(gate, action, inRingWindow = false) }
            // Прожектор камеры (часть 3): состояние с камеры или из HA; кнопка — только если прожектор есть.
            if (camera) {
                CameraLight.query(activity, tile.id, config) { state -> expanded.floodlight(state) }
                expanded.onFloodlight = { on ->
                    expanded.onActivity?.invoke()
                    CameraLight.set(activity, tile.id, config, on) { state ->
                        if (state == null) Toast.makeText(activity, "Прожектор не ответил", Toast.LENGTH_SHORT).show()
                        else expanded.floodlight(state)
                    }
                }
            }
            // Автоответ (docs/ring-away-tz.md): кнопка — если на этом планшете выбрана фраза; без PIN.
            if (!camera && DoorbellAway.autoReplyConfigured(activity, tile.id)) {
                expanded.autoReply(DoorbellAway.settings(activity, tile.id).autoReply)
                expanded.onAutoReply = { on ->
                    DoorbellAway.save(activity, tile.id, DoorbellAway.settings(activity, tile.id).copy(autoReply = on))
                }
            }
            modernExpansion.expand(tile.id, source, expanded, target,
                if (config.autoCollapse) config.collapseSeconds * 1000L else null, instant = moved != null)
            renderModern(tile, null, animate = false)
            // Бесшовно: пока подключается основной поток, крупно идёт уже работающий субпоток плитки;
            // при сворачивании — наоборот (DoorbellVideoView.lendTo / partner).
            source.findViewWithTag<DoorbellCard>("door_compact")?.video?.let { compact ->
                expanded.video.partner = compact
                compact.lendTo(expanded.video)
            }
            return
        }
        if (tile.type == GateTileConfig.TYPE) {
            // Все кнопки прохода и положение; размер — от экрана, кнопки и надписи подстраиваются сами.
            val width = minOf((screenW * 0.5f).toInt(), (screenH * 0.9f).toInt())
            // У ворот кнопок до четырёх («Стоп» появляется во время хода) — место на все.
            val count = GateHub.gate(GateTileConfig.gateId(tile.config), activity)?.let { g ->
                if (g.kind == Gate.Kind.COVER) 3 + if (g.pedestrian.isNotBlank()) 1 else 0 else GateHub.actions(g).size
            } ?: 1
            val height = minOf((screenH * 0.9f).toInt(), GateTileCard.expandedHeight(width, count))
            val card = GateTileCard(activity, expanded = true)
            card.bind(GateTileConfig.gateId(tile.config))
            card.onAction = { gate, action -> runGate(gate, action, inRingWindow = false) }
            card.onTouch = { modernExpansion.touch() }
            modernExpansion.expand(tile.id, source, card,
                BatteryModernExpansion.Bounds((screenW - width) / 2f, (screenH - height) / 2f, width, height))
            return
        }
        if (tile.type == InverterModernConfig.TYPE) {
            // Слева схема крупно, справа подробности узлов и приоритет источника.
            val target = expandedTarget(tile) ?: return
            val card = ready?.card as? InverterModernCard ?: InverterModernCard(activity, expanded = true)
            card.onPriority = { option -> confirmPriority(tile.id, option) }
            card.onClosing = ::closePriorityDialog
            card.scroll?.setOnScrollChangeListener { _, _, _, _, _ -> modernExpansion.touch() }
            modernExpansion.expand(tile.id, source, card, target)
            renderModern(tile, null, animate = false)
            return
        }
        if (tile.type == PowerModernConfig.TYPE) {
            // Компоновка по эскизу: слева линия и главные цифры, справа строки и «История мощности».
            // С графиком карточка выше (до 90% экрана), центр панели под камеры не затрагивается.
            val target = expandedTarget(tile) ?: return
            val card = ready?.card as? PowerModernCard ?: traced("SHD card create") {
                val card = PowerModernCard(activity, expanded = true)
                val prefs = activity.getSharedPreferences("dashboard_prefs", android.content.Context.MODE_PRIVATE)
                val state = PowerGraphState(PowerGraphPanel.savedPeriod(prefs, tile.id))
                val panel = traced("SHD graph create") {
                    PowerGraphPanel(activity, viewModel.powerHistory, tile.id, state, prefs,
                        onExpand = { openPowerGraph(card, tile.id, state) }, onTouch = modernExpansion::touch)
                }
                traced("SHD graph attach") { card.attachGraph(panel) }
                traced("SHD graph bind") { panel.bind(PowerModernConfig.from(tile.config).graphSource) }
                card
            }
            traced("SHD expansion") { modernExpansion.expand(tile.id, source, card, target) }
            traced("SHD card bind") { renderModern(tile, null, animate = false) }
            return
        }
        // Сюда доходит только «АКБ Modern». Плитка другого типа (например, повреждённая конфигурация с повторным id,
        // когда по id находится не та плитка) раньше раскрывалась пустой карточкой АКБ, а в 0.9.16 роняла панель.
        if (tile.type != BatteryModernConfig.TYPE) return
        val target = expandedTarget(tile) ?: return
        val card = ready?.card as? BatteryModernCard ?: traced("SHD card create") { BatteryModernCard(activity, expanded = true) }
        if (ready?.bound != true) {
            traced("SHD card bind") { card.bind(tile.title, BatteryModernConfig.from(tile.config), modernReadings(), host.temperatureUnit) }
        }
        traced("SHD expansion") { modernExpansion.expand(tile.id, source, card, target) }
    }

    /**
     * Полноэкранный график — слой поверх приложения (не Activity) с тем же состоянием просмотра:
     * период, позиция, масштаб, курсор. Закрывается кнопкой ✕, «Назад» и вместе с карточкой.
     */
    private fun openPowerGraph(card: PowerModernCard, tileId: String, state: PowerGraphState) {
        if (card.fullscreen != null) return
        val host = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val prefs = activity.getSharedPreferences("dashboard_prefs", android.content.Context.MODE_PRIVATE)
        val overlay = FrameLayout(activity).apply {
            tag = "pg_overlay"
            isClickable = true
            setBackgroundColor(0xF50D0F11.toInt()) // «Сумерки»: фон окна, почти непрозрачный
            val pad = (24 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            elevation = 40f
            alpha = 0f
        }
        lateinit var back: androidx.activity.OnBackPressedCallback
        fun close() {
            if (card.fullscreen !== overlay) return
            card.fullscreen = null
            card.closeFullscreen = null
            back.remove()
            fade(overlay, 0f, BatteryModernExpansion.CLOSE_MS) { (overlay.parent as? ViewGroup)?.removeView(overlay) }
            // Возврат к карточке с тем же периодом, позицией и масштабом.
            card.graph?.refresh()
            modernExpansion.touch()
        }
        back = object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() = close() }
        val panel = PowerGraphPanel(activity, viewModel.powerHistory, tileId, state, prefs, fullscreen = true,
            onExpand = { close() }, onTouch = modernExpansion::touch)
        overlay.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        tileManager.getAllTiles().find { it.id == tileId }?.let { panel.bind(PowerModernConfig.from(it.config).graphSource) }
        host.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.fullscreen = overlay
        card.closeFullscreen = ::close
        // Снимается в close(); без привязки к жизненному циклу — «Назад» работает сразу после открытия.
        (activity as? androidx.activity.ComponentActivity)?.onBackPressedDispatcher?.addCallback(back)
        fade(overlay, 1f, BatteryModernExpansion.OPEN_MS) {}
        modernExpansion.touch()
    }

    /** Плавная смена прозрачности слоя; предыдущая анимация этого слоя отменяется. */
    private fun fade(view: View, to: Float, duration: Long, end: () -> Unit) {
        graphFade?.let { it.removeAllListeners(); it.removeAllUpdateListeners(); it.cancel() }
        val animator = android.animation.ValueAnimator.ofFloat(view.alpha, to).setDuration(duration)
        animator.addUpdateListener { view.alpha = it.animatedValue as Float }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (graphFade === animator) graphFade = null
                view.alpha = to
                end()
            }
        })
        graphFade = animator
        animator.start()
    }

    /** Анимация полноэкранного графика (одновременно открыт не больше одного). */
    private var graphFade: android.animation.ValueAnimator? = null

    private fun collapseModernBattery() {
        modernWindowInput.clear()
        modernExpansion.collapse()
    }

    private fun clearModernExpansion() {
        modernWindowInput.clear()
        modernExpansion.clear()
    }

    private fun clearSensorExpansion() {
        sensorWindowInput.clear()
        weatherForecastScroll.clear()
        sensorExpansion.clear()
    }

    /** Экран уничтожен: хаб «Энергоцентра» (живёт во ViewModel) больше не зовёт эту панель. */
    fun detachEnergy() {
        if (viewModel.energy.onChanged == ::energyChanged) viewModel.energy.onChanged = null
    }

    fun clearPanelInteractions() = clearPanel(keepModernGroup = false)

    private fun clearPanel(keepModernGroup: Boolean) {
        discardPrepared()
        if (!keepModernGroup) modernGroup.clear()
        renderedViews.clear()
        scannedChildren = -1
        parsedConfigs.forEach { it.clear() }
        dependencyIndex = PanelDependencyIndex(emptyList())
        panelEntityTiles = null
        panelEntityMotionSensor = null
        panelEntityIds = emptySet()
        // Этот Handler принадлежит только Activity и обслуживает жесты старой панели.
        handler.removeCallbacksAndMessages(null)
        longPressRunnable = null
        collapseChildrenRunnable = null
        clearSensorExpansion()
        clearModernExpansion()
        powerChecks.clear()
        resizeHandlers.forEach { it.dispose() }
        resizeHandlers.clear()
        editDragHandlers.values.forEach { it.dispose() }
        editDragHandlers.clear()
        isResizing = false

        // Список раскрытых кнопок уже пуст при анимированном закрытии, поэтому
        // отдельно учитываем кнопки, которые ещё ожидают удаления из overlay.
        (expandedChildButtons + closingChildButtons).distinct().forEach { button ->
            button.animate().withEndAction(null).setListener(null).cancel()
            button.cancelPendingInputEvents()
            button.setOnClickListener(null)
            (button.parent as? ViewGroup)?.removeView(button)
        }
        expandedChildButtons.clear()
        closingChildButtons.clear()
        expandedGroupId = null
        expandedSourceButton = null
        expandedTile = null
        if (host.hasDim) {
            dimOverlay.animate().withEndAction(null).setListener(null).cancel()
            dimOverlay.alpha = 0f
            dimOverlay.isVisible = false
        }
        if (host.hasPanel) {
            for (i in 0 until bottomPanel.childCount) {
                val child = bottomPanel.getChildAt(i)
                child.animate().withEndAction(null).setListener(null).cancel()
                child.cancelPendingInputEvents()
                child.setOnTouchListener(null)
                child.setOnClickListener(null)
            }
        }
    }

    private fun updateGroupState(gid: String, eid: String, st: String) {
        viewModel.updateGroupState(gid, eid, st)
        updateGroupButtonAppearance(gid)
    }

    private fun getGroupState(gid: String): Boolean {
        val tile = tileManager.getAllTiles().find { it.id == gid && it.type == "group" } ?: return false
        val result = TileButtonConfig.group(tile.config)
        if (result !is ButtonConfigResult.Valid) return false
        return viewModel.groupIsOn(gid, result.value.entityIds)
    }

    private fun updateGroupButtonAppearance(gid: String) {
        val tile = tileManager.getAllTiles().find { it.id == gid && it.type == "group" } ?: return
        for (i in 0 until bottomPanel.childCount) {
            val child = bottomPanel.getChildAt(i)
            if (child.tag != gid) continue
            if (child is ModernTileView) child.bind(modernModel(tile), animate = true)
            else if (child is Button) renderTileButton(child, tile)
        }
        if (modernGroup.tileId == gid) modernGroup.refreshParent()
    }

    private fun toggleGroup(gid: String) {
        // Ни одна команда не отправляется до успешной проверки текущего состава.
        val tile = tileManager.getAllTiles().find { it.id == gid && it.type == "group" } ?: return
        val group = groupForAction(tile) ?: return
        viewModel.commands.toggleGroup(gid, group.entityIds)
    }

    fun renderCommandState(eid: String) {
        val tiles = currentIndex().affected(listOf(eid))
        renderControls(tiles, setOf(eid))
        // Ожидание приоритета инвертора могло сняться без события сущности (отказ, тайм-аут).
        tiles.filter { it.type == InverterModernConfig.TYPE }.forEach { renderModern(it, viewForTile(it.id) as? FrameLayout, true) }
    }

    private fun currentIndex(): PanelDependencyIndex {
        val tiles = tileManager.getAllTiles()
        if (tiles !== panelEntityTiles || motionSensorId != panelEntityMotionSensor) {
            dependencyIndex = PanelDependencyIndex(tiles)
            panelEntityIds = dependencyIndex.entityIds + listOfNotNull(motionSensorId)
            panelEntityTiles = tiles
            panelEntityMotionSensor = motionSensorId
        }
        return dependencyIndex
    }

    /** Число детей панели при последнем пересчёте кэша; −1 — пересчёта ещё не было. */
    private var scannedChildren = -1

    private fun viewForTile(id: String): View? {
        val cached = renderedViews[id]
        if (cached?.parent === bottomPanel) return cached
        // Плитка другой страницы не нарисована: если дерево не менялось с прошлого пересчёта, искать
        // нечего. Раньше каждое такое событие сбрасывало и пересобирало кэш всей страницы.
        if (cached == null && bottomPanel.childCount == scannedChildren) return null
        // Проверяем фактическое дерево, если View создан/заменён вне обычного refresh.
        // Сохраняем только прямых живых детей; старые Views не остаются в кеше.
        renderedViews.clear()
        for (i in 0 until bottomPanel.childCount) {
            val child = bottomPanel.getChildAt(i)
            (child.tag as? String)?.let { renderedViews[it] = child }
        }
        scannedChildren = bottomPanel.childCount
        return renderedViews[id]
    }

    private fun renderControls(tiles: List<TileEntity>, changed: Set<String>) {
        tiles.forEach { tile ->
            if (tile.type != "button" && tile.type != "group") return@forEach
            when (val view = viewForTile(tile.id)) {
                is ModernTileView -> modernModel(tile).let { if (view.boundModel != it) view.bind(it, animate = true) }
                is Button -> renderTileButton(view, tile)
            }
        }
        if (modernGroup.tileId != null) modernGroup.render(changed)
        val group = expandedGroupId?.let { id -> tileManager.getAllTiles().find { it.id == id } }
        val config = group?.let { TileButtonConfig.group(it.config) }
        expandedChildButtons.forEachIndexed { childIndex, button ->
            if (button.tag !in changed) return@forEachIndexed
            val id = button.tag as String
            val title = if (config is ButtonConfigResult.Valid) {
                config.value.childNames.getOrNull(childIndex)
            } else null
            ButtonCommandAppearance.render(button, title ?: id, viewModel.devices.confirmedState(id), viewModel.commands.pendingFor(id))
        }
    }

    private fun updateTilesForEntity(eid: String, st: String, attrs: JSONObject? = null) {
        viewModel.onEntityStateChanged(eid, st, attrs)
        renderEntityState(eid, st)
    }

    fun renderInitialStates(entityIds: List<String>) {
        val changed = entityIds.toSet()
        renderOpenEnergyPresence()
        val tiles = currentIndex().affected(changed)
        motionSensorId?.takeIf { it in changed }?.let { wakeForState(it, singleStates[it]) }
        renderControls(tiles, changed)
        contentController.updateTiles(tiles, ::viewForTile)
    }

    private fun wakeForState(id: String, state: String?) {
        if (id == motionSensorId && state in listOf("on", "true", "playing")) host.wake()
    }

    fun renderEntityState(eid: String, st: String) {
        // Пробуждение не ждёт отрисовки и не зависит от conflation StateFlow.
        wakeForState(eid, st)
        if (EnergyHomePresence.isPersonId(eid)) renderOpenEnergyPresence(eid)
        val tiles = currentIndex().affected(listOf(eid))
        if (tiles.isEmpty()) return
        renderControls(tiles, setOf(eid))
        contentController.updateTiles(tiles, ::viewForTile)
    }

    private fun updateForecastForEntity(eid: String, forecast: JSONArray?) {
        viewModel.onForecastChanged(eid, forecast)
        renderForecastState(eid)
    }

    fun renderForecastState(eid: String) {
        val affected = currentIndex().affected(listOf(eid))
        val weather = affected.filter { it.type == "weather" }
        contentController.updateTiles(weather, ::viewForTile)
        affected.filter { it.type == HomeClimateConfig.TYPE }.forEach { renderClimate(it, viewForTile(it.id) as? FrameLayout) }
    }

    fun updateClockViews() = contentController.updateClockViews()
    fun updateWeatherViews() {
        contentController.updateWeatherViews()
        tileManager.getAllTiles().filter { it.type == HomeClimateConfig.TYPE &&
            HomeClimateConfig.from(it.config).weather.source == HomeClimateConfig.SOURCE_YANDEX }.forEach {
            renderClimate(it, viewForTile(it.id) as? FrameLayout)
        }
    }
}
