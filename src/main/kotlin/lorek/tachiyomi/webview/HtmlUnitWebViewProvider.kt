package lorek.tachiyomi.webview

import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebView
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
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.MalformedURLException
import java.net.URI
import java.net.URL
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * HtmlUnitWebViewProvider is the WebView of the extensions, on HtmlUnit: a
 * browser in Java that runs the scripts of a page but draws nothing.
 */
class HtmlUnitWebViewProvider(
    view: WebView,
) : PageWebViewProvider(view) {
    @Volatile
    private var connection: PageConnection? = null

    // Only on the page's thread.
    private var browser: WebClient? = null
    private var finished: Page? = null

    // Whether the load under way was asked for by the app, not by the page.
    @Volatile
    private var loading = false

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
        if (client.mainWindow.enclosedPage === before) finish(url, titleNow()) else checkFinished()
    }

    private fun titleNow() = (browser?.mainWindow?.enclosedPage as? HtmlPage)?.titleText

    /** checkFinished tells the client of a page once it is loaded, also one the page itself went to. */
    private fun checkFinished() {
        val page = browser?.mainWindow?.enclosedPage ?: return
        if (page === finished || (page is HtmlPage && page.readyState != "complete")) return
        finished = page
        finish(page.url.toString(), titleNow())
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
                { intercept(it, it.isForMainFrame && !loading) },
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
            scriptMethods(target)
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
            val method = methods.pick(args.size)
            val values = method.parameterTypes.mapIndexed { i, type -> convert(args.getOrNull(i), type) }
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
        private const val SCRIPT_TIMEOUT = 30_000L
        private const val WATCH = 100L

        private val WebClient.mainWindow: WebWindow get() = topLevelWindows.first()

        private fun quote(text: String) =
            JsonPrimitive(text).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    }
}
