package lorek.tachiyomi.webview

import android.webkit.WebResourceError
import android.webkit.WebViewClient

internal class LoadError(
    private val description: String,
) : WebResourceError() {
    override fun getErrorCode() = WebViewClient.ERROR_UNKNOWN

    override fun getDescription(): CharSequence = description
}
