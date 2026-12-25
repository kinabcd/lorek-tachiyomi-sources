package lorek.tachiyomi.webview

import android.webkit.WebView
import android.webkit.WebViewProvider
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * WebViews picks the browser of each WebView: Chromium where there is one
 * that starts, unless the settings of the extension say not to; else
 * HtmlUnit.
 */
object WebViews {
    @Volatile
    private var chromium: Chromium? = null

    // The jars of the extensions that do without Chromium.
    private val without: MutableSet<File> = ConcurrentHashMap.newKeySet()

    /** start sets the provider of all WebViews. The profiles of Chromium are kept in [profiles]. */
    internal fun start(
        program: File?,
        profiles: File,
    ) {
        chromium = program?.let { Chromium(it, profiles) }
        WebView.setProviderFactory(::provider)
    }

    /** hasChromium: there is a Chromium to choose. */
    val hasChromium get() = chromium != null

    /** useChromium says whether the extension of a jar uses Chromium; it does unless told otherwise. */
    fun useChromium(
        jar: File,
        use: Boolean,
    ) {
        if (use) without -= jar.absoluteFile else without += jar.absoluteFile
    }

    private fun provider(view: WebView): WebViewProvider {
        val browser = chromium?.takeIf { caller() !in without && it.works } ?: return HtmlUnitWebViewProvider(view)
        return ChromiumWebViewProvider(view, browser)
    }

    /** caller is the jar of the extension that is making a WebView: each has a class loader of its own. */
    private fun caller(): File? =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames
                .map { it.declaringClass.classLoader }
                .filter { it is URLClassLoader }
                .findFirst()
                .map { File((it as URLClassLoader).urLs.first().toURI()).absoluteFile }
                .orElse(null)
        }
}
