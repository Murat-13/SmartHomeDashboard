package com.example.smarthomedashboard

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.content.res.ResourcesCompat

internal object TileButtonFactory {
    fun create(
        context: Context,
        title: String,
        tileId: String,
        size: Int,
        initialColor: Int
    ): Button {
        return Button(context).apply {
            text = title
            layoutParams = FrameLayout.LayoutParams(size, size)
            tag = tileId
            elevation = 8f
            // «Сумерки»: тело полупрозрачное само, поэтому без общей прозрачности View — текст остаётся чётким.
            background = ResourcesCompat.getDrawable(context.resources, R.drawable.bg_button_rounded, null)
            background?.setTint(initialColor)
            ButtonCommandAppearance.glow(this)

            setTextColor(DuskTile.TEXT)
            typeface = DuskTile.font(context, 500)
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            isAllCaps = false
            stateListAnimator = null
        }
    }
}
