package lorek.tachiyomi.webview

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import lorek.tachiyomi.Runtime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The WebView of the extensions, with a site that shouldInterceptRequest answers. */
class WebViewTest {
    private val site = HashMap<String, String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val events = LinkedBlockingQueue<String>()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var view: WebView? = null

    private val client =
        object : WebViewClient() {
            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: android.graphics.Bitmap?,
            ) {
                events += "started $url"
            }

            override fun onPageFinished(
                view: WebView?,
                url: String?,
            ) {
                events += "finished $url"
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest,
            ): WebResourceResponse {
                val path = request.url.path.orEmpty()
                requests += "$path ${request.isForMainFrame} ${request.requestHeaders["X-Test"]} ${request.requestHeaders["User-Agent"]}"
                val type = if (path.endsWith(".js")) "text/javascript" else "text/html"
                return WebResourceResponse(type, "utf-8", site[path]?.byteInputStream())
            }
        }

    private fun onView(block: WebView.() -> Unit) {
        main.post {
            val v =
                view ?: WebView(Injekt.get<Application>()).also {
                    it.settings.javaScriptEnabled = true
                    it.settings.userAgentString = "Mozilla/5.0 (Test)"
                    it.webViewClient = client
                    view = it
                }
            v.block()
        }
    }

    private fun event() = assertNotNull(events.poll(20, TimeUnit.SECONDS), "nothing happened")

    private fun eval(script: String): String {
        val results = LinkedBlockingQueue<String>()
        onView { evaluateJavascript(script) { results += it } }
        return assertNotNull(results.poll(20, TimeUnit.SECONDS), "no result")
    }

    @AfterTest
    fun close() = onView { destroy() }

    @Test
    fun `runs the scripts of html given as a page of the site`() {
        site["/order.js"] = "document.querySelector('#b').after(document.querySelector('#a'))"
        onView {
            loadDataWithBaseURL(
                "https://example.com/read",
                "<title>一</title><body><p id=a>甲</p><p id=b>乙</p><script src=/order.js></script></body>",
                "text/html",
                "utf-8",
                null,
            )
        }
        assertEquals(listOf("started https://example.com/read", "finished https://example.com/read"), listOf(event(), event()))
        assertEquals("""["乙","甲"]""", eval("Array.from(document.querySelectorAll('p'), (p) => p.textContent)"))
        assertEquals("\"https://example.com\"", eval("location.origin"))
        assertEquals("null", eval("undefined"))
        assertEquals("null", eval("nothing.here"))
        assertEquals(listOf("/order.js false null Mozilla/5.0 (Test)"), requests.toList())
    }

    @Test
    fun `follows a page that goes elsewhere`() {
        site["/one"] = "<script>setTimeout(() => location.href = '/two', 50)</script>"
        site["/two"] = "<title>二</title>"
        onView { loadUrl("https://example.com/one", mapOf("X-Test" to "yes")) }
        assertEquals(
            listOf("started", "finished", "started", "finished").zip(listOf("one", "one", "two", "two")) { a, b -> "$a https://example.com/$b" },
            List(4) { event() },
        )
        assertEquals("\"二\"", eval("document.title"))
        assertEquals(listOf("/one true yes Mozilla/5.0 (Test)", "/two true null Mozilla/5.0 (Test)"), requests.toList())
    }

    @Test
    fun `gives scripts the JavaScript interfaces`() {
        val got = LinkedBlockingQueue<String>()
        val host =
            object {
                @JavascriptInterface
                fun send(
                    text: String,
                    n: Int,
                ): String {
                    got += "$text $n"
                    return "ok"
                }

                @Suppress("unused")
                fun hidden() = Unit
            }
        site["/"] = "<script>document.title = app.send('頁', 3) + typeof app.hidden</script>"
        onView {
            addJavascriptInterface(host, "app")
            loadUrl("https://example.com/")
        }
        event()
        event()
        assertEquals("頁 3", got.poll())
        assertEquals("\"okundefined\"", eval("document.title"))
    }

    @Test
    fun `finishes a page that cannot be loaded`() {
        onView { loadUrl("https://example.com/missing") }
        assertEquals(listOf("started https://example.com/missing", "finished https://example.com/missing"), listOf(event(), event()))
        assertTrue(requests.single().startsWith("/missing"))
    }

    private companion object {
        init {
            Runtime.dataDir = Files.createTempDirectory("webview-test").toFile().apply { deleteOnExit() }
            Runtime.ensureStarted()
        }
    }
}
