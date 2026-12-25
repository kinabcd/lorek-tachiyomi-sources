@file:Suppress("ktlint:standard:property-naming")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable

interface SManga : Serializable {
    var url: String

    var title: String

    /** @since tachiyomix 1.7 */
    var altTitles: List<String>

    var thumbnail_url: String?

    /** A wide image for headers. @since tachiyomix 1.7 */
    var banner: String?

    var artist: String?

    var author: String?

    var status: Int

    /** @since tachiyomix 1.7 */
    var language: String?

    /** @since tachiyomix 1.7 */
    var originalLanguage: String?

    /** @since tachiyomix 1.7 */
    var rating: Rating?

    /** Age-based content rating; null if unknown. @since tachiyomix 1.7 */
    var contentRating: ContentRating?

    var description: String?

    var genre: String?

    /** Genres of the manga; genre split when not given. @since tachiyomix 1.7 */
    var genres: List<String>

    /** Ids of the manga on trackers. @since tachiyomix 1.7 */
    var trackers: Map<Tracker, String>

    /** Preferred reading mode, if the source knows it. @since tachiyomix 1.7 */
    var readingMode: ReadingMode?

    var update_strategy: UpdateStrategy

    var initialized: Boolean

    /** @since tachiyomix 1.7 */
    var externalLinks: List<ExternalLink>

    /** @since tachiyomix 1.7 */
    var extraInfo: List<ExtraInfo>

    /** @since tachiyomix 1.7 */
    var stats: Stats

    /**
     * Extra metadata associated with the manga.
     *
     * The JSON object is not visible to users and intended for internal or source-specific
     * purposes. Apps may define their own namespaced keys (e.g., `"mihon.*"`) for sources to populate.
     *
     * This allows apps to attach and ask for custom information without affecting the visible
     * manga data.
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject

    fun copy() =
        create().also {
            it.url = url
            it.title = title
            it.artist = artist
            it.author = author
            it.description = description
            it.genre = genre
            it.genres = genres
            it.banner = banner
            it.contentRating = contentRating
            it.trackers = trackers
            it.readingMode = readingMode
            it.status = status
            it.thumbnail_url = thumbnail_url
            it.update_strategy = update_strategy
            it.initialized = initialized
            it.altTitles = altTitles
            it.language = language
            it.originalLanguage = originalLanguage
            it.rating = rating
            it.externalLinks = externalLinks
            it.extraInfo = extraInfo
            it.stats = stats
        }

    enum class Tracker {
        AniList,
        Bangumi,
        Comick,
        Hikka,
        Kitsu,
        MangaBaka,
        MangaUpdates,
        MyAnimeList,
        Shikimori,
        AnimePlanet,
        NovelUpdates,
    }

    enum class ContentRating { Everyone, Teen, Mature, Adults }

    enum class ReadingMode { RightToLeft, LeftToRight, LongStrip }

    class Rating(
        val score: Int,
        val votes: Int? = null,
    ) : Serializable

    class ExternalLink(
        val label: String,
        val url: String,
        val language: String? = null,
    ) : Serializable

    class ExtraInfo(
        val label: String,
        val value: String,
    ) : Serializable

    data class Stats(
        val views: Long? = null,
        val likes: Long? = null,
        val followers: Long? = null,
    ) : Serializable

    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6
        const val DROPPED = 7
        const val UPCOMING = 8

        fun create(): SManga = SMangaImpl()
    }
}
