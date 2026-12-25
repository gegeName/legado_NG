package io.legado.app.integration.listresult

import android.os.SystemClock
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.book.addType
import io.legado.app.help.source.getBookType
import io.legado.app.integration.source.NgExtensionSourceBridge
import io.legado.app.model.jsSource.isJsSource
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.info.copyForBookInfo
import io.legado.app.utils.GSON

internal fun SearchBook.toDirectVideoBook() = toBook().apply { addType(BookType.video, BookType.notShelf) }

internal object ListResultVideoDetails {
    private data class Entry(val source: String, val input: String, val book: Book, val expiresAt: Long)
    private val entries = LinkedHashMap<String, Entry>()

    private fun Book.input() = GSON.toJson(copy(latestChapterTime = 0, lastCheckTime = 0, durChapterTime = 0))

    suspend fun forCover(source: BookSource, result: SearchBook): Book {
        if (!ListResultVideo.enabled || result.tocUrl.isNotBlank() ||
            (result.type or source.getBookType()) and BookType.video == 0 || source.eventListener ||
            !source.loginUrl.isNullOrBlank() || !source.loginCheckJs.isNullOrBlank() ||
            source.isJsSource() || NgExtensionSourceBridge.handles(source)
        ) return WebBook.getBookInfoAwait(source, result.toBook(), canReName = false)

        val draft = result.toDirectVideoBook()
        val fingerprint = draft.input()
        val parsed = WebBook.getBookInfoAwait(source, draft, canReName = false)
        if (parsed.bookUrl == result.bookUrl && parsed.origin == result.origin && parsed.tocUrl.isNotBlank() &&
            (parsed.tocHtml?.length ?: 0) <= 256 * 1024
        ) {
            val snapshot = parsed.copyForBookInfo().apply { infoHtml = null }
            val entry = Entry(GSON.toJson(source), fingerprint, snapshot, SystemClock.elapsedRealtime() + 20_000L)
            synchronized(entries) {
                entries.remove(result.bookUrl)
                entries[result.bookUrl] = entry
                if (entries.size > 4) entries.remove(entries.keys.first())
            }
        }
        return parsed
    }

    fun take(book: Book, source: BookSource): Book? {
        val entry = synchronized(entries) { entries.remove(book.bookUrl) } ?: return null
        if (entry.expiresAt <= SystemClock.elapsedRealtime() || entry.source != GSON.toJson(source) ||
            entry.input != book.input()
        ) return null
        return entry.book.apply {
            latestChapterTime = book.latestChapterTime
            lastCheckTime = book.lastCheckTime
            durChapterTime = book.durChapterTime
        }
    }
}
