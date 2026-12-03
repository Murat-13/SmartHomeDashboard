package com.example.smarthomedashboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.RectF
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Исправления по аудиту «Сумерек» 02.12.2026 (плитки и кнопки меню). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DuskAuditFixesTest {
    private val context = RuntimeEnvironment.getApplication().also { it.setTheme(R.style.Theme_SmartHomeDashboard_Modern) }
    private val density = context.resources.displayMetrics.density

    @Test fun painterAtZeroSizeDrawsNothingAndDoesNotCrash() {
        val painter = DuskTile.Painter(density).apply { setGlow(DuskTile.Glow.ON); key = true; led = DuskTile.SWITCH_ON }
        painter.draw(Canvas(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)), RectF(0f, 0f, 0f, 0f), 0f)
    }

    @Test fun tileDrawableGivesRoundedOutlineAndShowsPress() {
        val drawable = DuskTile.TileDrawable(density).apply { setBounds(0, 0, 400, 200) }
        val outline = Outline()
        drawable.getOutline(outline)
        assertTrue("тень по форме плитки", outline.radius > 0f)
        assertTrue(drawable.isStateful)
        assertTrue(drawable.setState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)))
        assertTrue(drawable.painter.pressed)
        assertTrue(drawable.setState(intArrayOf(android.R.attr.state_enabled)))
        assertFalse(drawable.painter.pressed)
    }

    @Test fun expansionHoleUsesPanelGraphiteNotWindowTheme() {
        // Корень главного экрана — фон «Сумерек»; окно над ним (тема DayNight) может быть светлым.
        val window = FrameLayout(context).apply { setBackgroundColor(0xFFFAFAFA.toInt()) }
        val root = FrameLayout(context).apply { background = ModernBackdrop(context) }
        val tile = FrameLayout(context)
        window.addView(root); root.addView(tile)
        assertEquals(ContextCompat.getColor(context, R.color.modern_background), PixelCopyBackdrop.backgroundColor(tile))
    }

    @Test fun disabledButtonsLookDisabled() {
        val button = ModernUi.secondaryButton(context, "Прослушать") {}
        val enabledText = button.currentTextColor
        button.isEnabled = false
        button.refreshDrawableState()
        assertEquals(ContextCompat.getColor(context, R.color.modern_text_hint), button.currentTextColor)
        assertTrue(enabledText != button.currentTextColor)
    }
}
