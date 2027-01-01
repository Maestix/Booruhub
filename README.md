# <img src="docs/icon.svg" width="38" align="middle" alt=""> BooruHub

BooruHub собирает посты с e621, Danbooru, Gelbooru, Rule34 и Konachan в одну ленту на Android. Для каждой вкладки можно выбрать свои сайты и теги.

**[Скачать APK из последнего релиза](https://github.com/Maestix/Booruhub/releases/latest)** · Android 10 и новее · arm64 и x86_64 · Интерфейс на русском · **18+** · [English](README.en.md)

<p align="center">
  <img src="docs/screenshots/feed.webp" width="31%" alt="Поиск пейзажей на Danbooru">
  <img src="docs/screenshots/viewer.webp" width="31%" alt="Просмотр поста">
  <img src="docs/screenshots/tags.webp" width="31%" alt="Теги поста">
</p>

## Поиск и просмотр

- Поиск понимает синтаксис e621. Запрос `landscape -city order:score` покажет пейзажи без тега `city`, начиная с самых высоко оценённых.
- Нажмите на тег в посте, чтобы открыть поиск в новой вкладке. Удерживайте тег, чтобы прочитать статью о нём.
- Чтобы следить за художником, сохраните запрос с его тегом и включите уведомления о новых постах.
- Комикс можно сохранить целиком. Откройте пул и добавьте его в коллекции или скачайте в отдельную папку с названием пула.
- Если браузер открыл пост у себя, выберите **Поделиться → BooruHub**.

<details>
<summary>Ещё скриншоты</summary>

<p align="center">
  <img src="docs/screenshots/search.webp" width="31%" alt="Поиск">
  <img src="docs/screenshots/library.webp" width="31%" alt="Библиотека">
  <img src="docs/screenshots/settings.webp" width="31%" alt="Настройки">
</p>
</details>

<details>
<summary>Подключение сайтов</summary>

| Сайт | Что нужно для просмотра | Где хранится избранное |
| --- | --- | --- |
| e621 | Можно без входа | В аккаунте e621 |
| Danbooru | Без входа поиск ограничен двумя тегами | В аккаунте Danbooru |
| Gelbooru и Rule34 | User ID и API-ключ для каждого сайта | На устройстве |
| Konachan | Можно без входа | На устройстве |

Для Gelbooru и Rule34 откройте на сайте **My Account → Options → API Access Credentials**. В BooruHub перейдите в **Настройки → Аккаунты → Другие источники** и выберите сайт. Строку `&api_key=…&user_id=…` можно вставить целиком в любое из двух полей.

</details>

## Сборка

Интерфейс написан на Kotlin с Jetpack Compose. Ядро на Rust находится в [crates/core](crates/core), код для JNI — в [crates/android](crates/android).

Понадобятся JDK 17, Android SDK 37, NDK `29.0.14206865` и Rust 1.88 или новее. Запускайте команды из корня репозитория.

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo test -p booruhub-core
cd android
./gradlew assembleRelease
```

Для сборки только под arm64 добавьте `-Parm64Only` к команде Gradle.

Без `android/keystore.properties` сборка подписывается отладочным ключом. Установить её поверх версии из GitHub Releases не получится.

## Лицензия

[GPL-3.0-or-later](LICENSE). По дополнительному условию пункта 7(b) в разделе «О программе» нужно сохранить строку об авторе. Подробности в [NOTICE](NOTICE).

BooruHub не связан с перечисленными сайтами.
