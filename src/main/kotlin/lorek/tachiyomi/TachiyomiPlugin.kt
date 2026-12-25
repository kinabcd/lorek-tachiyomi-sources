package lorek.tachiyomi

import io.github.oshai.kotlinlogging.KotlinLogging
import lorek.tachiyomi.rpc.Field
import lorek.tachiyomi.rpc.Instance
import lorek.tachiyomi.rpc.InvalidException
import lorek.tachiyomi.rpc.Option
import lorek.tachiyomi.rpc.Plugin
import lorek.tachiyomi.rpc.RemoteException
import lorek.tachiyomi.rpc.Services
import lorek.tachiyomi.webview.WebViews
import suwayomi.tachidesk.server.serverConfig
import java.io.File

/**
 * TachiyomiPlugin serves one Tachiyomi extension per instance: a package of
 * a repository, an index on the web or a folder of APKs.
 */
object TachiyomiPlugin : Plugin {
    // Not before serve has set System.out aside for the protocol: the first logger writes to it.
    private val logger by lazy { KotlinLogging.logger {} }

    override val name = "Tachiyomi 擴充"

    override val settings =
        listOf(
            Field(
                key = "repo",
                label = "擴充庫",
                required = true,
                placeholder = "https://example.com/index.json",
                help = "擴充庫 index.json 的網址，或放擴充 APK 的資料夾。從網路下載的 APK 會檢查是否由擴充庫的金鑰簽署。",
                suggest = true,
            ),
            Field(
                key = "package",
                label = "擴充",
                required = true,
                placeholder = "eu.kanade.tachiyomi.extension.…",
                help = "擴充的套件名稱；輸入名稱或語言可從擴充庫中搜尋。",
                suggest = true,
            ),
        )

    override val features = listOf("suggest", "fields")

    override suspend fun suggest(
        key: String,
        query: String,
        settings: Map<String, String>,
    ): List<Option> {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return when (key) {
            "repo" -> {
                Repos
                    .known()
                    .filter { r -> words.all { w -> w in r.location.lowercase() || w in r.name.lowercase() } }
                    .map { Option(it.location, it.name, "${it.entries.size} 個擴充") }
            }

            "package" -> {
                Repos
                    .get(settings["repo"].orEmpty())
                    .entries
                    .filter { e -> words.all { w -> w in e.name.lowercase() || w in e.pkg.lowercase() || e.langs.any { it.lowercase() == w } } }
                    .sortedBy { it.name.lowercase() }
                    .take(50)
                    .map { e ->
                        val detail = listOfNotNull(e.langs.joinToString(", ").ifEmpty { null }, "v${e.version}", "NSFW".takeIf { e.nsfw })
                        Option(e.pkg, e.name, detail.joinToString("・"))
                    }
            }

            else -> {
                emptyList()
            }
        }
    }

    override suspend fun fields(settings: Map<String, String>): List<Field> {
        val ext = resolve(settings)
        return Prefs.fields(ext.newSources()) + listOfNotNull(CHROMIUM.takeIf { ext.usesWebView && WebViews.hasChromium })
    }

    /** CHROMIUM is a field of the extensions that use a WebView. */
    private val CHROMIUM =
        Field(
            key = "webview.chromium",
            label = "WebView 使用 Chromium",
            type = "bool",
            default = "true",
            help = "這個擴充會用瀏覽器讀取網站。Chromium 相容性較好，但執行時約多用 400 MB 記憶體；關閉後改用內建的 HtmlUnit。",
        )

    // The instance using each package: two would share its preferences.
    private val holders = mutableMapOf<String, String>() // package → instance

    override suspend fun open(
        instance: String,
        settings: Map<String, String>,
        services: Services,
    ): Instance {
        // A test only lists the catalogs: it leaves the source in use alone.
        val test = instance.startsWith("\$test-")
        val pkg = settings["package"].orEmpty().trim()
        if (!test) {
            synchronized(holders) {
                val holder = holders[pkg]
                if (holder != null && holder != instance) throw InvalidException("擴充 $pkg 已經用在另一個來源了")
            }
        }
        val ext = resolve(settings)
        useFlareSolverr(services.flaresolverr)
        if (!test) {
            Prefs.apply(ext.newSources(), settings)
            val use = settings[CHROMIUM.key] != "false"
            WebViews.useChromium(ext.jar, use)
            if (ext.usesWebView) {
                val browser =
                    when {
                        !WebViews.hasChromium -> "HtmlUnit, as there is no Chromium"
                        !use -> "HtmlUnit, as Chromium is turned off in its settings"
                        else -> "Chromium"
                    }
                logger.info { "${ext.name}: WebView uses $browser" }
            }
        }
        // Sources made after the preferences are written read them anew.
        val sources = ext.newSources()
        if (sources.isEmpty()) throw InvalidException("擴充 ${ext.name} 沒有可用的來源")
        if (!test) synchronized(holders) { holders[pkg] = instance }
        return Extensions(sources, ext.nsfw) {
            if (!test) synchronized(holders) { holders.remove(pkg, instance) }
        }
    }

    /**
     * resolve finds the extension the settings name, downloading it when
     * needed. When the repository is out of reach or no longer lists it,
     * the APK downloaded from it before is used.
     */
    private suspend fun resolve(settings: Map<String, String>): Extension {
        val location = settings["repo"].orEmpty().trim()
        val pkg = settings["package"].orEmpty().trim()
        if (pkg.isEmpty()) throw InvalidException("請選擇擴充")
        val apk: File =
            try {
                val repo = Repos.get(location)
                val entry = repo.entries.find { it.pkg == pkg }
                when {
                    entry != null -> Repos.apk(repo, entry)
                    repo.isFolder -> throw InvalidException("擴充庫裡沒有 $pkg")
                    else -> Repos.cachedApk(location, pkg) ?: throw InvalidException("擴充庫裡沒有 $pkg")
                }
            } catch (e: RemoteException) {
                Repos.cachedApk(location, pkg) ?: throw e
            }
        val ext =
            try {
                ExtensionLoader.load(apk)
            } catch (e: Exception) {
                throw InvalidException("無法載入擴充：${e.message}")
            }
        if (ext.pkgName != pkg) throw InvalidException("APK 的套件是 ${ext.pkgName}，不是 $pkg")
        return ext
    }

    /** useFlareSolverr sets the FlareSolverr of every source: Lorek's, as all instances share it. */
    private fun useFlareSolverr(url: String?) {
        val u = url.orEmpty().trim()
        serverConfig.flareSolverrEnabled.value = u.isNotEmpty()
        serverConfig.flareSolverrUrl.value = u.removeSuffix("/").removeSuffix("/v1")
    }
}
