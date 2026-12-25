package lorek.tachiyomi.webview

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewProvider
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.NetworkHelper
import lorek.tachiyomi.Runtime
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assumptions.assumeTrue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HtmlUnitWebViewTest : WebViewTest({ HtmlUnitWebViewProvider(it) })

/** These need a Chromium: the one of the environment variable CHROMIUM, or /usr/bin/chromium. */
class ChromiumWebViewTest : WebViewTest({ ChromiumWebViewProvider(it, browser) }) {
    @BeforeTest
    fun installed() = assumeTrue(program.canExecute(), "no $program")

    @Test
    fun `runs modern scripts and modules`() {
        site["/"] = "<script type=module>import { name } from './name.js'; const got = await name(); class A { #n = got; get() { return this.#n } } document.title = new A().get()</script>"
        site["/name.js"] = "export const name = async () => '模組'"
        onView { loadUrl("https://example.com/") }
        event()
        event()
        // The load event does not wait for a module that does.
        repeat(50) { if (eval("document.title") == "\"\"") Thread.sleep(20) }
        assertEquals("\"模組\"", eval("document.title"))
    }

    @Test
    fun `gives scripts long results in frames too`() {
        val host =
            object {
                @JavascriptInterface
                fun long(text: String) = text.repeat(1_000_000)

                @JavascriptInterface
                fun fails(): String = error("no")
            }
        site["/"] = "<iframe src=/frame></iframe>"
        site["/frame"] = "<script>parent.got = app.long('長文').length; try { app.fails() } catch (e) { parent.failed = e.message }</script>"
        onView {
            addJavascriptInterface(host, "app")
            loadUrl("https://example.com/")
        }
        event()
        event()
        assertEquals("2000000", eval("got"))
        assertEquals("\"Java exception was raised during method invocation\"", eval("failed"))
    }

    @Test
    fun `asks for the requests of a frame of another site, which has the interfaces`() {
        val got = LinkedBlockingQueue<String>()
        val host =
            object {
                @JavascriptInterface
                fun send(text: String) {
                    got += text
                }
            }
        site["/"] = "<iframe src=https://other.test/frame></iframe>"
        site["/frame"] = "<script src=/frame.js></script>"
        site["/frame.js"] = "app.send(location.origin)"
        onView {
            addJavascriptInterface(host, "app")
            loadUrl("https://example.com/")
        }
        assertEquals("https://other.test", got.poll(20, TimeUnit.SECONDS))
        assertEquals(listOf("/ true", "/frame false", "/frame.js false"), requests.map { it.split(" ").take(2).joinToString(" ") })
    }

    @Test
    fun `shares the cookies with the requests of extensions`() {
        val store = Injekt.get<NetworkHelper>().cookieStore
        val url = "https://cookies.example.com/".toHttpUrl()
        store.addAll(url, listOf(Cookie.parse(url, "app=1; Path=/")!!, Cookie.parse(url, "secret=2; Path=/; HttpOnly")!!))
        site["/"] = "<script>document.title = document.cookie; document.cookie = 'page=3; path=/; max-age=1000'</script>"
        onView { loadUrl("$url") }
        event()
        event()
        assertEquals("\"app=1\"", eval("document.title"))
        assertEquals(setOf("app" to "1", "secret" to "2", "page" to "3"), store.get(url).map { it.name to it.value }.toSet())
    }

    private companion object {
        val program = File(System.getenv("CHROMIUM") ?: "/usr/bin/chromium")
        val browser by lazy { Chromium(program, File(Runtime.dataDir, "chromium")) }
    }
}

/** The WebView of the extensions, with a site that shouldInterceptRequest answers. */
abstract class WebViewTest(
    private val provider: (WebView) -> WebViewProvider,
) {
    protected var answers = true
    private var override = false
    protected val site = HashMap<String, String>()
    protected val requests = CopyOnWriteArrayList<String>()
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

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest,
            ): Boolean {
                if (override) events += "override ${request.url}"
                return override
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest,
                error: WebResourceError?,
            ) {
                if (request.isForMainFrame && !answers) events += "error ${request.url}"
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                if (!answers) return null
                val path = request.url.path.orEmpty()
                requests += "$path ${request.isForMainFrame} ${request.requestHeaders["X-Test"]} ${request.requestHeaders["User-Agent"]}"
                val type = if (path.endsWith(".js")) "text/javascript" else "text/html"
                return WebResourceResponse(type, "utf-8", site[path]?.byteInputStream())
            }
        }

    protected fun onView(block: WebView.() -> Unit) {
        main.post {
            WebView.setProviderFactory { provider(it) }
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

    protected fun event() = assertNotNull(events.poll(20, TimeUnit.SECONDS), "nothing happened")

    protected fun eval(script: String): String {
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

    @Test
    fun `tells of a page that cannot be reached`() {
        answers = false
        onView { loadUrl("http://127.0.0.1:9/") }
        assertEquals(listOf("started http://127.0.0.1:9/", "error http://127.0.0.1:9/", "finished http://127.0.0.1:9/"), List(3) { event() })
        assertNull(events.poll(2, TimeUnit.SECONDS), "it loads again")
    }

    @Test
    fun `sends headers, posts and cookies, and follows redirects`() {
        answers = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start") {
            it.responseHeaders.add("Set-Cookie", "token=${it.requestHeaders.getFirst("X-Test")}; Path=/; HttpOnly")
            it.responseHeaders.add("Location", "/end")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        server.createContext("/end") {
            val body = it.requestBody.readBytes().decodeToString()
            val text = "${it.requestMethod} $body ${it.requestHeaders.getFirst("Cookie")} ${it.requestHeaders.getFirst("User-Agent")}".toByteArray()
            it.responseHeaders.add("Content-Type", "text/html")
            it.sendResponseHeaders(200, text.size.toLong())
            it.responseBody.write(text)
            it.close()
        }
        server.start()
        try {
            val site = "http://127.0.0.1:${server.address.port}"
            onView { loadUrl("$site/start", mapOf("X-Test" to "yes")) }
            assertEquals(listOf("started $site/start", "finished $site/end"), List(2) { event() })
            assertEquals("\"GET  token=yes Mozilla/5.0 (Test)\"", eval("document.body.textContent"))
            val cookies = Injekt.get<NetworkHelper>().cookieStore.get(site.toHttpUrl())
            assertEquals(listOf("token=yes"), cookies.map { "${it.name}=${it.value}" })
            onView { postUrl("$site/end", "a=1&b=2".toByteArray()) }
            event()
            event()
            assertEquals("\"POST a=1&b=2 token=yes Mozilla/5.0 (Test)\"", eval("document.body.textContent"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `stays where the app does not let the page go`() {
        override = true
        site["/one"] = "<title>一</title><script>setTimeout(() => location.href = '/two', 50)</script>"
        onView { loadUrl("https://example.com/one") }
        assertEquals(listOf("started https://example.com/one", "finished https://example.com/one", "override https://example.com/two"), List(3) { event() })
        assertEquals("\"一\"", eval("document.title"))
        assertEquals(1, requests.size)
    }

    private companion object {
        init {
            Runtime.dataDir = Files.createTempDirectory("webview-test").toFile().apply { deleteOnExit() }
            Runtime.ensureStarted()
        }
    }
}
