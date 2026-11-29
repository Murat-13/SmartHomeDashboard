package com.example.smarthomedashboard

import android.content.Context
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Свёрнутая плитка «Энергоцентр»: схема [EnergyFlowView] на всю плитку. В демонстрации сама проигрывает выдуманный
 * сценарий (пометка «ДЕМО»), иначе показывает состояние, которое ей дала панель. Раз в несколько секунд просит панель
 * пересчитать подписи со временем («Нет 12 мин», «До резерва ≈ 3 ч») — только пока плитка на экране.
 */
internal class EnergyCenterCard(context: Context) : FrameLayout(context), ModernHideAware {
    val flow = EnergyFlowView(context).apply { tag = "ec_flow" }
    /** Панель пересчитывает состояние этой плитки (выдержки сети, подписи со временем). */
    var refresh: (() -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())
    private val demoMemory = EnergyMemory()
    private var demoScenario: String? = null
    private var demoStartedAt = 0L
    private var config: EnergyConfig? = null
    private var attached = false
    private val tick = object : Runnable {
        override fun run() {
            if (!attached) return
            val current = config
            if (current?.demo?.enabled == true) showDemo(current) else refresh?.invoke()
            schedule()
        }
    }

    init {
        tag = "ec_compact"
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(flow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** [live] — состояние по данным HA; в демонстрации не используется вовсе. */
    fun bind(config: EnergyConfig, live: () -> EnergyState) {
        this.config = config
        flow.configure(config.display.fps, config.display.weather, config.display.hint)
        if (config.demo.enabled) showDemo(config) else { demoScenario = null; flow.bind(live()) }
    }

    private fun showDemo(config: EnergyConfig) {
        val scenario = EnergyDemo.scenario(config.demo.scenario)
        val now = SystemClock.elapsedRealtime()
        if (demoScenario != scenario.id) { demoScenario = scenario.id; demoStartedAt = now; demoMemory.sources.clear() }
        val step = EnergyDemo.stepAt(scenario, (now - demoStartedAt) / 1_000L)
        flow.bind(EnergyDemo.state(config, scenario, step, demoMemory, now, System.currentTimeMillis()))
    }

    private fun schedule() {
        handler.removeCallbacks(tick)
        if (attached) handler.postDelayed(tick, if (config?.demo?.enabled == true) DEMO_TICK_MS else LIVE_TICK_MS)
    }

    override fun setHiddenBySource(hidden: Boolean) = flow.setHiddenBySource(hidden)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        schedule()
    }

    override fun onDetachedFromWindow() {
        attached = false
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    companion object {
        const val DEMO_TICK_MS = 1_000L
        const val LIVE_TICK_MS = 15_000L

        /** Плитка панели: основа, как у других Modern-плиток (тег, размер, ручка resize). */
        fun createTile(context: Context, tileId: String, width: Int, height: Int, isEditMode: Boolean): Pair<FrameLayout, ImageView> {
            val tile = FrameLayout(context).apply {
                layoutParams = LayoutParams(width, height)
                tag = tileId
                elevation = 8f
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val unit = minOf(view.width / 16f, view.height / 9f)
                        outline.setRoundRect(0, 0, view.width, view.height, unit * 0.55f)
                    }
                }
            }
            tile.addView(EnergyCenterCard(context))
            val handle = ImageView(context).apply {
                setImageResource(R.drawable.ic_resize)
                layoutParams = LayoutParams(40, 40).apply { gravity = Gravity.BOTTOM or Gravity.END }
                visibility = if (isEditMode) VISIBLE else GONE
                setPadding(8, 8, 8, 8)
            }
            tile.addView(handle)
            return tile to handle
        }
    }
}

/**
 * Владелец расчётов «Энергоцентра» в панели: память каждой энергосистемы (выбор источников, выдержки сети, средняя
 * мощность АКБ) — одна на [EnergyConfig.systemId], сколько бы плиток её ни показывало. Только главный поток; живёт во
 * ViewModel панели и не держит экранов.
 */
internal class EnergyHub {
    private val memories = HashMap<String, EnergyMemory>()

    fun memory(systemId: String): EnergyMemory = memories.getOrPut(systemId) { EnergyMemory() }

    fun state(config: EnergyConfig, inputs: EnergyInputs, now: Long = SystemClock.elapsedRealtime(),
              wallNow: Long = System.currentTimeMillis()): EnergyState {
        val memory = memory(config.systemId)
        return EnergyModel.compute(config, EnergyTelemetry.read(config, inputs, memory.sources, now), memory, now, wallNow)
    }

    /** Память удалённых энергосистем не копится. */
    fun retain(systemIds: Set<String>) { memories.keys.retainAll(systemIds) }
}
