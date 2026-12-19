package lorek.tachiyomi

import lorek.tachiyomi.rpc.Blob
import lorek.tachiyomi.rpc.BrowseParams
import lorek.tachiyomi.rpc.BrowseResult
import lorek.tachiyomi.rpc.CatalogsResult
import lorek.tachiyomi.rpc.Field
import lorek.tachiyomi.rpc.Instance
import lorek.tachiyomi.rpc.InvalidException
import lorek.tachiyomi.rpc.NotFoundException
import lorek.tachiyomi.rpc.Page
import lorek.tachiyomi.rpc.Plugin
import lorek.tachiyomi.rpc.SeriesDetail
import lorek.tachiyomi.rpc.Services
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
                help = "放 Tachiyomi 擴充 APK 的資料夾",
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
        return Extensions(dir)
    }
}

/** Extensions is an instance: the extensions in dir. */
class Extensions(
    val dir: File,
) : Instance {
    override suspend fun catalogs() = CatalogsResult(emptyList(), emptyList())

    override suspend fun browse(p: BrowseParams) = BrowseResult(emptyList(), false)

    override suspend fun series(id: String): SeriesDetail = throw NotFoundException()

    override suspend fun pages(
        series: String,
        book: String,
        unit: String,
    ): List<Page> = throw NotFoundException()

    override suspend fun cover(series: String): Blob = throw NotFoundException()

    override suspend fun page(
        series: String,
        book: String,
        unit: String,
        index: Int,
    ): Blob = throw NotFoundException()
}
