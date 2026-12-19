package lorek.tachiyomi

import com.android.apksig.ApkVerifier
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import lorek.tachiyomi.rpc.InvalidException
import lorek.tachiyomi.rpc.RemoteException
import lorek.tachiyomi.rpc.json
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** RepoEntry is an extension listed in a repository. */
class RepoEntry(
    val pkg: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val nsfw: Boolean,
    val langs: List<String>,
    /** Where to download the APK, for a repository on the web. */
    val apkUrl: String?,
    /** The APK, for a folder of APKs. */
    val apkFile: File?,
)

/** Repo is a repository of extensions: an index on the web, or a folder of APKs. */
class Repo(
    val location: String,
    val name: String,
    /** The SHA-256 of the certificate its APKs are signed with; null for a folder. */
    val signingKey: String?,
    val entries: List<RepoEntry>,
) {
    val isFolder get() = signingKey == null
}

/**
 * Repos reads repositories and fetches the APKs they list. An index is kept
 * for a while, and on disk for when the web is not reachable; an APK is
 * kept until a newer version replaces it.
 */
object Repos {
    private val logger = KotlinLogging.logger {}
    private val ttl = Duration.ofMinutes(30)

    private class Cached(
        val repo: Repo,
        val at: Long,
    )

    private val cache = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val http =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build()

    private val repoDir get() = File(Runtime.dataDir, "repos")

    /** apkDir holds the APKs downloaded from the repository at location. */
    private fun apkDir(location: String) = File(Runtime.dataDir, "apks/" + key(location))

    private fun key(location: String) = sha256(location.trim().toByteArray()).take(32)

    fun isWeb(location: String) = location.startsWith("https://") || location.startsWith("http://")

    /** get reads the repository at location, a URL of an index or a folder. */
    suspend fun get(location: String): Repo {
        val loc = location.trim()
        if (loc.isEmpty()) throw InvalidException("請設定擴充庫")
        cache[loc]?.let { if (System.currentTimeMillis() - it.at < ttl.toMillis()) return it.repo }
        return locks.getOrPut(loc) { Mutex() }.withLock {
            cache[loc]?.let { if (System.currentTimeMillis() - it.at < ttl.toMillis()) return@withLock it.repo }
            val repo = if (isWeb(loc)) web(loc) else folder(loc)
            cache[loc] = Cached(repo, System.currentTimeMillis())
            repo
        }
    }

    /** known are the web repositories read before, by location, with their names and sizes. */
    fun known(): List<Repo> =
        repoDir
            .listFiles { f -> f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { f -> runCatching { saved(f) }.getOrNull() }
            .sortedBy { it.name.lowercase() }

    /**
     * cachedApk is the APK of pkg downloaded before from the repository at
     * location, if any: for when it is out of reach or no longer lists pkg.
     */
    fun cachedApk(
        location: String,
        pkg: String,
    ): File? = apkDir(location).listFiles { f -> f.name.startsWith("$pkg-") && f.name.endsWith(".apk") }?.maxByOrNull { it.lastModified() }

    /** apk returns the APK of e, downloading and checking it when it is not here yet. */
    suspend fun apk(
        repo: Repo,
        e: RepoEntry,
    ): File {
        e.apkFile?.let { return it }
        val url = e.apkUrl ?: throw InvalidException("擴充庫沒有 ${e.pkg} 的 APK")
        val dir = apkDir(repo.location).apply { mkdirs() }
        val file = File(dir, "${e.pkg}-${e.versionCode}.apk")
        if (file.isFile) return file
        return locks.getOrPut(file.path) { Mutex() }.withLock {
            if (file.isFile) return@withLock file
            val tmp = File(dir, "${file.name}.tmp")
            try {
                download(url, tmp)
                verify(tmp, repo.signingKey!!)
                check(tmp.renameTo(file)) { "cannot write $file" }
            } finally {
                tmp.delete()
            }
            // Older versions are no longer needed.
            dir.listFiles { f -> f.name.startsWith("${e.pkg}-") && f.name.endsWith(".apk") && f != file }?.forEach { it.delete() }
            logger.info { "Downloaded ${e.pkg} ${e.version}" }
            file
        }
    }

    /** verify checks that apk is signed with the certificate of SHA-256 key. */
    private fun verify(
        apk: File,
        key: String,
    ) {
        val result = ApkVerifier.Builder(apk).build().verify()
        if (!result.isVerified) throw InvalidException("APK 的簽章無效：${result.errors.joinToString { it.toString() }}")
        val ok =
            result.signerCertificates.any { cert ->
                sha256(cert.encoded).equals(key, ignoreCase = true)
            }
        if (!ok) throw InvalidException("APK 不是擴充庫的簽章金鑰簽署的，已拒絕")
    }

    // ---- web ----

    private suspend fun web(url: String): Repo {
        val file = File(repoDir, key(url) + ".json")
        return try {
            val body = fetch(url)
            val index = json.parseToJsonElement(body)
            val signing = signingKeyOf(url, index)
            val repo = parse(url, index, signing)
            repoDir.mkdirs()
            val saved =
                buildJsonObject {
                    put("url", url)
                    signing?.let { put("signingKey", it) }
                    put("index", index)
                }
            File(file.path + ".tmp").apply { writeText(saved.toString()) }.renameTo(file)
            repo
        } catch (e: InvalidException) {
            throw e
        } catch (e: Exception) {
            if (!file.isFile) throw RemoteException("無法讀取擴充庫：${e.message ?: e}", e)
            logger.warn { "Using the saved index of $url: ${e.message}" }
            saved(file)
        }
    }

    private fun saved(f: File): Repo {
        val o = json.parseToJsonElement(f.readText()).jsonObject
        val url = o["url"]!!.jsonPrimitive.content
        return parse(url, o["index"]!!, o["signingKey"]?.jsonPrimitive?.contentOrNull)
    }

    private suspend fun fetch(url: String): String =
        withContext(Dispatchers.IO) {
            val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString())
            if (r.statusCode() == 404) throw InvalidException("找不到擴充庫：$url")
            if (r.statusCode() !in 200..299) throw RemoteException("擴充庫回應 HTTP ${r.statusCode()}")
            r.body()
        }

    private suspend fun download(
        url: String,
        to: File,
    ) = withContext(Dispatchers.IO) {
        val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(5)).GET().build(), HttpResponse.BodyHandlers.ofFile(to.toPath()))
        if (r.statusCode() !in 200..299) throw RemoteException("下載 APK 失敗：HTTP ${r.statusCode()}")
    }

    /**
     * signingKeyOf finds the signing key of a repository: in the index of
     * the current format, or in the repo.json beside an index of the older
     * one.
     */
    private suspend fun signingKeyOf(
        url: String,
        index: JsonElement,
    ): String? {
        if (index is JsonObject) return index.str("signingKey")
        val repoJson = url.substringBeforeLast('/') + "/repo.json"
        return runCatching {
            json
                .parseToJsonElement(fetch(repoJson))
                .jsonObject["meta"]
                ?.jsonObject
                ?.str("signingKeyFingerprint")
        }.getOrNull()
    }

    /**
     * parse reads an index: an object with extensionList.extensions, or an
     * array as index.min.json of the older format, whose APKs are in apk/
     * beside it.
     */
    private fun parse(
        url: String,
        index: JsonElement,
        signingKey: String?,
    ): Repo {
        if (signingKey.isNullOrEmpty()) throw InvalidException("擴充庫沒有簽章金鑰，無法確認 APK 的來源")
        val base = url.substringBeforeLast('/')
        return when (index) {
            is JsonObject -> {
                val list = index["extensionList"]?.jsonObject?.get("extensions")?.jsonArray ?: JsonArray(emptyList())
                Repo(
                    url,
                    index.str("name") ?: url,
                    signingKey,
                    list.map { it.jsonObject }.map { e ->
                        RepoEntry(
                            pkg = e.str("packageName").orEmpty(),
                            name = e.str("name").orEmpty(),
                            version = e.str("versionName").orEmpty(),
                            versionCode = e.str("versionCode")?.toLongOrNull() ?: 0,
                            nsfw = e.str("contentWarning").let { it != null && it != "CONTENT_WARNING_SAFE" },
                            langs = e["sources"]?.jsonArray?.mapNotNull { it.jsonObject.str("language") }?.distinct().orEmpty(),
                            apkUrl = e["resources"]?.jsonObject?.str("apkUrl"),
                            apkFile = null,
                        )
                    },
                )
            }

            is JsonArray -> {
                Repo(
                    url,
                    url,
                    signingKey,
                    index.map { it.jsonObject }.map { e ->
                        RepoEntry(
                            pkg = e.str("pkg").orEmpty(),
                            name = e.str("name").orEmpty().removePrefix("Tachiyomi: "),
                            version = e.str("version").orEmpty(),
                            versionCode = e.str("code")?.toLongOrNull() ?: 0,
                            nsfw = e.str("nsfw") == "1",
                            langs = e["sources"]?.jsonArray?.mapNotNull { it.jsonObject.str("lang") }?.distinct() ?: listOfNotNull(e.str("lang")),
                            apkUrl = e.str("apk")?.let { "$base/apk/$it" },
                            apkFile = null,
                        )
                    },
                )
            }

            else -> throw InvalidException("無法讀取擴充庫的格式")
        }.let { repo -> Repo(repo.location, repo.name, repo.signingKey, repo.entries.filter { it.pkg.isNotEmpty() }) }
    }

    // ---- folder ----

    private val folderInfo = ConcurrentHashMap<String, Pair<Long, RepoEntry>>() // by APK path: (modified, entry)

    private suspend fun folder(path: String): Repo {
        val dir = File(path)
        if (!dir.isDirectory) throw InvalidException("找不到擴充庫：$path（要填 index.json 的網址或放 APK 的資料夾）")
        Runtime.ensureStarted()
        val entries =
            withContext(Dispatchers.IO) {
                dir
                    .listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
                    .orEmpty()
                    .sortedBy { it.name }
                    .mapNotNull { apk ->
                        folderInfo[apk.path]?.takeIf { it.first == apk.lastModified() }?.second
                            ?: runCatching { describe(apk) }
                                .onFailure { logger.warn { "Skipping ${apk.name}: ${it.message}" } }
                                .getOrNull()
                                ?.also { folderInfo[apk.path] = apk.lastModified() to it }
                    }
            }
        return Repo(dir.path, dir.name, null, entries)
    }

    /** describe reads what a repository would say of an APK from its manifest. */
    private fun describe(apk: File): RepoEntry {
        val info = PackageTools.getPackageInfo(apk.toPath())
        val meta = info.applicationInfo.metaData
        val name =
            meta.getString(PackageTools.METADATA_NAME)
                ?: info.applicationInfo.nonLocalizedLabel?.toString()?.substringAfter("Tachiyomi: ")
                ?: info.packageName
        // eu.kanade.tachiyomi.extension.<lang>.<name>
        val lang = info.packageName.split('.').let { it.getOrNull(it.size - 2) }
        return RepoEntry(
            pkg = info.packageName,
            name = name,
            version = info.versionName,
            versionCode = info.versionCode.toLong(),
            nsfw = ExtensionLoader.nsfw(meta),
            langs = listOfNotNull(lang),
            apkUrl = null,
            apkFile = apk,
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
