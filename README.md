# StereoSplitterG

Приложение для Android (minSdk 29, targetSdk 35) на Kotlin + Jetpack Compose для захвата системного аудиопотока (`MediaProjection` + `AudioPlaybackCaptureConfiguration`) и распределения каналов L/R по устройствам вывода.

## Скачивание APK
После настройки GitHub Actions и создания тега `v0.1.0` подписанный APK публикуется в разделе **Releases** и в артефактах workflow (`StereoSplitterG-release-apk`).

## Секреты GitHub Actions
Добавьте в **Settings -> Secrets and variables -> Actions**:
- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

## Тестирование
- Unit-тесты: `./gradlew testDebugUnitTest`
- Инструментальные тесты в CI не запускаются из-за отсутствия реальных аудиоустройств; проверка маршрутизации вынесена во вкладку **Отчёт** на реальном устройстве.
