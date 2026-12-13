# Карта документации SmartHomeDashboard

Начало любой работы: [AGENTS.md](../AGENTS.md) → [status.md](status.md) → [decisions.md](decisions.md). Далее прочитать документы затронутой подсистемы и её код/тесты. Эта карта не заменяет сами документы. Старые ТЗ/отчёты могут описывать промежуточный этап; сверяйте даты и более поздние решения.

| Область | Где читать |
| --- | --- |
| Надёжность 13.12.2026 | [Первый отчёт](reliability-audit-2026-12-13.md), [исправления и расширенная проверка](stability-review-2026-12-13.md) |
| Архитектура, состояние HA, жизненный цикл, подписки | [architecture](architecture.md), [reliability](reliability.md), [performance](performance.md) |
| Интерфейс, страницы, раскрытие и редакторы | [Сумерки](design-dusk.md), [adaptive-layout](adaptive-layout.md), [expansion-smoothness](expansion-smoothness.md), [sensor-editor](sensor-editor.md), [buttons-modern](buttons-modern.md) |
| Кнопки и группы, подтверждение | [button-commands](button-commands.md), [group-fault-tolerance](group-fault-tolerance.md), [modern-live-power](modern-live-power.md) |
| Погода и климат | [home-climate-modern](home-climate-modern.md), [weather-auth-diagnosis](weather-auth-diagnosis.md) |
| АКБ, инвертор, сеть, история мощности | [battery-modern](battery-modern.md), [inverter-modern](inverter-modern.md), [power-modern](power-modern.md), [power-graph](power-graph.md) |
| Энергоцентр | [energy-center](energy-center.md), [energy-center-audit-report](energy-center-audit-report.md), [energy-center-audit-fixes](energy-center-audit-fixes.md); соблюдать блокировку A |
| Камеры, домофон, RTSP/HLS, ONVIF | [cameras](cameras.md), [camera-tz](camera-tz.md), [doorbell](doorbell.md), [camera-stand](camera-stand.md) |
| Разговор, звук, звонок, уведомления | [talk-tz](talk-tz.md), [sound-engine-tz](sound-engine-tz.md), [ring-away-tz](ring-away-tz.md), [voice-alerts](voice-alerts.md) |
| Прямые события, охрана и проходы | [direct-events-tz](direct-events-tz.md), [guard-tz](guard-tz.md), [gate-tz](gate-tz.md) |
| Запись и архив | [recording](recording.md), [recording-tz](recording-tz.md), [review-2026-11-22](review-2026-11-22.md) |
| Диагностика, планшет 24/7, первая настройка | [diagnostics-tz](diagnostics-tz.md), [setup-tz](setup-tz.md), [tablet-verification](tablet-verification.md) |
| Настройки, импорт/экспорт, восстановление | [Аудит согласованности настроек 12.12.2026](settings-consistency-audit-2026-12-12.md), [backups](backups.md), [settings-import-save](settings-import-save.md), [tiles-recovery](tiles-recovery.md) |
| Сборка, версии, подпись, обновления | [README](../README.md), [android15](android15.md), [release-signing](release-signing.md), [updates](updates.md) |
| CI, эмуляторы, глубокие тесты | [ci](ci.md), [deep-testing](deep-testing.md), [tools/ha-stand](../tools/ha-stand/README.md), [tools/lock-stand](../tools/lock-stand/README.md), [tools/compat-fixture](../tools/compat-fixture/README.md), [tools/webrtc-apm](../tools/webrtc-apm/README.md) |
| Исторические задания, передача этапа 09, ночные замеры | [stage09-handoff](stage09-handoff.md), [night-queue](night-queue.md) — **исторические**, не запускать без нового задания |
| Журнал агентов, причины решений, старые открытые задачи | [history/README](history/README.md), [неизменённый исходный журнал](history/agents-through-2026-12-02.md) |

## Быстрая навигация в коде

Основной Kotlin: `app/src/main/java/com/example/smarthomedashboard/`. Юнит-тесты: `app/src/test/java/com/example/smarthomedashboard/`, инструментальные: `app/src/androidTest/java/com/example/smarthomedashboard/` (только эмулятор). Внутри основной папки имена файлов по подсистемам: HomeAssistant/Ha*, Dashboard*, Energy*, Camera*, Doorbell*, Talk/Echo*, Rec*/Archive*, Gate*, Pin*, Secret*, AppUpdater/Update*. Для точного поиска использовать git grep/поиск GitHub; не создавать дублирующий компонент, пока не изучен существующий.

## Приоритет документов

Общие правила и принятые решения — обязательные. Статус — текущая передача, не новое ТЗ. Документ подсистемы — детали и требования, исторический отчёт — свидетельство проверки на конкретном коммите. Исходники и тесты — доказательство текущей реализации, но не замена разрешения владельца. Конфликт выяснять по последнему принятому решению, исходному коммиту и актуальному коду.
