package com.example.smarthomedashboard

import android.widget.Button

/**
 * Кнопка Classic в стиле «Сумерки»: тело — оттенок фона кнопки (тот же setTint, что и раньше), свечение и тонкая
 * рамка — передний план [DuskTile.TileDrawable] с прозрачным телом. Статичный вид: нет аниматора или таймера View.
 */
internal object ButtonCommandAppearance {
    /** Включено: глубокий зелёный, свечение и индикатор зелёные (как у кнопок Modern). */
    const val ON = DuskTile.KEY_ON
    /** Выключено: светлый графит клавиши — кнопку видно на фоне панели. */
    const val OFF = DuskTile.KEY_OFF
    /** Команда выполняется: графит с холодным оттенком, слабая бирюза. */
    const val PENDING = 0xCC132226.toInt()
    const val UNAVAILABLE = DuskTile.BODY_DIM

    private data class Appearance(val title: String, val color: Int, val status: String?)

    fun render(button: Button, title: String, confirmed: ConfirmedState, pending: PendingCommand?, isGroup: Boolean = false) {
        val appearance = when {
            pending != null -> Appearance(title, PENDING, when {
                isGroup -> "Выполняется…"
                pending.expectedState == "on" -> "Включается…"
                else -> "Выключается…"
            })
            confirmed == ConfirmedState.ON -> Appearance(title, ON, null)
            confirmed == ConfirmedState.OFF -> Appearance(title, OFF, null)
            else -> Appearance(title, UNAVAILABLE, "Нет данных")
        }
        if (button.getTag(R.id.button_command_appearance) == appearance) return
        button.setTag(R.id.button_command_appearance, appearance)
        button.background?.setTint(appearance.color)
        glow(button).apply {
            painter.led = if (appearance.color == ON) DuskTile.SWITCH_ON else null
            painter.ledRing = appearance.color == OFF
            setGlow(when (appearance.color) {
                ON -> DuskTile.SWITCH_ON
                PENDING -> DuskTile.ACCENT
                else -> null
            }, if (appearance.color == PENDING) 0.45f else 0.85f)
        }
        button.setTextColor(if (appearance.color == UNAVAILABLE) DuskTile.TEXT_SECONDARY else DuskTile.TEXT)
        button.text = appearance.status?.let { "$title\n$it" } ?: title
        button.contentDescription = "$title: ${appearance.status ?: if (confirmed == ConfirmedState.ON) "Включено" else "Выключено"}"
    }

    /** Свечение и рамка поверх тела кнопки (тело прозрачное — цвет даёт фон кнопки). */
    fun glow(button: Button): DuskTile.TileDrawable =
        button.foreground as? DuskTile.TileDrawable ?: DuskTile.TileDrawable(button.resources.displayMetrics.density,
            20f * button.resources.displayMetrics.density).also {
            it.painter.bodyColor = android.graphics.Color.TRANSPARENT
            it.painter.key = true
            button.foreground = it
        }
}
