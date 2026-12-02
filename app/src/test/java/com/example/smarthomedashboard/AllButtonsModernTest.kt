package com.example.smarthomedashboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** «Сумерки» (решение владельца 02.12.2026): все кнопки и группы рисуются как Modern, записанный стиль не меняется. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AllButtonsModernTest {
    @Test fun classicStoredTilesRenderAsModernWithoutRewritingTheirStyle() {
        val classic = JSONObject().put(TileButtonStyle.CONFIG_KEY, TileButtonStyle.CLASSIC.key).toString()
        val legacy = "{}"
        assertTrue(TileButtonStyle.allModern)
        assertTrue(TileButtonStyle.isModern("button", classic))
        assertTrue(TileButtonStyle.isModern("group", legacy))
        assertFalse("сенсоры — не кнопки", TileButtonStyle.isModern("sensor", classic))
        // Записанное значение читается как было — ничего не переписывается.
        assertEquals(TileButtonStyle.CLASSIC, TileButtonStyle.of(classic))
        assertEquals(TileButtonStyle.CLASSIC, TileButtonStyle.of(legacy))
        // Сохранение существующей плитки без смены стиля не меняет ключ.
        val config = JSONObject(classic)
        TileStyleEditor.writeIfChanged(config, TileButtonStyle.CLASSIC, isNew = false)
        assertEquals(TileButtonStyle.CLASSIC.key, config.getString(TileButtonStyle.CONFIG_KEY))
    }
}
