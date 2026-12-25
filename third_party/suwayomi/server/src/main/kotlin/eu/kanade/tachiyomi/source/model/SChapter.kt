@file:Suppress("ktlint:standard:property-naming")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable
import kotlin.time.Instant

interface SChapter : Serializable {
    var url: String

    var name: String

    var chapter_number: Float

    /** @since tachiyomix 1.7 */
    var volume: String?

    /** The chapter number as text, such as "1.5" or "1a"; also sets chapter_number when it is a number. @since tachiyomix 1.7 */
    var number: String?

    var scanlator: String?

    /** The groups that made the chapter; scanlator split when not given. @since tachiyomix 1.7 */
    var scanlators: List<String>

    /** @since tachiyomix 1.7 */
    var thumbnail: Thumbnail?

    /** @since tachiyomix 1.7 */
    var hasMusic: Boolean

    var date_upload: Long

    /** @since tachiyomix 1.7 */
    var language: String?

    /** @since tachiyomix 1.7 */
    var contentAccess: ContentAccess

    /** @since tachiyomix 1.7 */
    var note: String?

    /** @since tachiyomix 1.7 */
    var stats: Stats

    /**
     * Extra metadata associated with the chapter.
     *
     * The JSON object is not visible to users and intended for internal or source-specific
     * purposes. Apps may define their own namespaced keys (e.g., `"mihon.*"`) for sources to populate.
     *
     * This allows apps to attach and ask for custom information without affecting the visible
     * chapter data.
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject

    fun copyFrom(other: SChapter) {
        name = other.name
        url = other.url
        date_upload = other.date_upload
        chapter_number = other.chapter_number
        scanlator = other.scanlator
    }

    class Thumbnail(
        val url: String,
        val aspectRatio: Double = 1.0,
    ) : Serializable

    data class Stats(
        val views: Long? = null,
        val likes: Long? = null,
    ) : Serializable

    sealed interface ContentAccess : Serializable {
        data object Open : ContentAccess

        data object Unlocked : ContentAccess

        data object Locked : ContentAccess

        data class Scheduled(
            val unlockAt: Instant,
        ) : ContentAccess
    }

    companion object {
        fun create(): SChapter = SChapterImpl()
    }
}
