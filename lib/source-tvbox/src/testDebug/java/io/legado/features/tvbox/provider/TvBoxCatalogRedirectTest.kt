package io.legado.features.tvbox.provider

import io.legado.features.api.source.CatalogItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class TvBoxCatalogRedirectTest {
    private val item = CatalogItem("movie-1", "片名")
    private val listed = item.copy(metadata = """{"vod_play_from":"line","vod_play_url":"Episode§listed-1"}""".replace('§', '$'))

    @Test fun aggregateItemDoesNotCallSpiderDetail() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                TvBoxJson.loadChapters(item.copy(id = "msearch:###片名###poster")) {
                    throw AssertionError("aggregate search item is not a Spider detail ID")
                }
            }
        }
    }

    @Test fun playlistFromListSurvivesAnEmptyDetailResponse() = runBlocking {
        val chapter = TvBoxJson.loadChapters(listed) { TvBoxJson.detail("null", item.id) }.single()
        assertEquals(Episode("line", "listed-1"), TvBoxJson.episode(chapter))
    }

    @Test fun freshDetailsTakePrecedenceOverTheListPlaylist() = runBlocking {
        val fresh = listed.copy(metadata = checkNotNull(listed.metadata).replace("listed-1", "fresh-1"))
        val chapter = TvBoxJson.loadChapters(listed) { fresh }.single()
        assertEquals("fresh-1", TvBoxJson.episode(chapter).url)
    }

    @Test fun cancellationAndMissingEpisodesDoNotCreateAFakeCatalog() {
        val cancellation = CancellationException("cancelled")
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            runBlocking { TvBoxJson.loadChapters(listed) { throw cancellation } }
        })
        assertEquals("TVBox 详情为空", assertThrows(IllegalStateException::class.java) {
            runBlocking { TvBoxJson.loadChapters(item) { TvBoxJson.detail("null", item.id) } }
        }.message)
    }
}
