package io.legado.app.integration.listresult

import android.os.SystemClock
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.integration.video.NgVideoPreload
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.info.copyForBookInfo
import kotlinx.coroutines.CancellationException

internal object ListResultVideoCatalog {
    suspend fun fetch(book: Book, source: BookSource, reuseDetails: Boolean): Pair<Book, List<BookChapter>> {
        suspend fun fetchToc(input: Book): Pair<Book, List<BookChapter>> {
            check(input.bookUrl == book.bookUrl && input.origin == book.origin) { "视频来源已变更" }
            val episodes = timed("目录") {
                WebBook.getChapterListAwait(source, input, resetTypeFromSource = false).getOrThrow()
            }
            check(episodes.any { it.url.isNotBlank() && (!it.isVolume || NgVideoPreload.playableVolume(it)) }) {
                "没有可播放的剧集"
            }
            check(input.bookUrl == book.bookUrl && input.origin == book.origin) { "视频来源已变更" }
            return input to episodes
        }
        if (book.tocUrl.isNotBlank()) return fetchToc(book.copyForBookInfo())
        if (reuseDetails) ListResultVideoDetails.take(book, source)?.let { parsed ->
            try {
                return fetchToc(parsed).also { AppLog.putDebug("列表直达：复用补封面时解析的详情") }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The directory URL from the cover request may have expired.
            }
        }
        val fresh = timed("详情") {
            WebBook.getBookInfoAwait(source, book.copyForBookInfo(), canReName = false)
        }
        return fetchToc(fresh)
    }

    private suspend fun <T> timed(stage: String, block: suspend () -> T): T {
        val start = SystemClock.elapsedRealtime()
        try {
            return block()
        } finally {
            AppLog.putDebug("列表直达：$stage ${SystemClock.elapsedRealtime() - start}ms")
        }
    }
}
