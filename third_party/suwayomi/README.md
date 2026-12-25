# Suwayomi-Server

Files from [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server), MPL-2.0 (see `LICENSE`), at commit `4081b05f02456ec099c85127dfa5253e968d48a7` (2026-11-22). The folders match upstream, so a file here is at the same path there.

| Here | What |
|---|---|
| `AndroidCompat/src/main` | The Android compatibility layer: Context, SharedPreferences, Bitmap, WebView API and so on |
| `AndroidCompat/Config/src/main` | Its configuration |
| `server/src/main/kotlin/eu/kanade/tachiyomi` | The Tachiyomi runtime that extensions build against: sources, network, interceptors |
| `server/src/main/kotlin/suwayomi/tachidesk/manga/impl/util` | Converting and loading extensions: `PackageTools`, `BytecodeEditor`, `ChildFirstURLClassLoader`, `lang/` |

The build compiles them with the plugin (see `build.gradle.kts`). What they refer to of the server itself, such as `serverConfig` and `ApplicationDirs`, has stand-ins in `src/main/kotlin/suwayomi`.

## Changes from upstream

- Removed the Chromium (JCEF) WebView backend: `AndroidCompat/src/main/java/org/chromium`, `com/android/webview/chromium`, `xyz/nulldev/androidcompat/webkit/{KcefHelper,KcefWebViewProvider,CefHelper}.kt` (`KcefWebSettings.kt` stays, as it needs no Chromium). `AndroidCompatInitializer.kt` does not set the WebView provider; `src/main/kotlin/lorek/tachiyomi/Runtime.kt` sets one on HtmlUnit or on a Chromium of the system.
- Removed `NotoColorEmoji-Regular.ttf` (24 MB), which nothing loads.
- Not taken from `server/.../eu/kanade/tachiyomi`: `source/local` and `util/storage`.
- Added the extension API of tachiyomix 1.7 that extensions already use: `SManga` (`banner`, `contentRating`, `genres`, `trackers`, `readingMode` and their enums, `altTitles`, `language`, `originalLanguage`, `rating`, `externalLinks`, `extraInfo`, `stats`; `getGenres()` became the `genres` property), `SChapter` (`scanlators`, `thumbnail`, `hasMusic`, `volume`, `number`, `language`, `contentAccess`, `note`, `stats`), `Page` (`musicKey` and the constructor without `index`), `SMangaUpdate` (fetched by suspend functions) and the related-manga members of `CatalogueSource`.

## Updating

Copy the same files from a newer commit, apply the changes above again, and update the commit here and the versions in `gradle/libs.versions.toml` to match upstream's.
