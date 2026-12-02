package com.example.smarthomedashboard

import android.widget.Button

/**
 * Кнопка Classic в стиле «Сумерки»: тело — оттенок фона кнопки (тот же setTint, что и раньше), свечение и тонкая
 * рамка — передний план [DuskTile.TileDrawable] с прозрачным телом. Статичный вид: нет аниматора или таймера View.
 */
internal object ButtonCommandAppearance {
    /** Включено: графит с тёплым оттенком, свечение янтарём. */
    const val ON = 0xCC1E1A15.toInt()
    const val OFF = DuskTile.BODY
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
        glow(button).setGlow(when (appearance.color) {
            ON -> DuskTile.WARM
            PENDING -> DuskTile.ACCENT
            else -> null
        }, if (appearance.color == PENDING) 0.45f else 0.85f)
        button.setTextColor(if (appearance.color == UNAVAILABLE) DuskTile.TEXT_SECONDARY else DuskTile.TEXT)
        button.text = appearance.status?.let { "$title\n$it" } ?: title
        button.contentDescription = "$title: ${appearance.status ?: if (confirmed == ConfirmedState.ON) "Включено" else "Выключено"}"
    }

    /** Свечение и рамка поверх тела кнопки (тело прозрачное — цвет даёт фон кнопки). */
    fun glow(button: Button): DuskTile.TileDrawable =
        button.foreground as? DuskTile.TileDrawable ?: DuskTile.TileDrawable(button.resources.displayMetrics.density,
            20f * button.resources.displayMetrics.density).also {
            it.painter.bodyColor = android.graphics.Color.TRANSPARENT
            button.foreground = it
        }
}
