package lorek.tachiyomi.rpc

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Plugin describes a source plugin: its name, settings, and how to open an instance. */
interface Plugin {
    val name: String
    val settings: List<Field>

    /**
     * open starts an instance with its settings, throwing InvalidException
     * when they are wrong. The instance replaces an open one of that name,
     * which is then closed.
     */
    suspend fun open(instance: String, settings: Map<String, String>, services: Services): Instance
}

/** Instance is an open source. Methods a source lacks throw NotFoundException or WrongKindException. */
interface Instance : AutoCloseable {
    suspend fun catalogs(): CatalogsResult

    suspend fun browse(p: BrowseParams): BrowseResult

    suspend fun series(id: String): SeriesDetail

    suspend fun refresh(id: String) {}

    suspend fun article(series: String, book: String, unit: String): String = throw WrongKindException()

    suspend fun pages(series: String, book: String, unit: String): List<Page>

    suspend fun cover(series: String): Blob

    suspend fun page(series: String, book: String, unit: String, index: Int): Blob

    suspend fun asset(series: String, book: String, unit: String, path: String): Blob = throw NotFoundException()

    override fun close() {}
}

/** Background marks a request as background work, such as a download or an automatic update. */
object Background : CoroutineContext.Element, CoroutineContext.Key<Background> {
    override val key: CoroutineContext.Key<*> get() = this
}

/** isBackground reports whether the current request is background work, which may be served more slowly. */
suspend fun isBackground(): Boolean = coroutineContext[Background] != null
