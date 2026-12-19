package lorek.tachiyomi

import lorek.tachiyomi.rpc.Field
import lorek.tachiyomi.rpc.Instance
import lorek.tachiyomi.rpc.InvalidException
import lorek.tachiyomi.rpc.Plugin
import lorek.tachiyomi.rpc.Services
import suwayomi.tachidesk.server.serverConfig
import java.io.File

/** TachiyomiPlugin serves the Tachiyomi extensions (APK files) of a folder. */
object TachiyomiPlugin : Plugin {
    override val name = "Tachiyomi 擴充"

    override val settings =
        listOf(
            Field(
                key = "extensions",
                label = "擴充資料夾",
                required = true,
                placeholder = "/srv/lorek/tachiyomi",
                help = "放 Tachiyomi 擴充 APK 的資料夾。新增或更新 APK 後，重新整理目錄就會載入。",
            ),
        )

    override suspend fun open(
        instance: String,
        settings: Map<String, String>,
        services: Services,
    ): Instance {
        val path = settings["extensions"].orEmpty()
        if (path.isEmpty()) throw InvalidException("請設定擴充資料夾")
        val dir = File(path)
        if (!dir.isDirectory) throw InvalidException("找不到擴充資料夾：$path")
        if (ExtensionLoader.apks(dir).isEmpty()) throw InvalidException("擴充資料夾裡沒有 APK：$path")
        useFlareSolverr(services.flaresolverr)
        return Extensions(dir)
    }

    /** useFlareSolverr sets the FlareSolverr of every source: Lorek's, as all instances share it. */
    private fun useFlareSolverr(url: String?) {
        val u = url.orEmpty().trim()
        serverConfig.flareSolverrEnabled.value = u.isNotEmpty()
        serverConfig.flareSolverrUrl.value = u.removeSuffix("/").removeSuffix("/v1")
    }
}
