package io.legado.app.integration.listresult

import android.app.Application
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.rule.BookInfoRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, manifest = Config.NONE)
class ListResultDetailHandoffTest {
    private var time = 0L
    private val handoff = ListResultDetailHandoff { time }
    private val source = BookSource(bookSourceUrl = "https://example.test", ruleBookInfo = BookInfoRule())
    private val result = SearchBook(origin = source.bookSourceUrl, bookUrl = "https://example.test/item", name = "Example")

    @Test fun clickJoinsCoverParseAlreadyInProgress() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val draft = result.toDirectVideoBook()
        val cover = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.capture(source, draft, canReName = false) {
                gate.await()
                draft.apply {
                    coverUrl = "https://example.test/cover.jpg"
                    tocUrl = bookUrl
                    tocHtml = "<a>Episode 1</a>"
                }
            }
        }
        val tapped = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.take(source, result.toDirectVideoBook(), canReName = false)
        }
        assertFalse(tapped.isCompleted)
        gate.complete(Unit)
        val parsed = cover.await()
        val reused = checkNotNull(tapped.await())
        assertEquals(parsed.coverUrl, reused.coverUrl)
        assertEquals(parsed.tocHtml, reused.tocHtml)
        assertNull(handoff.take(source, result.toDirectVideoBook(), canReName = false))
    }

    @Test fun detailCanReuseButDifferentSourceConfigOrRenameModeCannot() = runBlocking {
        source.ruleBookInfo?.canReName = "true"
        val draft = result.toBook()
        handoff.capture(source, draft, canReName = true) { draft.apply { tocUrl = bookUrl; name = "Renamed" } }
        assertNull(handoff.take(source.copy(lastUpdateTime = source.lastUpdateTime + 1), result.toBook(), canReName = true))
        assertNull(handoff.take(source, result.toBook(), canReName = false))
        assertEquals("Renamed", handoff.take(source, result.toBook(), canReName = true)?.name)
    }

    @Test fun listHtmlIsReusedWhenNavigationRestoresOnlyPersistedFields() = runBlocking {
        val draft = result.toBook().apply { infoHtml = "<body>List response</body>" }
        handoff.capture(source, draft, canReName = true) {
            draft.apply { tocUrl = bookUrl; tocHtml = infoHtml }
        }
        val incoming = result.toBook()
        assertNull(handoff.take(source, incoming.copy().apply { infoHtml = "<body>Other response</body>" }, true))
        assertEquals("<body>List response</body>", handoff.take(source, incoming, true)?.tocHtml)
    }

    @Test fun expiredOrCancelledCoverParseFallsBackToNormalLoad() = runBlocking {
        val draft = result.toBook()
        handoff.capture(source, draft, canReName = false) { draft.apply { tocUrl = bookUrl } }
        time = 20_000L
        assertNull(handoff.take(source, result.toBook(), canReName = false))

        val cover = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.capture(source, result.toBook(), canReName = false) { CompletableDeferred<Nothing>().await() }
        }
        val tapped = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.take(source, result.toBook(), canReName = false)
        }
        cover.cancelAndJoin()
        assertNull(tapped.await())
    }
}
