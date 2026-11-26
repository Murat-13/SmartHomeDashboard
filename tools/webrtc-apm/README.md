# Движок WebRTC для разговора (`libshd_apm.so`)

Второй движок эхоподавления (ТЗ [docs/sound-engine-tz.md](../../docs/sound-engine-tz.md)): модуль обработки звука WebRTC
из пакета [webrtc-audio-processing 2.1](https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing) и обёртка
[shd_apm.cc](shd_apm.cc). В приложении — `WebRtcEcho.kt`; выбор — Настройки → «Устройство» → «Планшет» → «Звук разговора».

При выборе WebRTC микрофон идёт через модуль целиком (срез гула, эхо, шум, автоусиление AGC2), звук улицы — через его
эхоподавление; обёртка принимает уровень шумоподавления и признаки среза гула и автоусиления.

Готовые библиотеки лежат в `app/src/main/jniLibs/` (arm64-v8a, armeabi-v7a, x86_64, по ≈ 1 МБ): GitHub собирает приложение
без NDK. Для 32-разрядных x86 библиотеки нет — там работает свой движок.

## Пересборка

Нужны (всё вне репозитория, в `~/StudioProjects/SmartHomeDashboard-native`):

- Android NDK r27c в `~/Library/Android/sdk/ndk/27.2.12479018`;
- meson и ninja: `python3 -m pip install --target pytools meson ninja`;
- архив исходников `dl/wap-2.1.tar.gz` (SHA-256 сверяется сценарием); abseil 20240722.0 meson скачивает сам.

```bash
bash tools/webrtc-apm/build.sh
```

`build.sh host` собирает `out/host/libshd_apm.dylib` — для тестов и прогона записей на Mac:
`SHD_APM_LIB=<путь> ECHO_ENGINE=webrtc TALK_REPLAY=<папка записи> ./gradlew testDebugUnitTest --tests "*EchoReplayTest*" -i`.

## Лицензии

- WebRTC, webrtc-audio-processing — BSD (3 пункта), © The WebRTC project authors, Google Inc.;
- abseil-cpp — Apache 2.0, © The Abseil Authors;
- PFFFT (© Julien Pommier, © NCAR) и RNNoise (© Xiph.Org, Mozilla, Jean-Marc Valin) — BSD-подобные, входят в состав пакета.

Исходники в репозиторий не входят; тексты лицензий — в архиве пакета (`COPYING`, `webrtc/LICENSE`, `webrtc/third_party/*/LICENSE`).
