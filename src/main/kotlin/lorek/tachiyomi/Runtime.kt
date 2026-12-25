package lorek.tachiyomi

import android.os.Looper
import ca.gosyer.appdirs.AppDirs
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.createAppModule
import lorek.tachiyomi.webview.WebViews
import org.koin.core.context.startKoin
import org.koin.dsl.module
import suwayomi.tachidesk.server.ApplicationDirs
import xyz.nulldev.androidcompat.AndroidCompat
import xyz.nulldev.androidcompat.AndroidCompatInitializer
import xyz.nulldev.androidcompat.androidCompatModule
import xyz.nulldev.ts.config.CONFIG_PREFIX
import xyz.nulldev.ts.config.configManagerModule
import java.io.File

/**
 * Runtime is the emulated Android app that extensions run in: the
 * compatibility layer and the Tachiyomi runtime of third_party/suwayomi,
 * started once per process, on first use.
 */
object Runtime {
    /** dataDir keeps the converted extensions, their preferences and cookies. */
    @Volatile
    var dataDir: File = defaultDataDir()

    /** chromium is the program that WebViews can run on; without one they run on HtmlUnit. */
    @Volatile
    var chromium: File? = null

    private val started by lazy { start() }

    /** start makes sure the runtime is running. */
    fun ensureStarted() = started

    private fun start() {
        val root = dataDir.absoluteFile
        root.mkdirs()
        System.setProperty("$CONFIG_PREFIX.server.rootDir", root.path)

        // The main thread of Android, which some extensions post to.
        Thread(
            {
                Looper.prepareMainLooper()
                Looper.loop()
            },
            "android-main",
        ).apply { isDaemon = true }.start()

        val dirs = ApplicationDirs(root.path)
        File(dirs.extensionsRoot).mkdirs()

        val app = App()
        startKoin {
            modules(
                createAppModule(app),
                androidCompatModule(),
                configManagerModule(),
                module { single { dirs } },
            )
        }
        AndroidCompatInitializer().init()
        WebViews.start(chromium, File(root, "chromium"))
        AndroidCompat().startApp(app)
    }

    private fun defaultDataDir(): File {
        System.getenv("LOREK_TACHIYOMI_DATA")?.takeIf { it.isNotEmpty() }?.let { return File(it) }
        return File(AppDirs { appName = "lorek-tachiyomi-sources" }.getUserDataDir())
    }
}
