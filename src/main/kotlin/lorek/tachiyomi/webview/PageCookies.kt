package lorek.tachiyomi.webview

import eu.kanade.tachiyomi.network.PersistentCookieStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.htmlunit.CookieManager
import org.htmlunit.http.Cookie
import java.util.Date

/** PageCookies gives document.cookie the cookies the extensions' requests use. */
internal class PageCookies(
    private val store: PersistentCookieStore,
) : CookieManager() {
    override fun getCookies(): Set<Cookie> =
        store
            .getStoredCookies()
            .filter { it.expiresAt > System.currentTimeMillis() }
            .mapTo(LinkedHashSet()) {
                val domain = if (it.hostOnly) it.domain else "." + it.domain
                Cookie(domain, it.name, it.value, it.path, Date(it.expiresAt), it.secure, it.httpOnly)
            }

    override fun getCookie(name: String): Cookie? = cookies.firstOrNull { it.name == name }

    override fun addCookie(cookie: Cookie) {
        val domain = cookie.domain.removePrefix(".")
        val url = "https://$domain/".toHttpUrlOrNull() ?: return
        val stored =
            okhttp3.Cookie
                .Builder()
                .name(cookie.name)
                .value(cookie.value.orEmpty().trim())
                .path(cookie.path ?: "/")
                .apply {
                    if (cookie.domain.startsWith(".")) domain(domain) else hostOnlyDomain(domain)
                    cookie.expires?.let { expiresAt(it.time) }
                    if (cookie.isSecure) secure()
                    if (cookie.isHttpOnly) httpOnly()
                }.build()
        store.addAll(url, listOf(stored))
    }

    override fun removeCookie(cookie: Cookie) =
        addCookie(Cookie(cookie.domain, cookie.name, cookie.value, cookie.path, Date(0), cookie.isSecure, cookie.isHttpOnly))

    override fun clearExpired(date: Date) = false

    override fun clearCookies() {
        store.removeAll()
    }
}
