package lorek.tachiyomi

import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Extension is a loaded extension APK and its sources. */
class Extension(
    val apk: File,
    val pkgName: String,
    val name: String,
    val version: String,
    val nsfw: Boolean,
    val sources: List<CatalogueSource>,
)

/**
 * ExtensionLoader loads extension APKs. Each is converted once to a jar in
 * the data folder, named by the hash of the APK, and loaded once per process.
 */
object ExtensionLoader {
    private val logger = KotlinLogging.logger {}

    /** The versions of extensions-lib this runtime serves, as Suwayomi does. */
    private const val LIB_VERSION_MIN = PackageTools.LIB_VERSION_MIN
    private const val LIB_VERSION_MAX = PackageTools.LIB_VERSION_MAX

    private class Stamp(
        val size: Long,
        val modified: Long,
        val hash: String,
    )

    private val stamps = ConcurrentHashMap<String, Stamp>() // by APK path
    private val loaded = ConcurrentHashMap<String, Extension>() // by APK hash
    private val failed = ConcurrentHashMap<String, String>() // by APK hash: why
    private val lock = Mutex()

    /** loadAll loads the APKs of dir, logging and skipping those that fail. */
    suspend fun loadAll(dir: File): List<Extension> =
        apks(dir).mapNotNull { apk ->
            try {
                load(apk)
            } catch (e: Exception) {
                null
            }
        }

    /** apks are the extension APKs of dir, by name. */
    fun apks(dir: File): List<File> = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }.orEmpty().sortedBy { it.name }

    /** load loads apk, or returns it already loaded. A failure is remembered until the APK changes. */
    suspend fun load(apk: File): Extension {
        Runtime.ensureStarted()
        val hash = hashOf(apk)
        loaded[hash]?.let { return it }
        failed[hash]?.let { throw IllegalStateException(it) }
        return lock.withLock {
            loaded[hash]?.let { return@withLock it }
            try {
                loadNew(apk, hash).also { loaded[hash] = it }
            } catch (e: Exception) {
                val why = "${apk.name}: ${e.message ?: e}"
                logger.warn(e) { "Failed to load extension $why" }
                failed[hash] = why
                throw e
            }
        }
    }

    private suspend fun loadNew(
        apk: File,
        hash: String,
    ): Extension {
        val info = PackageTools.getPackageInfo(apk.toPath())
        val meta = info.applicationInfo.metaData
        val pkgName = info.packageName

        val libVersion = info.versionName.substringBeforeLast('.').toDoubleOrNull() ?: 0.0
        require(libVersion in LIB_VERSION_MIN..LIB_VERSION_MAX) {
            "extensions-lib $libVersion is not supported (only $LIB_VERSION_MIN to $LIB_VERSION_MAX)"
        }
        val classes =
            requireNotNull(meta.getString(PackageTools.METADATA_SOURCE_CLASS)) { "not a Tachiyomi extension" }
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { if (it.startsWith('.')) pkgName + it else it }
        val name =
            meta.getString(PackageTools.METADATA_NAME)
                ?: info.applicationInfo.nonLocalizedLabel?.toString()?.substringAfter("Tachiyomi: ")
                ?: pkgName
        val nsfw =
            listOf(PackageTools.METADATA_CONTENT_WARNING, PackageTools.METADATA_NSFW).any {
                (meta.getString(it)?.toIntOrNull() ?: meta.getInt(it)) > 0
            }

        val jar = jarOf(apk, hash)
        val sources =
            classes.flatMap { className ->
                when (val main = PackageTools.loadExtensionSources(jar.toPath(), className)) {
                    is SourceFactory -> main.createSources()
                    is Source -> listOf(main)
                    else -> error("$className is not a source")
                }
            }
        logger.info { "Loaded ${apk.name}: $name ${info.versionName}, ${sources.size} sources" }
        return Extension(apk, pkgName, name, info.versionName, nsfw, sources.filterIsInstance<CatalogueSource>())
    }

    /** jarOf converts apk to a jar, with its assets, unless it already is. */
    private fun jarOf(
        apk: File,
        hash: String,
    ): File {
        val dir = File(Runtime.dataDir, "extensions").apply { mkdirs() }
        val jar = File(dir, "$hash.jar")
        if (jar.isFile) return jar
        val dex = File(dir, "$hash.dex.jar")
        val tmp = File(dir, "$hash.jar.tmp")
        try {
            PackageTools.dex2jar(apk.toPath(), dex.toPath())
            check(dex.isFile) { "dex2jar failed" }
            // Extensions read their assets as resources of their class loader.
            ZipOutputStream(tmp.outputStream()).use { out ->
                ZipInputStream(dex.inputStream()).use { input ->
                    generateSequence { input.nextEntry }.forEach { e ->
                        if (!e.name.startsWith("META-INF/")) {
                            out.putNextEntry(ZipEntry(e.name))
                            input.copyTo(out)
                        }
                    }
                }
                ZipFile(apk).use { zip ->
                    zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("assets/") }.forEach { e ->
                        out.putNextEntry(ZipEntry(e.name))
                        zip.getInputStream(e).use { it.copyTo(out) }
                    }
                }
            }
            check(tmp.renameTo(jar)) { "cannot write $jar" }
        } finally {
            dex.delete()
            tmp.delete()
        }
        return jar
    }

    private fun hashOf(apk: File): String {
        val size = apk.length()
        val modified = apk.lastModified()
        stamps[apk.path]?.let { if (it.size == size && it.modified == modified) return it.hash }
        val md = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        stamps[apk.path] = Stamp(size, modified, hash)
        return hash
    }
}
