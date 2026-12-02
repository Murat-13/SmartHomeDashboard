package com.example.smarthomedashboard

import org.junit.rules.ExternalResource

/**
 * Прежние тесты кнопок Classic: в приложении с «Сумерками» (02.12.2026) все кнопки рисуются как Modern
 * ([TileButtonStyle.allModern]), но путь Classic остаётся в коде — эти тесты по-прежнему проверяют его.
 */
class ClassicPathRule : ExternalResource() {
    override fun before() { TileButtonStyle.allModern = false }
    override fun after() { TileButtonStyle.allModern = true }
}
