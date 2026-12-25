package io.legado.app.integration.listresult

import android.os.SystemClock
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.book.addType
import io.legado.app.help.book.isWebFile
import io.legado.app.help.source.getBookType
import io.legado.app.integration.source.NgExtensionSourceBridge
import io.legado.app.model.jsSource.isJsSource
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.info.copyForBookInfo
import io.legado.app.utils.GSON
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.LocalDate

internal fun SearchBook.toDirectVideoBook() = toBook().apply { addType(BookType.video, BookType.notShelf) }

internal object ListResultVideoDetails {
    private val handoff = ListResultDetailHandoff(SystemClock::elapsedRealtime)

    suspend fun forCover(source: BookSource, result: SearchBook): Book {
        if (result.tocUrl.isNotBlank() || source.eventListener || !source.loginUrl.isNullOrBlank() ||
            !source.loginCheckJs.isNullOrBlank() || source.isJsSource() || NgExtensionSourceBridge.handles(source)
        ) return WebBook.getBookInfoAwait(source, result.toBook(), canReName = false)

        val direct = ListResultVideo.enabled && (result.type or source.getBookType()) and BookType.video != 0
        val draft = if (direct) result.toDirectVideoBook() else result.toBook()
        return handoff.capture(source, draft, canReName = !direct) {
            WebBook.getBookInfoAwait(source, draft, canReName = !direct)
        }
    }

    suspend fun take(book: Book, source: BookSource, canReName: Boolean = false): Book? =
        handoff.take(source, book, canReName)
}

internal class ListResultDetailHandoff(private val now: () -> Long) {
    private data class Key(val source: String, val input: String, val canReName: Boolean)
    private data class Snapshot(val book: Book, val expiresAt: Long)
    private val entries = LinkedHashMap<Key, CompletableDeferred<Snapshot?>>()
    private val json = GSON.newBuilder().registerTypeAdapter(
        LocalDate::class.java, JsonSerializer<LocalDate> { value, _, _ -> JsonPrimitive(value.toString()) },
    ).create()

    private fun key(source: BookSource, book: Book, canReName: Boolean) = Key(
        json.toJson(source),
        json.toJson(book.copy(latestChapterTime = 0, lastCheckTime = 0, durChapterTime = 0)),
        canReName && !source.ruleBookInfo?.canReName.isNullOrBlank(),
    )

    suspend fun capture(source: BookSource, draft: Book, canReName: Boolean, parse: suspend () -> Book): Book {
        val key = key(source, draft, canReName)
        val origin = draft.origin
        val bookUrl = draft.bookUrl
        val result = CompletableDeferred<Snapshot?>()
        synchronized(entries) {
            if (entries.size >= 4 && key !in entries) {
                val completed = entries.entries.firstOrNull { it.value.isCompleted }
                entries.remove(completed?.key ?: entries.keys.first())
            }
            entries[key] = result
        }
        try {
            val parsed = parse()
            currentCoroutineContext().ensureActive()
            if (parsed.bookUrl == bookUrl && parsed.origin == origin &&
                (parsed.tocUrl.isNotBlank() || parsed.isWebFile && !parsed.downloadUrls.isNullOrEmpty()) &&
                (parsed.tocHtml?.length ?: 0) <= 256 * 1024
            ) {
                result.complete(Snapshot(parsed.copyForBookInfo().apply { infoHtml = null }, now() + 20_000L))
            }
            return parsed
        } finally {
            if (result.complete(null)) remove(key, result)
        }
    }

    suspend fun take(source: BookSource, book: Book, canReName: Boolean): Book? {
        // List navigation reconstructs Book from Room, which drops transient page HTML.
        // If the caller already has page HTML, let its normal parser use that input.
        if (!book.infoHtml.isNullOrEmpty() || !book.tocHtml.isNullOrEmpty()) return null
        if (synchronized(entries) { entries.isEmpty() }) return null
        val key = key(source, book, canReName)
        val result = synchronized(entries) { entries[key] } ?: return null
        val snapshot = result.await() ?: return null
        currentCoroutineContext().ensureActive()
        if (!remove(key, result) || snapshot.expiresAt <= now()) return null
        return snapshot.book.apply {
            latestChapterTime = book.latestChapterTime
            lastCheckTime = book.lastCheckTime
            durChapterTime = book.durChapterTime
        }
    }

    private fun remove(key: Key, result: CompletableDeferred<Snapshot?>): Boolean = synchronized(entries) {
        if (entries[key] !== result) return@synchronized false
        entries.remove(key)
        true
    }
}
