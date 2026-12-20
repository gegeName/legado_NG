
package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable

@Suppress("UNUSED", "PropertyName")
interface SManga : Serializable {

    var url: String

    var title: String

    var altTitles: List<String>
        get() = emptyList()
        set(_) {}

    var thumbnail_url: String?

    var banner: String?
        get() = null
        set(_) {}

    var artist: String?

    var author: String?

    var status: Int

    var language: String?
        get() = null
        set(_) {}

    var originalLanguage: String?
        get() = null
        set(_) {}

    var contentRating: ContentRating?
        get() = null
        set(_) {}

    var rating: Rating?
        get() = null
        set(_) {}

    var description: String?

    var genre: String?

    var genres: List<String>
        get() = genre.orEmpty().split(", ").filter(String::isNotBlank)
        set(value) { genre = value.joinToString(", ") }

    var externalLinks: List<ExternalLink>
        get() = emptyList()
        set(_) {}

    var extraInfo: List<ExtraInfo>
        get() = emptyList()
        set(_) {}

    var trackers: Map<Tracker, String>
        get() = emptyMap()
        set(_) {}

    var stats: Stats
        get() = Stats()
        set(_) {}

    var readingMode: ReadingMode?
        get() = null
        set(_) {}

    var update_strategy: UpdateStrategy

    var memo: JsonObject

    var initialized: Boolean

    class Rating(val score: Int, val votes: Int? = null)
    class ExternalLink(val label: String, val url: String, val language: String? = null)
    class ExtraInfo(val label: String, val value: String)
    enum class Tracker { AniList, Bangumi, Comick, Hikka, Kitsu, MangaBaka, MangaUpdates, MyAnimeList, Shikimori, AnimePlanet, NovelUpdates }
    data class Stats(val views: Long? = null, val likes: Long? = null, val followers: Long? = null)
    enum class ContentRating { Everyone, Teen, Mature, Adults }
    enum class ReadingMode { RightToLeft, LeftToRight, LongStrip }

    fun copy(): SManga = create().also {
        it.url = url
        it.title = title
        it.altTitles = altTitles
        it.thumbnail_url = thumbnail_url
        it.banner = banner
        it.artist = artist
        it.author = author
        it.status = status
        it.language = language
        it.originalLanguage = originalLanguage
        it.contentRating = contentRating
        it.rating = rating
        it.description = description
        it.genre = genre
        it.genres = genres
        it.externalLinks = externalLinks
        it.extraInfo = extraInfo
        it.trackers = trackers
        it.stats = stats
        it.readingMode = readingMode
        it.update_strategy = update_strategy
        it.memo = memo
        it.initialized = initialized
    }

    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6

        fun create(): SManga = SMangaImpl()
    }
}
