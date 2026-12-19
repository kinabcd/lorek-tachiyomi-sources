package lorek.tachiyomi

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lorek.tachiyomi.rpc.Blob
import lorek.tachiyomi.rpc.Book
import lorek.tachiyomi.rpc.BrowseMode
import lorek.tachiyomi.rpc.BrowseParams
import lorek.tachiyomi.rpc.BrowseResult
import lorek.tachiyomi.rpc.Catalog
import lorek.tachiyomi.rpc.CatalogsResult
import lorek.tachiyomi.rpc.Chapter
import lorek.tachiyomi.rpc.Instance
import lorek.tachiyomi.rpc.InvalidException
import lorek.tachiyomi.rpc.Item
import lorek.tachiyomi.rpc.Kind
import lorek.tachiyomi.rpc.NotFoundException
import lorek.tachiyomi.rpc.Page
import lorek.tachiyomi.rpc.RemoteException
import lorek.tachiyomi.rpc.RpcException
import lorek.tachiyomi.rpc.SeriesDetail
import lorek.tachiyomi.rpc.Status
import kotlinx.serialization.json.JsonObject
import okhttp3.Response
import java.time.Instant
import java.util.Base64
import java.util.Collections
import eu.kanade.tachiyomi.source.model.Page as TPage

/**
 * Extensions is an instance: the sources of an extension, one per language
 * or site.
 *
 * IDs carry what the sources need, so nothing is stored: a series is
 * "<source id>~<its URL>", a chapter is its URL, both URLs in base64url.
 */
class Extensions(
    private val sources: List<CatalogueSource>,
    private val nsfw: Boolean,
    private val onClose: () -> Unit = {},
) : Instance {
    private val byID = sources.associateBy { it.id.toString() }

    // What a source gave about a series that its ID does not carry: for
    // cover, and for series when the details lack the title.
    private val thumbnails = Collections.synchronizedMap(lru<String, String>(4096))
    private val titles = Collections.synchronizedMap(lru<String, String>(4096))
    private val chapterNames = Collections.synchronizedMap(lru<String, String>(16384))

    // The memos (extensions-lib 1.6) a source keeps on series and chapters,
    // given back to it with them; only for as long as the process runs.
    private val memos = Collections.synchronizedMap(lru<String, JsonObject>(4096))

    // Page lists of the chapters read lately, for page.
    private val pageLists = Collections.synchronizedMap(lru<String, List<TPage>>(64))

    override suspend fun catalogs(): CatalogsResult {
        val names = sources.groupingBy { it.name }.eachCount()
        val catalogs =
            sources.map { s ->
                Catalog(
                    id = s.id.toString(),
                    name = if (names.getValue(s.name) > 1) "${s.name} (${s.lang})" else s.name,
                    lang = s.lang,
                    nsfw = nsfw,
                    latest = s.supportsLatest,
                )
            }
        return CatalogsResult(catalogs, emptyList())
    }

    override suspend fun browse(p: BrowseParams): BrowseResult {
        if (p.mode == BrowseMode.LIBRARY) return BrowseResult(emptyList(), false)
        val s = source(p.catalog)
        val page = p.page.coerceAtLeast(1)
        val result =
            remote {
                when (p.mode) {
                    BrowseMode.POPULAR -> s.getPopularManga(page)
                    BrowseMode.LATEST -> if (s.supportsLatest) s.getLatestUpdates(page) else throw InvalidException("這個來源沒有最近更新")
                    else -> s.getSearchManga(page, p.query, s.getFilterList())
                }
            }
        val items =
            result.mangas.map { m ->
                val id = seriesID(s, m.url)
                m.thumbnail_url?.takeIf { it.isNotEmpty() }?.let { thumbnails[id] = it }
                val title = titleOf(m) ?: m.url
                titles[id] = title
                keepMemo(id, m.memo)
                Item(id, Kind.COMIC, title, authors(m), tags(m), status(m))
            }
        return BrowseResult(items, result.hasNextPage)
    }

    override suspend fun series(id: String): SeriesDetail {
        val (s, url) = locate(id)
        val manga = manga(id, url)
        val (m, chapters) =
            remote {
                val update = s.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
                update.manga() to update.chapters()
            }
        keepMemo(id, m.memo)
        chapters.forEach {
            val key = "$id/${encode(it.url)}"
            keepMemo(key, it.memo)
            chapterNames[key] = it.name
        }
        m.thumbnail_url?.takeIf { it.isNotEmpty() }?.let { thumbnails[id] = it }
        // Sources list chapters from the newest; Lorek reads from the oldest.
        val units = chapters.asReversed().map(::chapter)
        return SeriesDetail(
            id = id,
            type = Kind.COMIC,
            name = titleOf(m) ?: titles[id] ?: url,
            authors = authors(m),
            tags = tags(m),
            status = status(m),
            summary = m.description.orEmpty(),
            url = (s as? HttpSource)?.let { runCatching { it.getMangaUrl(manga) }.getOrNull() },
            books = listOf(Book("-", "-", units.distinctBy { it.id })),
        )
    }

    override suspend fun pages(
        series: String,
        book: String,
        unit: String,
    ): List<Page> = pageList(series, unit, fresh = true).indices.map { Page("%03d".format(it + 1)) }

    override suspend fun cover(series: String): Blob {
        val (s, url) = locate(series)
        val thumb =
            thumbnails[series] ?: run {
                val manga = manga(series, url)
                remote { s.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga() }
                    .thumbnail_url
                    ?.takeIf { it.isNotEmpty() }
                    ?.also { thumbnails[series] = it }
            } ?: throw NotFoundException("這部作品沒有封面")
        val h = s as? HttpSource ?: throw NotFoundException("這部作品沒有封面")
        return remote { blob(h.client.newCall(GET(thumb, h.headers)).execute()) }
    }

    override suspend fun page(
        series: String,
        book: String,
        unit: String,
        index: Int,
    ): Blob {
        val (s, _) = locate(series)
        val h = s as? HttpSource ?: throw NotFoundException()
        val pages = pageList(series, unit, fresh = false)
        val page = pages.getOrNull(index) ?: throw NotFoundException("沒有第 ${index + 1} 頁")
        return remote {
            if (page.imageUrl.isNullOrEmpty()) page.imageUrl = h.getImageUrl(page)
            blob(h.getImage(page))
        }
    }

    private suspend fun pageList(
        series: String,
        unit: String,
        fresh: Boolean,
    ): List<TPage> {
        val key = "$series/$unit"
        if (!fresh) pageLists[key]?.let { return it }
        val (s, _) = locate(series)
        val chapter =
            SChapter.create().apply {
                url = decode(unit)
                name = chapterNames[key].orEmpty()
                memos[key]?.let { memo = it }
            }
        val pages = remote { s.getPageList(chapter) }
        pageLists[key] = pages
        return pages
    }

    private fun chapter(c: SChapter) =
        Chapter(
            id = encode(c.url),
            title = c.name,
            number = c.chapter_number.takeIf { it >= 0 }?.toDouble(),
            group = c.scanlators.joinToString(", ").ifEmpty { null },
            uploaded = c.date_upload.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() },
        )

    override fun close() = onClose()

    private fun source(id: String): CatalogueSource = byID[id] ?: throw NotFoundException("找不到來源 $id，擴充可能已更換")

    private suspend fun locate(id: String): Pair<CatalogueSource, String> {
        val sid = id.substringBefore('~', "")
        if (sid.isEmpty()) throw NotFoundException("不是這個來源的作品：$id")
        return source(sid) to decode(id.substringAfter('~'))
    }

    private fun seriesID(
        s: CatalogueSource,
        url: String,
    ) = "${s.id}~${encode(url)}"

    /** manga is the series of id, as a source takes it. */
    private fun manga(
        id: String,
        url: String,
    ) = SManga.create().apply {
        this.url = url
        title = titles[id].orEmpty()
        memos[id]?.let { memo = it }
    }

    private fun keepMemo(
        key: String,
        memo: JsonObject,
    ) {
        if (memo.isEmpty()) memos.remove(key) else memos[key] = memo
    }

    /** titleOf is the title of m, if the source set one. */
    private fun titleOf(m: SManga): String? = runCatching { m.title }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun authors(m: SManga) =
        listOfNotNull(m.author, m.artist)
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun tags(m: SManga) = m.genres.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun status(m: SManga) =
        when (m.status) {
            SManga.COMPLETED, SManga.PUBLISHING_FINISHED -> Status.COMPLETED
            else -> Status.ONGOING
        }

    private fun blob(r: Response): Blob =
        r.use {
            if (!it.isSuccessful) throw RemoteException("HTTP ${it.code}")
            Blob(data = Base64.getEncoder().encodeToString(it.body.bytes()), type = it.header("Content-Type"))
        }

    companion object {
        fun encode(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

        fun decode(s: String): String =
            try {
                String(Base64.getUrlDecoder().decode(s))
            } catch (e: IllegalArgumentException) {
                throw NotFoundException("不是這個來源的 ID：$s")
            }

        private fun <K, V> lru(max: Int) =
            object : LinkedHashMap<K, V>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>) = size > max
            }
    }
}

/**
 * remote runs a call into an extension, off the request's thread, as the
 * extension may block; its failures are the site's.
 */
private suspend fun <T> remote(block: suspend () -> T): T =
    try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RpcException) {
        throw e
    } catch (e: Exception) {
        throw RemoteException(e.message ?: e.toString(), e)
    }
