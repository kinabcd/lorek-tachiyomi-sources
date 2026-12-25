package lorek.tachiyomi

import android.os.Bundle
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import suwayomi.tachidesk.manga.impl.util.PackageTools
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Extension is an extension APK made ready to run: converted, with what its manifest says. */
class Extension(
    val apk: File,
    val pkgName: String,
    val name: String,
    val version: String,
    val nsfw: Boolean,
    val jar: File,
    private val classes: List<String>,
) {
    /** usesWebView: some class of it makes a WebView, or is one. Many more only mention the type. */
    val usesWebView by lazy {
        var found = false
        val finder =
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(
                    version: Int,
                    access: Int,
                    name: String,
                    signature: String?,
                    superName: String?,
                    interfaces: Array<out String>?,
                ) {
                    if (superName == WEB_VIEW) found = true
                }

                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ) = object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitTypeInsn(
                        opcode: Int,
                        type: String,
                    ) {
                        if (opcode == Opcodes.NEW && type == WEB_VIEW) found = true
                    }
                }
            }
        ZipFile(jar).use { zip ->
            zip.entries().asSequence().filter { it.name.endsWith(".class") }.any { e ->
                val code = zip.getInputStream(e).use { it.readBytes() }
                ClassReader(code).accept(finder, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                found
            }
        }
    }

    /**
     * newSources makes the sources of the extension anew, so that they read
     * their preferences again.
     */
    suspend fun newSources(): List<CatalogueSource> =
        classes
            .flatMap { className ->
                when (val main = PackageTools.loadExtensionSources(jar.toPath(), className)) {
                    is SourceFactory -> main.createSources()
                    is Source -> listOf(main)
                    else -> error("$className is not a source")
                }
            }.filterIsInstance<CatalogueSource>()

    private companion object {
        const val WEB_VIEW = "android/webkit/WebView"
    }
}

/**
 * ExtensionLoader makes extension APKs ready to run. Each is converted once
 * to a jar in the data folder, named by the hash of the APK.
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

    /** load makes apk ready, or returns it already made. A failure is remembered until the APK changes. */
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
                throw IllegalStateException(why, e)
            }
        }
    }

    /** nsfw reads whether a manifest marks an extension as for adults. */
    fun nsfw(meta: Bundle): Boolean =
        listOf(PackageTools.METADATA_CONTENT_WARNING, PackageTools.METADATA_NSFW).any {
            (meta.getString(it)?.toIntOrNull() ?: runCatching { meta.getInt(it) }.getOrDefault(0)) > 0
        }

    private fun loadNew(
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
        val ext = Extension(apk, pkgName, name, info.versionName, nsfw(meta), jarOf(apk, hash), classes)
        logger.info { "Loaded ${apk.name}: $name ${info.versionName}" }
        return ext
    }

    /** jarOf converts apk to a jar, with its assets, unless it already is. */
    private fun jarOf(
        apk: File,
        hash: String,
    ): File {
        val dir = File(Runtime.dataDir, "extensions").apply { mkdirs() }
        val name = "$hash-${Dex2Jar.VERSION}"
        val jar = File(dir, "$name.jar")
        if (jar.isFile) return jar
        // Jars of older conversions are no longer used.
        dir.listFiles { f -> f.name.startsWith(hash) && f.name.endsWith(".jar") }?.forEach { it.delete() }
        val dex = File(dir, "$name.dex.jar")
        val tmp = File(dir, "$name.jar.tmp")
        try {
            Dex2Jar.convert(apk, dex)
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
