# lorek-tachiyomi-sources

讓 [Lorek](https://github.com/kinabcd/lorek) 直接使用 Tachiyomi（Mihon）擴充 APK 的來源外掛，不需要另外架設 Suwayomi 伺服器。

外掛是一個 JVM 程式，由 Lorek 啟動，透過標準輸入／輸出以 Lorek 的來源外掛協定（JSON-RPC，見 Lorek 的 `docs/source-plugin.md`）溝通。

> 開發中：目前只完成協定層，還不會載入 APK。

## 需求

- JDK 21

## 建置

```bash
./gradlew test        # 測試
./gradlew shadowJar   # 產生 build/libs/lorek-tachiyomi-sources.jar
```

## 設定

在 Lorek 資料目錄的 `config.json`：

```jsonc
"sourceTypes": {
  "tachiyomi": { "command": "java", "args": ["-jar", "/opt/lorek/lorek-tachiyomi-sources.jar"] }
}
```

之後在 Lorek 的設定頁新增這個類型的來源，填入放擴充 APK 的資料夾。

## 限制

- 不支援 WebView。需要 WebView 的擴充（約 4–5%）會失敗。
- 有 Cloudflare 驗證的網站，透過 Lorek 設定的 FlareSolverr 處理。

## 授權

[MPL-2.0](LICENSE)。Android 相容層取自 [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server)（MPL-2.0）。
