package lorek.tachiyomi.webview

import android.net.Uri
import android.os.Handler
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewProvider
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.webkit.KcefWebSettings
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * PageWebViewProvider is what the WebViews of the extensions have in common,
 * whichever browser is behind them. They have what extensions use to read a
 * page: loading, intercepting requests, running scripts and JavaScript
 * interfaces. Other members fail, or do nothing where nothing comes back.
 *
 * A page has a thread of its own; the callbacks run on the thread of the
 * view, except shouldInterceptRequest, as on Android.
 */
abstract class PageWebViewProvider(
    protected val view: WebView,
) : WebViewProvider by unsupported() {
    protected val settings = KcefWebSettings()
    protected val handler = Handler(view.webViewLooper)
    protected val interfaces = ConcurrentHashMap<String, Any>()
    protected val network: NetworkHelper = Injekt.get()
    protected val thread: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "webview").apply { isDaemon = true } }

    @Volatile
    protected var viewClient = WebViewClient()

    @Volatile
    protected var chromeClient: WebChromeClient? = null

    @Volatile
    protected var destroyed = false

    @Volatile
    protected var address: String? = null

    @Volatile
    private var heading: String? = null

    @Volatile
    private var percent = 100

    override fun init(
        javaScriptInterfaces: Map<String, Any>?,
        privateBrowsing: Boolean,
    ) {
        javaScriptInterfaces?.let(interfaces::putAll)
    }

    override fun getSettings(): WebSettings = settings

    override fun setWebViewClient(client: WebViewClient?) {
        viewClient = client ?: WebViewClient()
    }

    override fun getWebViewClient() = viewClient

    override fun setWebChromeClient(client: WebChromeClient?) {
        chromeClient = client
    }

    override fun getWebChromeClient() = chromeClient

    override fun addJavascriptInterface(
        obj: Any,
        interfaceName: String,
    ) {
        interfaces[interfaceName] = obj
    }

    override fun removeJavascriptInterface(interfaceName: String) {
        interfaces.remove(interfaceName)
    }

    override fun getUrl() = address

    override fun getOriginalUrl() = address

    override fun getTitle() = heading

    override fun getProgress() = percent

    override fun getContentWidth() = WIDTH

    override fun getContentHeight() = HEIGHT

    override fun getViewDelegate(): WebViewProvider.ViewDelegate = VIEW

    override fun getScrollDelegate(): WebViewProvider.ScrollDelegate = SCROLL

    override fun loadUrl(url: String) = loadUrl(url, emptyMap())

    override fun loadData(
        data: String,
        mimeType: String?,
        encoding: String?,
    ) {
        val text = if (encoding == "base64") String(java.util.Base64.getMimeDecoder().decode(data)) else Uri.decode(data)
        loadDataWithBaseURL(null, text, mimeType, encoding, null)
    }

    override fun reload() {
        address?.let(::loadUrl)
    }

    /** run runs [block] on the page's thread. */
    protected fun run(block: () -> Unit) {
        if (destroyed) return
        try {
            thread.execute {
                try {
                    if (!destroyed) block()
                } catch (e: Throwable) {
                    logger.warn(e) { "WebView: ${e.message}" }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    /** post runs [block] on the view's thread. */
    protected fun post(block: () -> Unit) {
        handler.post { if (!destroyed) block() }
    }

    protected fun started(url: String) {
        address = url
        percent = 0
        post { viewClient.onPageStarted(view, url, null) }
    }

    protected fun finish(
        url: String,
        title: String?,
    ) {
        address = url
        percent = 100
        heading = title
        post {
            viewClient.onPageFinished(view, url)
            chromeClient?.onProgressChanged(view, 100)
        }
    }

    /** intercept asks the client for an answer to a request of the page; [navigates] says that the page goes there by itself. */
    protected fun intercept(
        request: WebResourceRequest,
        navigates: Boolean,
    ): WebResourceResponse? {
        if (navigates) {
            if (overrides(request)) return WebResourceResponse("text/plain", "utf-8", 204, "No Content", null, "".byteInputStream())
            started(request.url.toString())
        }
        post { viewClient.onLoadResource(view, request.url.toString()) }
        return viewClient.shouldInterceptRequest(view, request)
    }

    private fun overrides(request: WebResourceRequest): Boolean {
        val answer = CompletableFuture<Boolean>()
        handler.post {
            answer.complete(!destroyed && runCatching { viewClient.shouldOverrideUrlLoading(view, request) }.getOrDefault(false))
        }
        return runCatching { answer.get(OVERRIDE_TIMEOUT, TimeUnit.SECONDS) }.getOrDefault(false)
    }

    protected companion object {
        const val WIDTH = 412
        const val HEIGHT = 915
        private const val OVERRIDE_TIMEOUT = 5L
    }
}

/** scriptMethods are the methods that a JavaScript interface gives to scripts, by name. */
internal fun scriptMethods(target: Any): Map<String, List<Method>> =
    target.javaClass.methods
        .filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
        .onEach { it.isAccessible = true }
        .groupBy { it.name }

/** pick is the method a call with that many arguments means. */
internal fun List<Method>.pick(count: Int): Method = firstOrNull { it.parameterCount == count } ?: first()

private val VIEW = stub<WebViewProvider.ViewDelegate> { null }
private val SCROLL = stub<WebViewProvider.ScrollDelegate> { null }

/** unsupported is a provider without a browser: only members that answer nothing can be called. */
private fun unsupported(): WebViewProvider =
    stub { method ->
        val answers = method.returnType != Void.TYPE || method.parameterTypes.any { it in CALLBACKS }
        if (answers && method.returnType != Boolean::class.javaPrimitiveType) {
            throw UnsupportedOperationException("WebView.${method.name} is not supported")
        }
        null
    }

private val CALLBACKS = setOf(ValueCallback::class.java, WebView.VisualStateCallback::class.java, Message::class.java)

/** stub implements an interface with [answer], or the zero of what a member returns. */
private inline fun <reified T> stub(crossinline answer: (Method) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        answer(method) ?: when (method.returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            else -> null
        }
    } as T
