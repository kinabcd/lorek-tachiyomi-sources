package lorek.tachiyomi.webview

import android.net.Uri
import android.os.Handler
import android.os.Message
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.LoadError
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
import kotlinx.serialization.json.JsonPrimitive
import org.htmlunit.BrowserVersion
import org.htmlunit.HttpMethod
import org.htmlunit.Page
import org.htmlunit.ScriptException
import org.htmlunit.SilentCssErrorHandler
import org.htmlunit.StringWebResponse
import org.htmlunit.WebClient
import org.htmlunit.WebConsole
import org.htmlunit.WebRequest
import org.htmlunit.WebRequest.FetchDestination
import org.htmlunit.WebWindow
import org.htmlunit.corejs.javascript.BaseFunction
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.VarScope
import org.htmlunit.html.HtmlPage
import org.htmlunit.javascript.HtmlUnitScriptable
import org.htmlunit.javascript.JavaScriptEngine
import org.htmlunit.javascript.JavaScriptErrorListener
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.webkit.KcefWebSettings
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.MalformedURLException
import java.net.URI
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * HtmlUnitWebViewProvider is the WebView of the extensions, on HtmlUnit: a
 * browser in Java that runs the scripts of a page but draws nothing. What it
 * has is what extensions use to read a page: loading, intercepting requests,
 * running scripts and JavaScript interfaces. Other members fail, or do
 * nothing where nothing comes back.
 *
 * A page lives on a thread of its own; the callbacks run on the thread of the
 * view, except shouldInterceptRequest, as on Android.
 */
class HtmlUnitWebViewProvider(
    private val view: WebView,
) : WebViewProvider by unsupported() {
    private val settings = KcefWebSettings()
    private val handler = Handler(view.webViewLooper)
    private val interfaces = ConcurrentHashMap<String, Any>()
    private val network: NetworkHelper = Injekt.get()

    private val thread: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "webview").apply { isDaemon = true } }

    @Volatile
    private var viewClient = WebViewClient()

    @Volatile
    private var chromeClient: WebChromeClient? = null

    @Volatile
    private var connection: PageConnection? = null

    @Volatile
    private var destroyed = false

    @Volatile
    private var address: String? = null

    @Volatile
    private var title: String? = null

    @Volatile
    private var progress = 100

    // Only on the page's thread.
    private var browser: WebClient? = null
    private var finished: Page? = null

    // Whether the load under way was asked for by the app, not by the page.
    @Volatile
    private var loading = false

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

    override fun getTitle() = title

    override fun getProgress() = progress

    override fun getContentWidth() = WIDTH

    override fun getContentHeight() = HEIGHT

    override fun getViewDelegate(): WebViewProvider.ViewDelegate = VIEW

    override fun getScrollDelegate(): WebViewProvider.ScrollDelegate = SCROLL

    override fun loadUrl(url: String) = loadUrl(url, emptyMap())

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>?,
    ) {
        if (url.startsWith("javascript:")) {
            evaluateJavaScript(Uri.decode(url.removePrefix("javascript:")), null)
            return
        }
        load(url) { client ->
            val request = WebRequest(URI(url).toURL(), client.browserVersion.htmlAcceptHeader, null)
            additionalHttpHeaders?.forEach(request::setAdditionalHeader)
            client.getPage<Page>(client.mainWindow, request)
        }
    }

    override fun postUrl(
        url: String,
        postData: ByteArray?,
    ) = load(url) { client ->
        val request = WebRequest(URI(url).toURL(), client.browserVersion.htmlAcceptHeader, null)
        request.httpMethod = HttpMethod.POST
        request.charset = Charsets.ISO_8859_1 // byte for byte
        request.setAdditionalHeader("Content-Type", "application/x-www-form-urlencoded")
        request.requestBody = postData?.toString(Charsets.ISO_8859_1).orEmpty()
        client.getPage<Page>(client.mainWindow, request)
    }

    override fun loadData(
        data: String,
        mimeType: String?,
        encoding: String?,
    ) {
        val text = if (encoding == "base64") String(java.util.Base64.getMimeDecoder().decode(data)) else Uri.decode(data)
        loadDataWithBaseURL(null, text, mimeType, encoding, null)
    }

    override fun loadDataWithBaseURL(
        baseUrl: String?,
        data: String,
        mimeType: String?,
        encoding: String?,
        historyUrl: String?,
    ) {
        val url = baseUrl?.takeIf { it.startsWith("http") } ?: "about:blank"
        load(url) { client ->
            val response = StringWebResponse(data, Charsets.UTF_8, if (url == "about:blank") WebRequest.newAboutBlankRequest().url else URL(url))
            client.loadWebResponseInto(response, client.mainWindow)
        }
    }

    override fun reload() {
        address?.let(::loadUrl)
    }

    override fun stopLoading() {
        connection?.cancel()
    }

    override fun evaluateJavaScript(
        script: String,
        resultCallback: ValueCallback<String>?,
    ) = run {
        val result = evaluate(script)
        logger.debug { "WebView: ${script.take(200)} -> ${result.take(200)}" }
        if (resultCallback != null) post { resultCallback.onReceiveValue(result) }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        connection?.close()
        try {
            thread.execute { browser?.close() }
        } catch (_: RejectedExecutionException) {
        }
        thread.shutdown()
    }

    /** run runs [block] on the page's thread. */
    private fun run(block: () -> Unit) {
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
    private fun post(block: () -> Unit) {
        handler.post { if (!destroyed) block() }
    }

    private fun load(
        url: String,
        block: (WebClient) -> Unit,
    ) = run {
        loading = true
        started(url)
        val client = open()
        val before = client.mainWindow.enclosedPage
        try {
            block(client)
        } catch (e: IOException) {
            // PageConnection told the client.
            logger.debug(e) { "WebView: $url" }
        } finally {
            loading = false
        }
        // A load that brought no page is finished too, as on Android.
        if (client.mainWindow.enclosedPage === before) finish(url) else checkFinished()
    }

    private fun started(url: String) {
        address = url
        progress = 0
        post { viewClient.onPageStarted(view, url, null) }
    }

    private fun finish(url: String) {
        address = url
        progress = 100
        title = (browser?.mainWindow?.enclosedPage as? HtmlPage)?.titleText
        post {
            viewClient.onPageFinished(view, url)
            chromeClient?.onProgressChanged(view, 100)
        }
    }

    /** checkFinished tells the client of a page once it is loaded, also one the page itself went to. */
    private fun checkFinished() {
        val page = browser?.mainWindow?.enclosedPage ?: return
        if (page === finished || (page is HtmlPage && page.readyState != "complete")) return
        finished = page
        finish(page.url.toString())
    }

    private fun evaluate(script: String): String {
        val page = browser?.mainWindow?.enclosedPage as? HtmlPage
        if (page == null || !settings.javaScriptEnabled) return "null"
        // The value comes back as JSON, null where it has none.
        val source = "(function(v){try{return JSON.stringify(v)}catch(e){return '{}'}})((0,eval)(${quote(script)}))"
        return page.executeJavaScript(source).javaScriptResult as? String ?: "null"
    }

    /** open makes the browser at the first load, when the settings are known. */
    private fun open(): WebClient {
        val agent = settings.userAgentString
        browser?.let {
            if (it.browserVersion.userAgent == agent) return it.also(::configure)
            it.close()
            finished = null
        }
        val version =
            BrowserVersion
                .BrowserVersionBuilder(BrowserVersion.CHROME)
                .setUserAgent(agent)
                .setApplicationVersion(agent.removePrefix("Mozilla/"))
                .apply { if ("Android" in agent) setPlatform("Linux armv81") }
                .build()
        val client = WebClient(version)
        val connection =
            PageConnection(
                network.client.newBuilder().followRedirects(false).build(),
                agent,
                ::intercept,
            ) { request, error ->
                post { viewClient.onReceivedError(view, request, LoadError(error.message ?: error.toString())) }
            }
        client.webConnection = connection
        client.cookieManager = PageCookies(network.cookieStore)
        client.javaScriptEngine = Engine(client)
        client.javaScriptTimeout = SCRIPT_TIMEOUT
        client.javaScriptErrorListener = Errors
        client.cssErrorHandler = SilentCssErrorHandler()
        client.setIncorrectnessListener { _, _ -> }
        client.setRefreshHandler { page, url, seconds -> refresh(page, url, seconds) }
        client.webConsole.setLogger(Console())
        client.mainWindow.innerWidth = WIDTH
        client.mainWindow.innerHeight = HEIGHT
        configure(client)
        this.connection = connection
        if (browser == null) thread.scheduleWithFixedDelay(::watch, WATCH, WATCH, TimeUnit.MILLISECONDS)
        browser = client
        if (destroyed) connection.close()
        return client
    }

    private fun configure(client: WebClient) =
        client.options.run {
            isJavaScriptEnabled = settings.javaScriptEnabled
            isDownloadImages = settings.loadsImagesAutomatically && !settings.blockNetworkImage
            isThrowExceptionOnScriptError = false
            isThrowExceptionOnFailingStatusCode = false
            isPrintContentOnFailingStatusCode = false
            isWebSocketEnabled = false
            screenWidth = WIDTH
            screenHeight = HEIGHT
        }

    private fun watch() {
        try {
            if (!destroyed) checkFinished()
        } catch (e: Throwable) {
            logger.warn(e) { "WebView: ${e.message}" }
        }
    }

    /** intercept asks the client for an answer to a request of the page. */
    private fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (request.isForMainFrame && !loading) {
            // The page goes elsewhere by itself.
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

    private fun refresh(
        page: Page,
        url: URL,
        seconds: Int,
    ) {
        val go = {
            if (page.enclosingWindow.enclosedPage === page || seconds == 0) {
                val request = WebRequest(url, page.enclosingWindow.webClient.browserVersion.htmlAcceptHeader, null)
                if (page.enclosingWindow !== page.enclosingWindow.topWindow) request.fetchDestination = FetchDestination.IFRAME
                page.enclosingWindow.webClient.getPage<Page>(page.enclosingWindow, request)
            }
        }
        if (seconds == 0) {
            go()
        } else if (!destroyed) {
            thread.schedule({ run { go() } }, seconds.toLong(), TimeUnit.SECONDS)
        }
    }

    /** Engine puts the JavaScript interfaces in every page. */
    private inner class Engine(
        client: WebClient,
    ) : JavaScriptEngine(client) {
        override fun initialize(
            webWindow: WebWindow,
            page: Page?,
        ) {
            super.initialize(webWindow, page)
            if (interfaces.isEmpty()) return
            val window = webWindow.getScriptableObject<HtmlUnitScriptable>() ?: return
            contextFactory.call { cx ->
                interfaces.forEach { (name, target) -> ScriptableObject.putProperty(window, name, bridge(cx, window, target)) }
            }
        }

        private fun bridge(
            cx: Context,
            window: HtmlUnitScriptable,
            target: Any,
        ): Scriptable {
            val scope = ScriptableObject.getTopLevelScope(window.parentScope)
            val bridge = cx.newObject(scope)
            target.javaClass.methods
                .filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
                .groupBy { it.name }
                .forEach { (name, methods) -> ScriptableObject.putProperty(bridge, name, HostFunction(scope, target, methods)) }
            return bridge
        }
    }

    private class HostFunction(
        scope: VarScope,
        private val target: Any,
        private val methods: List<Method>,
    ) : BaseFunction(scope) {
        override fun call(
            cx: Context,
            newTarget: Any?,
            scope: VarScope,
            thisObj: Any?,
            args: Array<Any?>,
        ): Any? {
            val method = methods.firstOrNull { it.parameterCount == args.size } ?: methods.first()
            val values = method.parameterTypes.mapIndexed { i, type -> convert(args.getOrNull(i), type) }
            method.isAccessible = true
            val result =
                try {
                    method.invoke(target, *values.toTypedArray())
                } catch (e: InvocationTargetException) {
                    logger.warn(e.targetException) { "WebView: ${method.name}" }
                    throw Context.reportRuntimeError("Java exception was raised during method invocation")
                }
            return if (method.returnType == Void.TYPE) Undefined.instance else result
        }

        private fun convert(
            value: Any?,
            type: Class<*>,
        ): Any? =
            when (type) {
                String::class.java -> if (value == null || Undefined.isUndefined(value)) value?.let { "undefined" } else Context.toString(value)
                Boolean::class.javaPrimitiveType -> Context.toBoolean(value)
                Int::class.javaPrimitiveType -> Context.toNumber(value).toInt()
                Long::class.javaPrimitiveType -> Context.toNumber(value).toLong()
                Float::class.javaPrimitiveType -> Context.toNumber(value).toFloat()
                Double::class.javaPrimitiveType -> Context.toNumber(value)
                else -> null
            }
    }

    private inner class Console : WebConsole.Logger {
        override fun isTraceEnabled() = false

        override fun trace(message: Any?) = Unit

        override fun isDebugEnabled() = true

        override fun debug(message: Any?) = send(message, ConsoleMessage.MessageLevel.DEBUG)

        override fun isInfoEnabled() = true

        override fun info(message: Any?) = send(message, ConsoleMessage.MessageLevel.LOG)

        override fun isWarnEnabled() = true

        override fun warn(message: Any?) = send(message, ConsoleMessage.MessageLevel.WARNING)

        override fun isErrorEnabled() = true

        override fun error(message: Any?) = send(message, ConsoleMessage.MessageLevel.ERROR)

        private fun send(
            message: Any?,
            level: ConsoleMessage.MessageLevel,
        ) {
            val chrome = chromeClient ?: return
            post { chrome.onConsoleMessage(ConsoleMessage(message.toString(), address.orEmpty(), 0, level)) }
        }
    }

    /** Errors of a page's scripts are the page's own; they show at the debug level. */
    private object Errors : JavaScriptErrorListener {
        override fun scriptException(
            page: HtmlPage?,
            e: ScriptException,
        ) = logger.debug { "WebView: ${page?.url}: ${e.message}" }

        override fun timeoutError(
            page: HtmlPage?,
            allowed: Long,
            took: Long,
        ) = logger.warn { "WebView: ${page?.url}: a script ran over $allowed ms" }

        override fun malformedScriptURL(
            page: HtmlPage?,
            url: String?,
            e: MalformedURLException?,
        ) = logger.debug { "WebView: ${page?.url}: bad script address $url" }

        override fun loadScriptError(
            page: HtmlPage?,
            url: URL?,
            e: Exception?,
        ) = logger.debug { "WebView: ${page?.url}: $url: ${e?.message}" }

        override fun warn(
            message: String?,
            source: String?,
            line: Int,
            lineSource: String?,
            offset: Int,
        ) = Unit
    }

    companion object {
        private const val WIDTH = 412
        private const val HEIGHT = 915
        private const val SCRIPT_TIMEOUT = 30_000L
        private const val WATCH = 100L
        private const val OVERRIDE_TIMEOUT = 5L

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

        private val WebClient.mainWindow: WebWindow get() = topLevelWindows.first()

        private fun quote(text: String) =
            JsonPrimitive(text).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    }
}
