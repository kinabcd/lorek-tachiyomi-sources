package lorek.tachiyomi.webview

import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * ChromiumWebViewProvider is the WebView of the extensions, on a headless
 * Chromium: a tab in a browser context of its own, driven over the DevTools
 * Protocol.
 *
 * JavaScript interfaces are functions that a script puts in every document
 * before its own scripts. A call goes out through a binding. One that has a
 * result then opens a prompt, which holds the page until it is answered, as a
 * call to Android holds it.
 */
internal class ChromiumWebViewProvider(
    view: WebView,
    private val chromium: Chromium,
) : PageWebViewProvider(view) {
    /** Tab is what the page has in Chromium. */
    private class Tab(
        val browser: Devtools,
        val context: String,
        val session: String,
        val frame: String,
        val cookies: ContextCookies,
    ) {
        /** Of the frames of other sites, which have sessions of their own. */
        val children: MutableSet<String> = ConcurrentHashMap.newKeySet()
        var script: String? = null
    }

    /** Load is what the app asked for, until the request for it comes. */
    private class Load(
        val headers: Map<String, String> = emptyMap(),
        val post: ByteArray? = null,
        val answer: WebResourceResponse? = null,
    )

    // The names that the page's scripts must not know.
    private val binding = "b" + UUID.randomUUID().toString().replace("-", "")
    private val question = UUID.randomUUID().toString()

    private val requests = Executors.newCachedThreadPool { Thread(it, "webview-request").apply { isDaemon = true } }

    // One, so that the calls of scripts stay in order.
    private val calls = Executors.newSingleThreadExecutor { Thread(it, "webview-calls").apply { isDaemon = true } }
    private val results = ConcurrentHashMap<String, CompletableFuture<String>>()

    @Volatile
    private var tab: Tab? = null

    @Volatile
    private var pending: Load? = null

    // Whether the page shown is Chromium's own, of a load that failed.
    @Volatile
    private var failed = false

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>?,
    ) {
        if (url.startsWith("javascript:")) {
            evaluateJavaScript(Uri.decode(url.removePrefix("javascript:")), null)
        } else {
            load(url, Load(headers = additionalHttpHeaders.orEmpty()))
        }
    }

    override fun postUrl(
        url: String,
        postData: ByteArray?,
    ) = load(url, Load(mapOf("Content-Type" to "application/x-www-form-urlencoded"), postData ?: ByteArray(0)))

    override fun loadDataWithBaseURL(
        baseUrl: String?,
        data: String,
        mimeType: String?,
        encoding: String?,
        historyUrl: String?,
    ) {
        val type = mimeType?.ifEmpty { null } ?: "text/html"
        if (isWeb(baseUrl)) {
            load(baseUrl!!, Load(answer = WebResourceResponse(type, "utf-8", data.byteInputStream())))
        } else {
            load("data:$type;charset=utf-8;base64," + data.toByteArray().base64(), Load())
        }
    }

    override fun stopLoading() {
        tab?.run { browser.send("Page.stopLoading", session) }
    }

    override fun evaluateJavaScript(
        script: String,
        resultCallback: ValueCallback<String>?,
    ) = run {
        val tab = open()
        tab.browser
            .send("Runtime.evaluate", tab.session) {
                put("expression", script)
                put("returnByValue", true)
            }.whenComplete { answer, e ->
                val value = answer?.takeIf { "exceptionDetails" !in it }?.child("result")?.get("value")
                val result = (value ?: JsonNull).toString()
                logger.debug { "WebView: ${script.take(200)} -> ${e?.message ?: result.take(200)}" }
                if (resultCallback != null) post { resultCallback.onReceiveValue(result) }
            }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        try {
            thread.execute {
                tab?.let {
                    if (!it.browser.closed) {
                        runCatching { it.cookies.pull() }
                        it.browser.send("Target.disposeBrowserContext") { put("browserContextId", it.context) }
                    }
                }
                leave()
            }
        } catch (_: RejectedExecutionException) {
        }
        thread.shutdown()
        requests.shutdown()
        calls.shutdown()
    }

    /** leave lets go of the tab. */
    private fun leave() {
        val tab = this.tab ?: return
        this.tab = null
        (tab.children + tab.session).forEach(tab.browser::forget)
        chromium.release()
    }

    private fun load(
        url: String,
        load: Load,
    ) = run {
        started(url)
        val tab =
            try {
                open()
            } catch (e: Exception) {
                logger.error(e) { "WebView: Chromium does not start" }
                fail(url)
                return@run
            }
        // The load before must not take what is for this one.
        tab.command("Page.stopLoading")
        tab.cookies.push()
        tab.configure()
        failed = false
        pending = load.takeIf { isWeb(url) }
        tab.browser.send("Page.navigate", tab.session) { put("url", url) }.whenComplete { answer, e ->
            // Without a new document there is no load event: a download, an answer without content, or a place in the page.
            // Other failures show a page of Chromium's, which navigated() tells of.
            if (e != null || answer.text("errorText") == ABORTED || "loaderId" !in answer) {
                pending = null
                run { finish(url, getTitle()) }
            }
        }
    }

    private fun Tab.command(
        method: String,
        params: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = browser.send(method, session, params).get(TIMEOUT, TimeUnit.SECONDS)

    /** open makes the tab when it is first needed, or again if Chromium ended. */
    private fun open(): Tab {
        tab?.let { return it }
        val browser = chromium.acquire()
        try {
            fun call(
                method: String,
                params: JsonObjectBuilder.() -> Unit,
            ) = browser.send(method, null, params).get(TIMEOUT, TimeUnit.SECONDS)

            val context = call("Target.createBrowserContext") { put("disposeOnDetach", true) }.text("browserContextId")!!
            call("Browser.setDownloadBehavior") {
                put("behavior", "deny")
                put("browserContextId", context)
            }
            val frame =
                call("Target.createTarget") {
                    put("url", "about:blank")
                    put("browserContextId", context)
                }.text("targetId")!! // which is also the ID of its main frame
            val session =
                call("Target.attachToTarget") {
                    put("targetId", frame)
                    put("flatten", true)
                }.text("sessionId")!!
            val tab = Tab(browser, context, session, frame, ContextCookies(browser, context, network.cookieStore))
            browser.listen(session) { method, params -> event(tab, session, method, params) }
            enable(tab, session).get(TIMEOUT, TimeUnit.SECONDS)
            tab.command("Emulation.setDeviceMetricsOverride") {
                put("width", WIDTH)
                put("height", HEIGHT)
                put("deviceScaleFactor", 2.625)
                put("mobile", true)
            }
            this.tab = tab
            thread.schedule({ watch(tab) }, WATCH, TimeUnit.MILLISECONDS)
            return tab
        } catch (e: Exception) {
            chromium.release()
            throw e
        }
    }

    /** enable has Chromium tell of what happens in a session, and ask for its requests. */
    private fun enable(
        tab: Tab,
        session: String,
    ): CompletableFuture<*> {
        val browser = tab.browser
        browser.send("Page.enable", session)
        browser.send("Runtime.enable", session)
        browser.send("Runtime.addBinding", session) { put("name", binding) }
        browser.send("Network.setBypassServiceWorker", session) { put("bypass", true) }
        browser.send("Target.setAutoAttach", session) {
            put("autoAttach", true)
            put("waitForDebuggerOnStart", true)
            put("flatten", true)
        }
        return browser.send("Fetch.enable", session) { putJsonArray("patterns") { addJsonObject { put("urlPattern", "*") } } }
    }

    /** configure applies the settings and the interfaces to the next document. */
    private fun Tab.configure() {
        browser.send("Emulation.setScriptExecutionDisabled", session) { put("value", !settings.javaScriptEnabled) }
        script?.let { old -> browser.send("Page.removeScriptToEvaluateOnNewDocument", session) { put("identifier", old) } }
        script = command("Page.addScriptToEvaluateOnNewDocument") { put("source", interfaceScript()) }.text("identifier")
        setUserAgent(this, session)
    }

    private fun setUserAgent(
        tab: Tab,
        session: String,
    ) {
        val agent = settings.userAgentString
        tab.browser.send("Emulation.setUserAgentOverride", session) {
            put("userAgent", agent)
            if ("Android" in agent) put("platform", "Linux armv81")
        }
    }

    /** watch keeps the cookies the same while the page lives. */
    private fun watch(tab: Tab) {
        if (destroyed || this.tab !== tab) return
        try {
            tab.cookies.push()
            tab.cookies.pull()
        } catch (e: Exception) {
            logger.debug { "WebView: cookies: ${e.message}" }
        }
        if (!destroyed) runCatching { thread.schedule({ watch(tab) }, WATCH, TimeUnit.MILLISECONDS) }
    }

    /** event runs on the thread that reads from Chromium. */
    private fun event(
        tab: Tab,
        session: String,
        method: String,
        params: JsonObject,
    ) {
        when (method) {
            "Fetch.requestPaused" -> {
                val main = params.text("resourceType") == "Document" && params.text("frameId") == tab.frame
                val load = if (main) pending.also { pending = null } else null
                execute(requests) { request(tab, session, params, main, load) }
            }

            "Page.frameNavigated" -> if (session == tab.session) navigated(params.child("frame")!!)

            "Page.navigatedWithinDocument" -> if (params.text("frameId") == tab.frame) address = params.text("url")

            "Page.loadEventFired" -> if (session == tab.session && !failed) loaded(tab)

            "Page.javascriptDialogOpening" -> dialog(tab, session, params)

            "Runtime.bindingCalled" ->
                if (params.text("name") == binding) {
                    val call = Json.parseToJsonElement(params.text("payload")!!) as JsonArray
                    val result = results.computeIfAbsent((call[0] as JsonPrimitive).content) { CompletableFuture() }
                    execute(calls) { result.complete(call(call)) }
                }

            "Runtime.consoleAPICalled" -> console(params)

            "Runtime.exceptionThrown" -> {
                val details = params.child("exceptionDetails")!!
                val message = details.child("exception")?.text("description") ?: details.text("text")
                logger.debug { "WebView: $address: $message" }
            }

            "Target.attachedToTarget" -> attached(tab, params)

            "Target.detachedFromTarget" ->
                params.text("sessionId")?.let {
                    tab.children -= it
                    tab.browser.forget(it)
                }

            "Inspector.targetCrashed", Devtools.GONE -> if (session == tab.session) gone()
        }
    }

    private fun execute(
        executor: Executor,
        block: () -> Unit,
    ) {
        try {
            executor.execute {
                try {
                    block()
                } catch (e: Exception) {
                    if (!destroyed) logger.warn(e) { "WebView: ${e.message}" }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun navigated(frame: JsonObject) {
        if (frame.text("parentId") != null) return
        val unreachable = frame.text("unreachableUrl")
        failed = unreachable != null
        if (unreachable != null) run { fail(unreachable) } else address = frame.text("url") + frame.text("urlFragment").orEmpty()
    }

    private fun fail(url: String) {
        post { viewClient.onReceivedError(view, PageRequest(url, "GET", emptyMap(), main = true), LoadError("The page cannot be loaded")) }
        finish(url, null)
    }

    private fun loaded(tab: Tab) =
        run {
            val url = address.orEmpty()
            tab.cookies.pull()
            val title =
                tab
                    .command("Runtime.evaluate") {
                        put("expression", "document.title")
                        put("returnByValue", true)
                    }.child("result")
                    ?.text("value")
            finish(url, title)
        }

    /** gone tells the client that the page is no more; the next load gets a new tab. */
    private fun gone() =
        run {
            if (tab == null) return@run
            leave()
            val detail =
                object : RenderProcessGoneDetail() {
                    override fun didCrash() = true

                    override fun rendererPriorityAtExit() = 0
                }
            post { viewClient.onRenderProcessGone(view, detail) }
        }

    /** attached sets up the frame of another site or a worker, which waits for it. */
    private fun attached(
        tab: Tab,
        params: JsonObject,
    ) {
        val session = params.text("sessionId")!!
        val info = params.child("targetInfo")!!
        when (info.text("type")) {
            "page" -> {
                // There is one window.
                tab.browser.send("Target.closeTarget") { put("targetId", info.text("targetId")) }
                return
            }

            "iframe" -> {
                tab.children += session
                tab.browser.listen(session) { method, event -> event(tab, session, method, event) }
                enable(tab, session)
                setUserAgent(tab, session)
                tab.browser.send("Page.addScriptToEvaluateOnNewDocument", session) { put("source", interfaceScript()) }
            }
        }
        tab.browser.send("Runtime.runIfWaitingForDebugger", session)
    }

    /** request answers a request of the page, or lets Chromium send it. */
    private fun request(
        tab: Tab,
        session: String,
        params: JsonObject,
        main: Boolean,
        load: Load?,
    ) {
        val id = params.text("requestId")!!
        val sent = params.child("request")!!
        val url = sent.text("url")!!
        val redirected = params.text("redirectedRequestId") != null

        fun reply(
            method: String,
            more: JsonObjectBuilder.() -> Unit = {},
        ) = tab.browser.send(method, session) {
            put("requestId", id)
            more()
        }

        fun refuse(reason: String) = reply("Fetch.failRequest") { put("errorReason", reason) }

        fun fulfill(answer: WebResourceResponse) {
            // As in WebView, an answer without data is a failed load.
            val body = answer.data?.use { it.readBytes() }
            if (body == null) {
                refuse("BlockedByClient")
                return
            }
            reply("Fetch.fulfillRequest") {
                put("responseCode", answer.statusCode.takeIf { it > 0 } ?: 200)
                putJsonArray("responseHeaders") {
                    answer.responseHeaders.orEmpty().filterKeys { !it.equals("Content-Type", true) }.forEach { (name, value) ->
                        addJsonObject {
                            put("name", name)
                            put("value", value)
                        }
                    }
                    answer.mimeType?.let { type ->
                        addJsonObject {
                            put("name", "Content-Type")
                            put("value", type + answer.encoding?.let { "; charset=$it" }.orEmpty())
                        }
                    }
                }
                put("body", body.base64())
            }
        }

        val headers = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
        sent.child("headers")?.forEach { (name, value) -> headers[name] = (value as JsonPrimitive).content }
        load?.headers?.let(headers::putAll)
        val method = if (load?.post != null) "POST" else sent.text("method")!!

        try {
            if (destroyed) return
            load?.answer?.let { return fulfill(it) }
            if (params.text("resourceType") == "Image" && (settings.blockNetworkImage || !settings.loadsImagesAutomatically)) {
                refuse("BlockedByClient")
                return
            }
            // The icon that Chromium looks for by itself; WebView does not.
            if (params.text("resourceType") == "Other" && url.endsWith("/favicon.ico")) {
                refuse("BlockedByClient")
                return
            }
            val request = PageRequest(url, method, headers, main, redirected)
            val answer = intercept(request, main && load == null && !redirected)
            logger.debug { "WebView: $method $url${if (answer != null) ": intercepted, ${answer.statusCode}" else ""}" }
            when {
                answer == null ->
                    reply("Fetch.continueRequest") {
                        if (load == null) return@reply
                        if (load.post != null) {
                            put("method", method)
                            put("postData", load.post.base64())
                        }
                        if (load.headers.isNotEmpty()) {
                            putJsonArray("headers") {
                                headers.forEach { (name, value) ->
                                    addJsonObject {
                                        put("name", name)
                                        put("value", value)
                                    }
                                }
                            }
                        }
                    }

                // The app goes elsewhere, and the page stays.
                main && answer.statusCode == 204 -> refuse("Aborted")

                else -> {
                    // The app may have got cookies along with it.
                    tab.cookies.push()
                    fulfill(answer)
                }
            }
        } catch (e: Exception) {
            refuse("Failed")
            throw e
        }
    }

    private fun dialog(
        tab: Tab,
        session: String,
        params: JsonObject,
    ) {
        fun answer(text: String?) =
            tab.browser.send("Page.handleJavaScriptDialog", session) {
                put("accept", true)
                text?.let { put("promptText", it) }
            }
        if (params.text("type") == "prompt" && params.text("message") == question) {
            val id = params.text("defaultPrompt").orEmpty()
            results.computeIfAbsent(id) { CompletableFuture() }.thenAccept {
                results.remove(id)
                answer(it)
            }
        } else {
            answer(null)
        }
    }

    /** interfaceScript makes the JavaScript interfaces, before the scripts of a document run. */
    private fun interfaceScript(): String {
        val methods =
            buildJsonObject {
                interfaces.forEach { (name, target) ->
                    putJsonObject(name) { scriptMethods(target).forEach { (method, all) -> put(method, all.any { it.returnType != Void.TYPE }) } }
                }
            }
        return """
            (() => {
              const send = window["$binding"], ask = window.prompt.bind(window), parse = JSON.parse, text = JSON.stringify;
              delete window["$binding"];
              const frame = Math.random() + "-";
              let n = 0;
              for (const [name, methods] of Object.entries($methods)) {
                const target = {};
                for (const [method, answers] of Object.entries(methods)) {
                  target[method] = (...args) => {
                    const id = frame + n++;
                    send(text([id, name, method, answers, args.map((a) => a === null || /^(string|number|boolean)$/.test(typeof a) ? a : String(a))]));
                    if (!answers) return;
                    const result = parse(ask("$question", id));
                    if (!result) return;
                    if (result.error) throw new Error(result.error);
                    return result.value;
                  };
                }
                window[name] = target;
              }
            })()
            """.trimIndent()
    }

    /** call calls a method of a JavaScript interface, and gives its result as the script reads it. */
    private fun call(call: JsonArray): String {
        val (id, name, method) = call.take(3).map { (it as JsonPrimitive).content }
        val answers = (call[3] as JsonPrimitive).content == "true"
        val args = call[4] as JsonArray
        if (!answers) results.remove(id)
        val result =
            try {
                val target = interfaces[name] ?: error("$name is gone")
                val function = scriptMethods(target).getValue(method).pick(args.size)
                val values = function.parameterTypes.mapIndexed { i, type -> convert(args.getOrNull(i), type) }
                val value = function.invoke(target, *values.toTypedArray())
                buildJsonObject {
                    when (value) {
                        null -> put("value", JsonNull)
                        is Boolean -> put("value", value)
                        is Number -> put("value", value)
                        is Unit -> Unit
                        else -> put("value", value.toString())
                    }
                }
            } catch (e: Exception) {
                val cause = (e as? InvocationTargetException)?.targetException ?: e
                logger.warn(cause) { "WebView: $name.$method" }
                buildJsonObject { put("error", "Java exception was raised during method invocation") }
            }
        return result.toString()
    }

    private fun convert(
        value: JsonElement?,
        type: Class<*>,
    ): Any? {
        val plain = value as? JsonPrimitive
        val number = plain?.doubleOrNull ?: 0.0
        return when (type) {
            String::class.java -> plain?.contentOrNull
            Boolean::class.javaPrimitiveType -> plain?.contentOrNull == "true"
            Int::class.javaPrimitiveType -> number.toInt()
            Long::class.javaPrimitiveType -> number.toLong()
            Float::class.javaPrimitiveType -> number.toFloat()
            Double::class.javaPrimitiveType -> number
            else -> null
        }
    }

    private fun console(params: JsonObject) {
        val chrome = chromeClient ?: return
        val text =
            (params["args"] as? JsonArray).orEmpty().joinToString(" ") {
                val arg = it as JsonObject
                arg.text("value") ?: arg.text("description") ?: arg.text("type").orEmpty()
            }
        val level =
            when (params.text("type")) {
                "error", "assert" -> ConsoleMessage.MessageLevel.ERROR
                "warning" -> ConsoleMessage.MessageLevel.WARNING
                "debug" -> ConsoleMessage.MessageLevel.DEBUG
                else -> ConsoleMessage.MessageLevel.LOG
            }
        post { chrome.onConsoleMessage(ConsoleMessage(text, address.orEmpty(), 0, level)) }
    }

    private class PageRequest(
        url: String,
        private val method: String,
        private val headers: Map<String, String>,
        private val main: Boolean,
        private val redirect: Boolean = false,
    ) : WebResourceRequest {
        private val uri = Uri.parse(url)

        override fun getUrl(): Uri = uri

        override fun isForMainFrame() = main

        override fun isRedirect() = redirect

        override fun hasGesture() = false

        override fun getMethod() = method

        override fun getRequestHeaders() = headers
    }

    private companion object {
        const val TIMEOUT = 30L
        const val WATCH = 500L
        const val ABORTED = "net::ERR_ABORTED"

        fun isWeb(url: String?) = url != null && (url.startsWith("http://") || url.startsWith("https://"))

        fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)
    }
}
