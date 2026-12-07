package com.example.smarthomedashboard

import java.text.Collator

/** Состояние блока «Дома» по выбранным сущностям из текущей сессии HA. */
internal data class EnergyHomePresence(val names: List<String>, val note: String? = null) {
    companion object {
        fun isPersonId(id: String) = id.startsWith("person.") && id.length > "person.".length

        fun read(display: EnergyConfig.Display, session: HaSession, devices: DashboardDeviceState): EnergyHomePresence? {
            if (!display.showPeopleAtHome) return null
            val ids = display.homePersonIds
            if (ids.isEmpty()) return EnergyHomePresence(emptyList(), "Выберите людей в настройках плитки")
            if (!session.connected) return EnergyHomePresence(emptyList(), "Нет связи с Home Assistant")
            if (!session.synced) return EnergyHomePresence(emptyList(), "Ожидаем данные Home Assistant")

            var missing = false
            val names = ids.mapNotNull { id ->
                val state = devices.singleStates[id]?.takeUnless { id in devices.staleEntities }
                if (state.isNullOrBlank() || state == "unknown" || state == "unavailable") missing = true
                if (state == "home") {
                    (devices.entityAttributes[id]?.opt("friendly_name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: id.substringAfter('.').replace('_', ' ').replaceFirstChar { it.uppercase() }
                } else null
            }.sortedWith(Collator.getInstance())
            val note = when {
                missing && names.isEmpty() -> "Нет данных о присутствии"
                missing -> "По части людей нет данных"
                names.isEmpty() -> "Никого из выбранных нет дома"
                else -> null
            }
            return EnergyHomePresence(names, note)
        }
    }
}
