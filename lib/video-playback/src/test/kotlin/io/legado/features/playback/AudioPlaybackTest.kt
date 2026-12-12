package io.legado.features.playback

import android.app.Application
import androidx.media3.datasource.DataSpec
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class AudioPlaybackTest {
    private val playback by lazy {
        AudioPlayback(RuntimeEnvironment.getApplication(), Gson()) { error("Unexpected network access") }
    }

    @Test
    fun encodedHeadersRoundTripWithoutChangingTheDownloadKeyOrRange() {
        val url = "https://example.com/audio?id=1&part=3"
        val headers = mapOf("Referer" to "https://example.com/中文", "X-Test" to "a=b&c")
        val item = playback.createMediaItem(url, headers, "chapter-3")
        val config = requireNotNull(item.localConfiguration)
        val request = DataSpec.Builder().setUri(config.uri).setKey(config.customCacheKey)
            .setPosition(1024).setLength(512).build()
        val resolved = playback.resolveDataSpec(request)
        assertEquals(url, resolved.uri.toString())
        assertEquals(headers, resolved.httpRequestHeaders)
        assertEquals("chapter-3", resolved.key)
        assertEquals(1024L, resolved.position)
        assertEquals(512L, resolved.length)
    }

    @Test
    fun plainRequestIsPassedThrough() {
        val request = DataSpec.Builder().setUri("https://example.com/audio").build()
        assertSame(request, playback.resolveDataSpec(request))
    }
}
