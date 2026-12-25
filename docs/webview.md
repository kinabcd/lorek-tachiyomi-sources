# WebView

擴充用的 WebView 有兩種實作（`src/main/kotlin/lorek/tachiyomi/webview`）：headless Chromium（有安裝時的預設），以及內建的 HtmlUnit。`WebViews.kt` 依是否能啟動與來源的設定選擇。這份文件說明兩者的做法與限制，以及 HtmlUnit 可以怎麼擴充。標「未做」的還沒有實作，內容是推論。

## HtmlUnit（5.10.0）

| 可用 | 不可用 |
|---|---|
| `?.`、`??`、`??=`、展開、解構、generator、樣板字串、BigInt、regex lookbehind | `class`、`async`／`await` |
| `fetch`、`Promise`、`Proxy`、`crypto.subtle`、`TextEncoder`、`MutationObserver`、`Worker`（只確認物件存在） | `WebAssembly`、`customElements` |
| canvas 2D 的 `getImageData`、`toDataURL`（只確認能呼叫） | WebGL（`getContext('webgl')` 是 `null`） |

- 不執行 `<script type="module">`（未測）。
- WebSocket 是關閉的（`isWebSocketEnabled = false`）。
- 單一腳本最多執行 30 秒（`SCRIPT_TIMEOUT`）；擴充等 WebView 的時間通常也是 30 秒。

## Chromium

`ChromiumWebViewProvider` 以 DevTools Protocol 遙控，每個 WebView 是一個獨立的 browser context。

| WebView 的功能 | 做法 |
|---|---|
| 與 Chromium 的連線 | `--remote-debugging-pipe`（`Devtools.kt`）。管線關閉時 Chromium 就會結束，外掛被強制終止也不會留下行程 |
| `shouldInterceptRequest` | `Fetch.requestPaused`；沒有攔截的請求由 Chromium 自己送出，不經過 OkHttp |
| `loadDataWithBaseURL`、`postUrl`、附加標頭 | 照常前往網址，再改寫第一個請求或直接回應內容 |
| JavaScript 介面 | 在文件的腳本之前放入函式，以 binding 送出呼叫；有傳回值的再用 `prompt()` 讓頁面停下來等結果 |
| cookie | 與 `PersistentCookieStore` 雙向複製有改變的部分（`ContextCookies.kt`）；網頁刪除的 cookie 不會同步 |
| 其他網站的 iframe | 各有自己的 session，設定相同；其中有傳回值的介面沒有作用，因為 Chromium 不讓它們使用 `prompt()` |

- **啟動與結束**：所有 WebView 共用一個 Chromium，第一次用到時啟動，閒置 60 秒後結束，中途意外結束時，下次載入會重新啟動。執行時約用 380 MB 記憶體（PSS）。
- **設定檔**：放在 `--data` 資料夾的 `chromium`，每次啟動各用一個。
- **與 HtmlUnit 的差別**：子資源載入失敗時不會呼叫 `onReceivedError`，只有主頁面會。
- **未做**：`WebViewGlueBridge` 的功能（訊息監聽、client hints 等）、截圖與捲動。
- **測試**：`ChromiumWebViewTest` 使用環境變數 `CHROMIUM` 或 `/usr/bin/chromium`，沒有就略過。

## 先找出原因

先從 log 確認用的是哪一個：

| log | 意思 |
|---|---|
| `…: WebView uses Chromium` | 使用 Chromium |
| `…: WebView uses HtmlUnit, as Chromium is turned off in its settings` | 來源的設定關閉了 Chromium |
| `…: WebView uses HtmlUnit, as there is no Chromium` | 找不到 Chromium |
| `… does not start, using HtmlUnit instead` | Chromium 無法啟動 |
| `Chromium started`、`Chromium stopped` | 啟動、閒置後結束 |
| `Chromium ended by itself` | 意外結束，後面是它最後的錯誤訊息 |

Chromium 能用而 HtmlUnit 不行，問題就在 HtmlUnit 缺少的功能，直接用 Chromium 即可；不能或不想用 Chromium 時才需要下面的 A～C。

用一份 `logback.xml` 把 `lorek.tachiyomi.webview` 設為 `DEBUG`，以 `-Dlogback.configurationFile=/path/logback.xml` 啟動外掛（放在 `-jar` 之前）。log 會列出每個請求、腳本錯誤與 `evaluateJavascript` 的結果。

| log 或現象 | 往哪裡試 |
|---|---|
| `missing ; before statement`、`identifier is a reserved word: class` | A |
| 網站用 `<script type="module">` | A + B |
| `… is not defined`、`… is not a function` | C |
| 需要 WebAssembly、WebGL、實際排版，或 A～C 太慢 | Chromium |
| 網站驗證（Cloudflare 等） | 用 Lorek 設定的 FlareSolverr，不在這裡處理 |

腳本出錯不一定要處理：要先確認擴充要的結果真的受影響。例如 BiliManga 的頁面有一段 `async` 腳本會失敗，但它只檢查圖片格式，頁序不受影響。

## A. Babel 轉換新語法（未做）

- **做法**：HtmlUnit 的 `ScriptPreProcessor`（`WebClient.setScriptPreProcessor`）在腳本執行前可以改寫原始碼。用外掛已內含的 GraalJS 執行 `@babel/standalone`，把腳本轉成舊語法。
- **材料**：`@babel/standalone` 8.1.9（MIT）的 `babel.min.js` 約 2.3 MB，內含 classes、async-to-generator、regenerator、modules-systemjs 等轉換。
- **要點**
  - 只轉 HtmlUnit 解析不了的腳本。
  - 轉換結果以「原始碼的雜湊 + Babel 版本」存檔，只有第一次慢。
  - Babel 只載入一次，不要每個 WebView 各載一份。
- **要測**
  - GraalJS 載入 Babel 的時間，以及轉換 100 KB、500 KB、1 MB 腳本的時間。GraalJS 在一般 JDK 上沒有 JIT 編譯，預期會慢。
  - `async` 轉換後需要的 regenerator 輔助程式在 HtmlUnit 裡能不能用。
  - `eval` 與 `new Function` 產生的程式碼會不會經過 `ScriptPreProcessor`。
  - 會檢查自身原始碼（`Function.prototype.toString`）的混淆腳本，轉換後是否還能執行。

## B. Babel + SystemJS 載入 ES module（未做）

- **做法**
  1. 頁面載入時先放入 SystemJS（6.15.1，MIT）。
  2. HTML 解析完後，找出 `<script type="module">`，改以 `System.import(網址)` 依序載入；寫在頁面裡的模組先轉換再執行。
  3. Babel 用 `modules-systemjs` 把 `import`／`export` 轉成 `System.register`。SystemJS 以 `<script>` 標籤抓相依檔案，所以每個檔案都應該會經過 A 的轉換與擴充的請求攔截。
- 不需要自己解析相依關係或合併檔案。
- **要測**
  - 相依檔案是否真的都經過 `ScriptPreProcessor`，並能分辨它們是模組。
  - 動態 `import()`、`import.meta`、最上層的 `await`、import map。
  - `onPageFinished` 的時機：模組還在載入時不能太早通知擴充。
  - 有數十個檔案時，第一次的總時間。

## C. 補充缺少的 API（未做）

- **做法**：在頁面的腳本之前放入 polyfill；`HtmlUnitWebViewProvider` 的 `Engine.initialize` 在同樣的時機放入 JavaScript 介面。
- 只補擴充實際用到的，例如 `customElements`。WebAssembly、WebGL 不用這個方法補，直接用 Chromium。

## 判斷標準

依 A → B → C 的順序試，並以實際跑不動的擴充來測，不要預先做。符合任一項就改用 Chromium：

- 結果存檔之後，載入仍然要 10 秒以上，或第一次載入會超過擴充的等待時間。
- 補了 A～C，仍然接連缺別的功能。

驗證時不能只看有沒有錯誤。頁序這類結果算錯也不會報錯，要拿同一份 HTML、同樣的攔截規則與同一段查詢，在真的 Chromium 跑一次並比對。
