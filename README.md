# BooruHub

Android-клиент для e621, Danbooru, Gelbooru, Rule34 и Konachan: по одному или в общей ленте.

<p align="center">
  <img src="docs/screenshots/feed.webp" width="250" alt="Смешанная лента">
  <img src="docs/screenshots/viewer.webp" width="250" alt="Просмотр поста">
  <img src="docs/screenshots/tags.webp" width="250" alt="Теги поста">
</p>

*English: an Android client for e621, Danbooru, Gelbooru, Rule34 and Konachan. Russian UI only for now.*

> 🔞 **18+.** Контент для взрослых. Фильтр по рейтингу в настройках.

## ✨ Что умеет

- 🔍 Один запрос в синтаксисе e621 (`rating:s`, `order:score`, `-tag`, `~a ~b`) работает на всех сайтах.
- 🗂️ Вкладки со своим набором сайтов, сохранённые запросы с уведомлениями о новом, «Лучшее» за период.
- 🖼️ Ноты, пулы, родительские посты, комментарии, вики тега по долгому нажатию, голоса на e621.
- ❤️ Избранное из аккаунта (e621, Danbooru) или локально (Gelbooru, Rule34, Konachan), вложенные коллекции, сеты e621.
- 🎨 Страницы художников с подпиской через сохранённые запросы. Вкладка «Все» открывает тег без дополнительной сортировки.
- 📱 В разделе «Лента и фильтры» можно выбрать AMOLED, акцентный цвет и автоскрытие панелей.
- 👆 При просмотре фото касание скрывает панели, свайп вниз закрывает фото. В разделе «Просмотр и память» можно заменить зум по двойному тапу на лайк и включить локальную историю последних 100 постов.
- 📦 Выделение пачкой, фоновые загрузки, чёрный список с синхронизацией e621, бэкап в JSON.

<p align="center">
  <img src="docs/screenshots/wiki.webp" width="200" alt="Вики тега">
  <img src="docs/screenshots/pick.webp" width="200" alt="Выделение пачкой">
  <img src="docs/screenshots/sources.webp" width="200" alt="Источники">
  <img src="docs/screenshots/search.webp" width="200" alt="Поиск">
</p>

## 📲 Установка

APK в [Releases](../../releases). Android 10+, arm64 и x86_64.

Gelbooru и Rule34 требуют бесплатный API-ключ из настроек аккаунта на сайте: «Настройки → Другие источники». e621 и Danbooru работают без входа, но Danbooru тогда ищет максимум по двум тегам.

## 🛠️ Сборка

Compose поверх ядра на Rust (`crates/core`, JNI в `crates/android`). Нужны JDK 17, Android SDK 37, NDK `29.0.14206865`, Rust 1.88+ с `aarch64-linux-android` и `x86_64-linux-android`.

```sh
cd android
./gradlew assembleRelease              # arm64 и x86_64
./gradlew assembleRelease -Parm64Only  # только arm64
cargo test -p booruhub-core            # тесты ядра
```

Без `android/keystore.properties` APK подписывается отладочным ключом и поверх релизной версии не встанет.

## 📜 Лицензия

[GPL-3.0-or-later](LICENSE) с условием по п. 7(b): строка об авторе в «О программе» должна остаться. См. [NOTICE](NOTICE).

Проект не связан с перечисленными сайтами.
