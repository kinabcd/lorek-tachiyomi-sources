package eu.kanade.tachiyomi.source.model

/**
 * SMangaUpdate is what getMangaUpdate gives: the manga and its chapters,
 * fetched when asked for (tachiyomix 1.7).
 */
@Suppress("UNUSED")
class SMangaUpdate(
    val manga: suspend () -> SManga,
    val chapters: suspend () -> List<SChapter>,
    val related: (suspend () -> List<SManga>)? = null,
) {
    constructor(
        manga: SManga,
        chapters: List<SChapter>,
        related: List<SManga>? = null,
    ) : this({ manga }, { chapters }, related?.let { list -> suspend { list } })

    constructor(
        manga: SManga,
        chapters: suspend () -> List<SChapter>,
        related: (suspend () -> List<SManga>)? = null,
    ) : this({ manga }, chapters, related)

    constructor(manga: SManga, chapters: List<SChapter>) : this({ manga }, { chapters })
}
