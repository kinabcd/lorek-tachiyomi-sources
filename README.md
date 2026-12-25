# lorek-tachiyomi-sources

讓 [Lorek](https://github.com/kinabcd/lorek) 直接使用 Tachiyomi（Mihon）擴充 APK 的來源外掛，不需要另外架設 Suwayomi 伺服器。

外掛是一個 JVM 程式，由 Lorek 啟動，透過標準輸入／輸出以 Lorek 的來源外掛協定（JSON-RPC，見 Lorek 的 `docs/source-plugin.md`）溝通。

> 開發中：可以瀏覽、搜尋、讀取系列與頁面，以及設定擴充的偏好設定；還沒有搜尋篩選。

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

之後在 Lorek 的設定頁新增這個類型的來源。一個來源就是一個擴充，要填：

- **擴充庫**：擴充庫 `index.json` 的網址（例如 `https://example.com/index.json`），或放擴充 APK 的資料夾。用過的擴充庫會出現在建議清單裡。
- **擴充**：擴充的套件名稱。輸入名稱、套件名或語言代碼（如 `zh`）可從擴充庫中搜尋。

選好擴充後，表單下方會出現這個擴充自己的偏好設定（語言、畫質、帳號等）。擴充裡每個語言或網站是一個目錄。

外掛不附任何擴充庫的網址，請自行填入信任的擴充庫。

### 擴充庫

支援兩種 `index.json`：

- 物件，`extensionList.extensions` 列出擴充，`signingKey` 是 APK 簽章憑證的 SHA-256。
- 陣列（舊的 `index.min.json`），APK 在旁邊的 `apk/` 資料夾，簽章金鑰在旁邊 `repo.json` 的 `meta.signingKeyFingerprint`。

從網路下載的 APK 會用 apksig 驗證簽章，憑證必須符合擴充庫的金鑰，否則拒絕使用。沒有金鑰的擴充庫無法使用。擴充庫的清單會保留在資料夾裡，連不上時用上次的；擴充庫已經不再列出的擴充，繼續用之前下載的 APK。

資料夾的 APK 不檢查簽章，請只放自己信任的檔案。

同一個擴充只能用在一個來源，因為擴充的偏好設定是依擴充存的。

`--data` 是外掛自己的資料夾：擴充庫的清單、下載的 APK、轉換後的擴充、擴充的偏好設定與 cookie。省略時用環境變數 `LOREK_TACHIYOMI_DATA`，再沒有就用使用者的資料目錄（Linux 是 `~/.local/share/lorek-tachiyomi-sources`）。

作品的 ID 是「來源 ID～作品網址」，章節的 ID 是章節網址，都不需要另外儲存，所以資料夾遺失也不影響 Lorek 裡的連結。

### WebView 使用 Chromium

少數擴充用 WebView 讀取頁面。`PATH` 裡有 `chromium` 時，WebView 會在 headless Chromium 上執行；沒有，或是無法啟動時，改用內建的 HtmlUnit。

- 會用到 WebView 的擴充，來源設定裡有「WebView 使用 Chromium」，可以關閉。
- 要用別的程式（例如 `chrome-headless-shell`），在 `args` 加上 `"--chromium"` 與它的名稱或路徑。
- 使用的是哪一個，以及 Chromium 的啟動與結束，都會寫在 log。
- 第一次用到 WebView 時才啟動，閒置 60 秒後結束。執行時約多用 400 MB 記憶體。
- 不會用到平常瀏覽器的設定檔，也不開啟網路埠。
- 以 root 執行時（例如容器裡），Chromium 會因為沙箱而拒絕啟動。要使用它，請以一般使用者執行。
- 需要 `/bin/sh`，在 Windows 上一律使用 HtmlUnit。

## 限制

- 沒有 Chromium 時，WebView 以 [HtmlUnit](https://github.com/HtmlUnit/htmlunit) 代替瀏覽器：能載入頁面、執行腳本、攔截請求與使用 JavaScript 介面，但不會畫出畫面，也不認得較新的語法（`class`、`async`／`await`）、WebAssembly 與 WebGL。需要這些的網站要有 Chromium（見「WebView 使用 Chromium」）。要靠 WebView 通過 Cloudflare 等驗證的擴充，兩者都不保證能用。細節見 [docs/webview.md](docs/webview.md)。
- 有 Cloudflare 驗證的網站，透過 Lorek 設定的 FlareSolverr 處理。
- 支援 extensions-lib 1.3–1.6，以及擴充使用的 tachiyomix 1.7 API。R8 內嵌建構子的地方、dex2jar 算錯的 stack map frame 與對介面靜態方法的呼叫，在轉換時修正（`Dex2Jar.kt`）。1.6 的 `memo`（擴充存在作品上的資料）只保留在記憶體，外掛重新啟動後就沒有了。
- jar 約 125 MB，大多是執行 JavaScript 的 GraalJS 與 ICU。

## 授權

[MPL-2.0](LICENSE)。Android 相容層取自 [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server)（MPL-2.0）。
