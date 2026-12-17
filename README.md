# YML Android 4

Лёгкий клиент Яндекс Музыки для головного устройства дорестайлингового **Geely Coolray** на **Android 4.3 (API 18)**.

Форк [Ozo-bro/YML](https://github.com/Ozo-bro/YML), основанного на [Yandex Music Lite](https://github.com/KorenskoyR/YandexMusicLite) от KorenskoyR.

## Возможности

- Режим «В авто» с крупными кнопками, альбомной компоновкой и настройкой стороны руля.
- Настройка «Моей волны», поиск по каталогу, плейлисты и «Мне нравится».
- Скачивание треков и плейлистов, кэш «Моей волны» для прослушивания без интернета.
- Кроссфейд, таймер сна и синхронизированные тексты песен.
- Интерфейс на Android Views и воспроизведение через системный MediaPlayer.

## Установка

Скачайте APK из артефактов сборки этого форка или соберите его локально. На головном устройстве приложение называется «YML Авто». [Сборки GitHub Actions](https://github.com/chieffly/YML-Android4/actions/workflows/build.yml)

Обновления устанавливаются вручную из APK этого форка.

## Сборка

Для локальной сборки нужны JDK 17 или новее и Android SDK 36. Запустите задачу `:app:assembleDebug` в Android Studio или через Gradle Wrapper в Bash.

```bash
bash ./gradlew :app:assembleDebug
```

Готовый APK находится в `app/build/outputs/apk/debug/app-debug.apk` и рассчитан на Android 4.3 и выше.

GitHub Actions сохраняет release APK как артефакт сборки. Сборка ветки `main` с настроенным ключом подписи также публикует релиз. Для подписи используются секреты `KEYSTORE_BASE64` и `KEYSTORE_PASSWORD`.

Лицензия приведена в файле [LICENSE](LICENSE).

Все права на товарные знаки и аудиоматериалы принадлежат их правообладателям.
