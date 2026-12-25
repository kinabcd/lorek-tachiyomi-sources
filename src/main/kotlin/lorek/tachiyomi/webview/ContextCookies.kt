package lorek.tachiyomi.webview

import eu.kanade.tachiyomi.network.PersistentCookieStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.TimeUnit

/**
 * ContextCookies keeps the cookies of a WebView in Chromium and those of the
 * extensions' requests the same. Only what changed since the last time is
 * copied, so that an old value does not come back.
 */
internal class ContextCookies(
    private val browser: Devtools,
    private val context: String,
    private val store: PersistentCookieStore,
) {
    private data class Key(
        val domain: String,
        val path: String,
        val name: String,
    )

    private val known = HashMap<Key, String>()

    private val Cookie.key get() = Key(domain, path, name)

    /** push gives Chromium the cookies that the extensions' requests got. */
    @Synchronized
    fun push() {
        val now = System.currentTimeMillis()
        val changed = store.getStoredCookies().filter { it.expiresAt > now && known[it.key] != it.value }
        if (changed.isEmpty()) return
        try {
            set(changed)
        } catch (_: Exception) {
            // One that Chromium refuses makes it refuse all.
            changed.forEach { runCatching { set(listOf(it)) } }
        }
        changed.forEach { known[it.key] = it.value }
    }

    private fun set(cookies: List<Cookie>) {
        browser
            .send("Storage.setCookies") {
                put("browserContextId", context)
                putJsonArray("cookies") {
                    cookies.forEach {
                        addJsonObject {
                            put("name", it.name)
                            put("value", it.value)
                            put("path", it.path)
                            put("secure", it.secure)
                            put("httpOnly", it.httpOnly)
                            // A cookie of the host alone has an address in place of a domain.
                            if (it.hostOnly) put("url", "${if (it.secure) "https" else "http"}://${it.domain}/") else put("domain", "." + it.domain)
                            if (it.persistent && it.expiresAt < FAR) put("expires", it.expiresAt / 1000.0)
                        }
                    }
                }
            }.get(TIMEOUT, TimeUnit.SECONDS)
    }

    /** pull gives the extensions' requests the cookies that the pages got. */
    @Synchronized
    fun pull() {
        val answer = browser.send("Storage.getCookies") { put("browserContextId", context) }.get(TIMEOUT, TimeUnit.SECONDS)
        (answer["cookies"] as JsonArray).forEach { item ->
            val cookie = (item as JsonObject).toCookie() ?: return@forEach
            if (known[cookie.key] == cookie.value) return@forEach
            val url = "https://${cookie.domain}/".toHttpUrlOrNull() ?: return@forEach
            store.addAll(url, listOf(cookie))
            known[cookie.key] = cookie.value
        }
    }

    private fun JsonObject.toCookie(): Cookie? =
        runCatching {
            val domain = text("domain")!!
            Cookie
                .Builder()
                .name(text("name")!!)
                .value(text("value")!!)
                .path(text("path")!!)
                .apply {
                    if (domain.startsWith(".")) domain(domain.drop(1)) else hostOnlyDomain(domain)
                    val expires = (this@toCookie["expires"] as? JsonPrimitive)?.doubleOrNull ?: -1.0
                    if (expires > 0) expiresAt((expires * 1000).toLong())
                    if (flag("secure")) secure()
                    if (flag("httpOnly")) httpOnly()
                }.build()
        }.getOrNull()

    private fun JsonObject.flag(name: String) = (this[name] as? JsonPrimitive)?.booleanOrNull == true

    private companion object {
        const val TIMEOUT = 10L
        const val FAR = 253_402_300_799_000L // the end of year 9999, which stands for no end
    }
}
