# <img src="docs/icon.svg" width="38" align="middle" alt=""> BooruHub

Browse e621, Danbooru, Gelbooru, Rule34 and Konachan in one feed on Android. Each tab can have its own sites and search tags. The app interface is in Russian.

**[Download the latest APK](https://github.com/Maestix/Booruhub/releases/latest)** · Android 10 or later · arm64 and x86_64 · **18+** · [Русский](README.md)

<p align="center">
  <img src="docs/screenshots/feed.webp" width="31%" alt="Landscape search on Danbooru">
  <img src="docs/screenshots/viewer.webp" width="31%" alt="Post viewer">
  <img src="docs/screenshots/tags.webp" width="31%" alt="Post tags">
</p>

## Browsing

- Search using e621 syntax. For example, `landscape -city order:score` shows landscapes without the city tag, highest scores first.
- Tap a tag to search in a new tab. Long-press it to read its wiki entry.
- Save an artist’s tag as a search and enable notifications for new posts.
- Open a comic’s pool to save it as a collection or download it to a folder named after the pool.
- If a post opens in your browser, choose **Share → BooruHub**.

<details>
<summary>More screenshots</summary>

<p align="center">
  <img src="docs/screenshots/search.webp" width="31%" alt="Search">
  <img src="docs/screenshots/library.webp" width="31%" alt="Library">
  <img src="docs/screenshots/settings.webp" width="31%" alt="Settings">
</p>
</details>

<details>
<summary>Connecting sites</summary>

| Site | Browsing | Favorites |
| --- | --- | --- |
| e621 | No sign-in required | e621 account |
| Danbooru | Up to two search tags when signed out | Danbooru account |
| Gelbooru and Rule34 | User ID and API key for each site | On device |
| Konachan | No sign-in required | On device |

For Gelbooru and Rule34, open **My Account → Options → API Access Credentials** on the site. In BooruHub, go to **Настройки → Аккаунты → Другие источники** and select the site. Paste the entire `&api_key=…&user_id=…` string into either field.

</details>

## Building

The Kotlin app uses Jetpack Compose and a [Rust core](crates/core) connected through [JNI](crates/android). Install JDK 17, Android SDK 37, NDK `29.0.14206865` and Rust 1.88 or later. From the repository root, run

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo test -p booruhub-core
cd android
./gradlew assembleRelease
```

Add `-Parm64Only` to the Gradle command for an arm64-only build.

Without `android/keystore.properties`, Gradle signs the APK with a debug key. That build cannot be installed over the GitHub release.

## License

[GPL-3.0-or-later](LICENSE) with an additional term under section 7(b). Keep the original author credit in the app’s About screen. See [NOTICE](NOTICE).

BooruHub is independent of the listed sites.
