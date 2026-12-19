# lorek-tachiyomi-sources

讓 [Lorek](https://github.com/kinabcd/lorek) 直接使用 Tachiyomi（Mihon）擴充 APK 的來源外掛，不需要另外架設 Suwayomi 伺服器。

外掛是一個 JVM 程式，由 Lorek 啟動，透過標準輸入／輸出以 Lorek 的來源外掛協定（JSON-RPC，見 Lorek 的 `docs/source-plugin.md`）溝通。

> 開發中：可以瀏覽、搜尋、讀取系列與頁面；還沒有搜尋篩選與擴充的偏好設定。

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
  "tachiyomi": { "command": "java", "args": ["-jar", "/opt/lorek/lorek-tachiyomi-sources.jar", "--data", "/var/lib/lorek/tachiyomi"] }
}
```

之後在 Lorek 的設定頁新增這個類型的來源，填入放擴充 APK 的資料夾。目錄裡每個擴充的每個語言是一個目錄。

`--data` 是外掛自己的資料夾：轉換後的擴充、擴充的偏好設定與 cookie。省略時用環境變數 `LOREK_TACHIYOMI_DATA`，再沒有就用使用者的資料目錄（Linux 是 `~/.local/share/lorek-tachiyomi-sources`）。

作品的 ID 是「來源 ID～作品網址」，章節的 ID 是章節網址，都不需要另外儲存，所以資料夾遺失也不影響 Lorek 裡的連結。

## 限制

- 不支援 WebView。需要 WebView 的擴充（約 4–5%）會失敗。
- 有 Cloudflare 驗證的網站，透過 Lorek 設定的 FlareSolverr 處理。
- 支援 extensions-lib 1.3–1.6。1.6 的 `memo`（擴充存在作品上的資料）只保留在記憶體，外掛重新啟動後就沒有了。
- jar 約 110 MB，大多是執行 JavaScript 的 GraalJS 與 ICU。

## 授權

[MPL-2.0](LICENSE)。Android 相容層取自 [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server)（MPL-2.0）。
