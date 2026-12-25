package lorek.tachiyomi.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.htmlunit.FormEncodingType
import org.htmlunit.WebConnection
import org.htmlunit.WebRequest
import org.htmlunit.WebRequest.FetchDestination
import org.htmlunit.WebResponse
import org.htmlunit.WebResponseData
import org.htmlunit.util.NameValuePair
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/**
 * PageConnection answers the requests of a page: [intercept] first, as
 * WebViewClient.shouldInterceptRequest does, then the app's own HTTP client,
 * which has the cookies and the Cloudflare handling of the extensions.
 */
internal class PageConnection(
    private val client: OkHttpClient,
    private val userAgent: String,
    private val intercept: (WebResourceRequest) -> WebResourceResponse?,
    private val failed: (WebResourceRequest, IOException) -> Unit,
) : WebConnection {
    private val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var closed = false

    override fun getResponse(webRequest: WebRequest): WebResponse {
        if (closed) throw IOException("The WebView is destroyed")
        val request = PageRequest(webRequest, headersOf(webRequest))
        try {
            val response = intercept(request)?.let { answer(webRequest, it) } ?: fetch(webRequest, request.requestHeaders)
            logger.debug { "WebView: ${request.method} ${request.url}: ${response.statusCode}, ${response.contentLength} bytes" }
            return response
        } catch (e: IOException) {
            logger.debug { "WebView: ${request.method} ${request.url}: $e" }
            if (!closed) failed(request, e)
            throw e
        }
    }

    /** cancel ends the requests under way. */
    fun cancel() = calls.forEach { it.cancel() }

    override fun close() {
        closed = true
        cancel()
    }

    private fun headersOf(request: WebRequest): Map<String, String> {
        val headers = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
        headers.putAll(request.additionalHeaders)
        headers.putIfAbsent("User-Agent", userAgent)
        headers.putIfAbsent("Accept", "*/*")
        // OkHttp decodes only what it asked for itself; the cookies come from its jar.
        headers.remove("Accept-Encoding")
        headers.remove("Cookie")
        return headers
    }

    private fun answer(
        request: WebRequest,
        response: WebResourceResponse,
    ): WebResponse {
        // As in WebView, an answer without data is a failed load.
        val body = response.data?.use { it.readBytes() } ?: throw IOException("Blocked: ${request.url}")
        val headers = response.responseHeaders.orEmpty().filterKeys { !it.equals("Content-Type", true) }.map { NameValuePair(it.key, it.value) }
        val type = response.mimeType?.let { mime -> mime + response.encoding?.let { "; charset=$it" }.orEmpty() }
        return WebResponse(
            WebResponseData(
                body,
                response.statusCode.takeIf { it > 0 } ?: 200,
                response.reasonPhrase ?: "OK",
                headers + listOfNotNull(type?.let { NameValuePair("Content-Type", it) }),
            ),
            request,
            0,
        )
    }

    private fun fetch(
        request: WebRequest,
        headers: Map<String, String>,
    ): WebResponse {
        val start = System.currentTimeMillis()
        val method = request.httpMethod.name
        val call =
            client.newCall(
                Request
                    .Builder()
                    .url(request.url)
                    .headers(headers.toHeaders())
                    .method(method, if (method in BODY_METHODS) bodyOf(request) else null)
                    .build(),
            )
        calls += call
        try {
            if (closed) throw IOException("The WebView is destroyed")
            call.execute().use { response ->
                return WebResponse(
                    WebResponseData(
                        response.body.bytes(),
                        response.code,
                        response.message.ifEmpty { "OK" },
                        response.headers.map { (name, value) -> NameValuePair(name, value) },
                    ),
                    request,
                    System.currentTimeMillis() - start,
                )
            }
        } finally {
            calls -= call
        }
    }

    private fun bodyOf(request: WebRequest): RequestBody {
        request.requestBody?.let { body ->
            val type = request.getAdditionalHeader("Content-Type")?.toMediaTypeOrNull()
            return body.toByteArray(request.charset ?: Charsets.UTF_8).toRequestBody(type)
        }
        val fields = request.requestParameters
        if (request.encodingType == FormEncodingType.MULTIPART && fields.isNotEmpty()) {
            return MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .apply { fields.forEach { addFormDataPart(it.name, it.value.orEmpty()) } }
                .build()
        }
        return FormBody.Builder().apply { fields.forEach { add(it.name, it.value.orEmpty()) } }.build()
    }

    private class PageRequest(
        private val request: WebRequest,
        private val headers: Map<String, String>,
    ) : WebResourceRequest {
        private val uri = Uri.parse(request.url.toString())

        override fun getUrl(): Uri = uri

        override fun isForMainFrame() = request.fetchDestination == FetchDestination.DOCUMENT

        override fun isRedirect() = false

        override fun hasGesture() = false

        override fun getMethod(): String = request.httpMethod.name

        override fun getRequestHeaders() = headers
    }

    private companion object {
        val BODY_METHODS = setOf("POST", "PUT", "PATCH")
    }
}
