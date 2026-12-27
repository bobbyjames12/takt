# ТАКТ — личное Android-приложение для WHOOP 5.0 MG, Redmi Watch 6 Lite, Xiaomi Scale S400 и Omron M7

Локальное Android-приложение (Kotlin + Jetpack Compose + Material 3 + Room SQLite) без подписок, без сторонних облаков и без прокладок вроде Gadgetbridge или Mi Fitness.

## Что внутри

- **WHOOP 5.0 MG (прямой BLE `fd4b`):** порт `OpenStrap/protocol` в Kotlin — автопереподключение, безопасный слив истории `v18` (с ACK только после записи в Room SQLite), живой поток HR/RR, ЭКГ MG (Labrador) и прямое управление вибромотором Maverick (`0x13`).
- **Redmi Watch 6 Lite (прямой протокол Xiaomi V2):** двойной транспорт **BT Classic SPP V2 + BLE V2** (HKDF-SHA256 + AES-128-CCM + AES-128-CTR + Protobuf) — автоматический импорт тренировок (бег, дорожка, плавание с SWOLF, велосипед, силовые, GPS-треки и сплиты), погода, уведомления, календарь и двусторонние напоминания.
- **Xiaomi Scale S400 и Omron M7 Intelli IT:** фоновый аппаратный BLE-приём взвешиваний (BIA-анализ состава тела) и замеров давления (ESC 2024 HBPM, 3-кратные сессии).
- **Биометрические алгоритмы на устройстве:**
  - **Сон (`TaktRrSleepNet v2` + HSMM fallback):** встроенная pure-Kotlin float32 нейросеть (Multi-Scale 1D-CNN + 2-layer BiGRU, 630 КБ весов, ~80 мс на ночь, без `.so`-зависимостей), обученная на 238 ночах PSG (HMC + CAP + UCDDB + SLPDB) по 16 кардио-респираторным признакам RR-интервалов + актиграфия WHOOP.
  - **Восстановление, Нагрузка, Стресс, Здоровье:** Recovery Core-4 (`lnRMSSD`, `RHR`, достаточность сна, качество сигнала), калиброванный Strain `0–21` по пульсовым зонам, дневной Стресс `0–3` (HR + `lnRMSSD` против личного дневного фона), VO2 Max, ночной SpO2, температура кожи, частота дыхания.
- **Умный будильник в лёгкой фазе:** мониторинг живого потока WHOOP 5.0 MG внутри окна пробуждения с live-оценкой фазы нейросетью (`PureRrSleepNetEngine`) + прогрессивная вибрация на браслет + аппаратный резерв на браслете + `AlarmManager`.
- **Дневник, календарь и ИИ-коуч:** школьный недельный календарь (с синхронизацией на часы), привычки, свободные текстовые заметки на русском, статистический движок корреляций и прямой ИИ-аналитик (DeepSeek API по умолчанию, OpenAI, OpenRouter, Claude, Gemini, Custom HTTPS URL).

## Приватность и конфигурация

- Все персональные данные и секреты хранятся строго локально (`Room SQLite`, `EncryptedSharedPreferences` / Android Keystore, `android:allowBackup="false"`).
- Персональные MAC-адреса, ключи устройств и город погоды задаются либо в интерфейсе приложения, либо через локальный файл `local.properties` (исключён из git):
  `takt.scale.*`, `takt.redmi.*`, `takt.omron.*`, `takt.weather.city`.
- Локальные дампы (`local_whoop_export.zip`, `app/src/test/local_golden_1hz/`, датасеты и веса обучения в `tools/sleep_nn/`) исключены через `.gitignore`.

## Сборка и проверка

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew :app:testDebugUnitTest :app:assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
