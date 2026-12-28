package io.legado.app.integration.listresult

import io.legado.features.api.source.ContentKind
import io.legado.features.api.source.PluginUris
import io.legado.features.api.source.SourceKey
import io.legado.features.api.source.TvBoxSearchLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TvBoxSearchLinkTest {
    private val key = SourceKey("tvbox", ContentKind.VIDEO, "点我切源", "repo-1")
    private val redirect = "msearch:###片名 A+B: 第二季###https://example.test/poster.jpg"

    @Test fun discoveredItemUsesOnlyTheDecodedSearchKeyword() {
        val id = TvBoxSearchLink.redirectId(PluginUris.book(key, redirect), PluginUris.source(key))
        assertEquals(redirect, id)
        assertEquals("片名 A+B: 第二季", TvBoxSearchLink.query(checkNotNull(id)))
    }

    @Test fun redirectsAreScopedToTheirTvBoxSource() {
        assertNull(TvBoxSearchLink.redirectId(PluginUris.book(key, redirect), "https://normal.example"))
        assertNull(TvBoxSearchLink.redirectId(PluginUris.book(key, redirect), PluginUris.source(key.copy(namespace = "repo-2"))))
        assertNull(TvBoxSearchLink.redirectId(PluginUris.book(key, "movie-1"), PluginUris.source(key)))
    }

    @Test fun missingKeywordIsStillRecognizedAsANonPlayableRedirect() {
        val id = TvBoxSearchLink.redirectId("tvbox://site/msearch%3A%23%23%23%23%23%23poster", "tvbox://site")
        assertNotNull(id)
        assertNull(TvBoxSearchLink.query(checkNotNull(id)))
    }
}
