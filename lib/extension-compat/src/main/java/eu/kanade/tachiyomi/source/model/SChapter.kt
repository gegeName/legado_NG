
package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable
import kotlin.time.Instant

@Suppress("UNUSED", "PropertyName")
interface SChapter : Serializable {

    var url: String

    var name: String

    var volume: String?
        get() = null
        set(_) {}

    var chapter_number: Float

    var number: String?
        get() = chapter_number.takeIf { it >= 0 }?.toString()
        set(value) { chapter_number = value?.toFloatOrNull() ?: -1f }

    var scanlator: String?

    var scanlators: List<String>
        get() = listOfNotNull(scanlator)
        set(value) { scanlator = value.joinToString().ifBlank { null } }

    var date_upload: Long

    var thumbnail: Thumbnail?
        get() = null
        set(_) {}

    var language: String?
        get() = null
        set(_) {}

    var contentAccess: ContentAccess
        get() = ContentAccess.Open
        set(_) {}

    var note: String?
        get() = null
        set(_) {}

    var stats: Stats
        get() = Stats()
        set(_) {}

    var hasMusic: Boolean
        get() = false
        set(_) {}

    var memo: JsonObject

    class Thumbnail(val url: String, val aspectRatio: Double = 1.0)
    data class Stats(val views: Long? = null, val likes: Long? = null)
    sealed interface ContentAccess {
        data object Open : ContentAccess
        data object Unlocked : ContentAccess
        data object Locked : ContentAccess
        data class Scheduled(val unlockAt: Instant) : ContentAccess
    }

    @Suppress("DEPRECATION")
    fun copyFrom(other: SChapter) {
        name = other.name
        url = other.url
        date_upload = other.date_upload
        volume = other.volume
        chapter_number = other.chapter_number
        number = other.number
        scanlator = other.scanlator
        scanlators = other.scanlators
        language = other.language
        contentAccess = other.contentAccess
        note = other.note
        stats = other.stats
        hasMusic = other.hasMusic
        memo = other.memo
        thumbnail = other.thumbnail
    }

    companion object {
        fun create(): SChapter = SChapterImpl()
    }
}
