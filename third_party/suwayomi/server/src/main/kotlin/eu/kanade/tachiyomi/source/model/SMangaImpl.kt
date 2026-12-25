@file:Suppress("ktlint:standard:property-naming")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY

class SMangaImpl : SManga {
    override lateinit var url: String

    override lateinit var title: String

    override var thumbnail_url: String? = null

    override var artist: String? = null

    override var author: String? = null

    override var status: Int = 0

    override var description: String? = null

    override var genre: String? = null

    private var givenGenres: List<String>? = null

    override var genres: List<String>
        get() =
            givenGenres ?: genre
                ?.split(",")
                ?.map { it.trim() }
                ?.filterNot { it.isBlank() }
                ?.distinct()
                .orEmpty()
        set(value) {
            givenGenres = value
        }

    override var banner: String? = null

    override var contentRating: SManga.ContentRating? = null

    override var trackers: Map<SManga.Tracker, String> = emptyMap()

    override var readingMode: SManga.ReadingMode? = null

    override var update_strategy: UpdateStrategy = UpdateStrategy.ALWAYS_UPDATE

    override var initialized: Boolean = false

    override var altTitles: List<String> = emptyList()

    override var language: String? = null

    override var originalLanguage: String? = null

    override var rating: SManga.Rating? = null

    override var externalLinks: List<SManga.ExternalLink> = emptyList()

    override var extraInfo: List<SManga.ExtraInfo> = emptyList()

    override var stats: SManga.Stats = SManga.Stats()

    override var memo: JsonObject = JsonObject.EMPTY
}
