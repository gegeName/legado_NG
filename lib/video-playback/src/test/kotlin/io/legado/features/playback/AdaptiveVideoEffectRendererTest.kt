package io.legado.features.playback

import android.app.Application
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoSink
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class AdaptiveVideoEffectRendererTest {
    @Test
    fun sameStreamUpdatesFromLandscapeAdToPortraitAndBack() {
        val ad = format(1920, 1080)
        val effectInputs = mutableListOf<Pair<Int, Int>>()
        val reportedSizes = mutableListOf<Pair<Int, Int>>()
        val sink = Proxy.newProxyInstance(VideoSink::class.java.classLoader, arrayOf(VideoSink::class.java)) { _, method, args ->
            check(method.name == "onInputStreamChanged")
            val format = args[1] as Format
            effectInputs += format.width to format.height
            null
        } as VideoSink
        val renderer = TestRenderer { reportedSizes += it.width to it.height }
        renderer.output(ad, decoderSize(1920, 1080))
        assertEquals(emptyList<Pair<Int, Int>>(), reportedSizes)

        renderer.register(sink, ad)
        renderer.output(ad, decoderSize(720, 1280))
        renderer.output(ad, decoderSize(720, 1280))
        renderer.output(ad, decoderSize(1920, 1080))

        assertEquals(listOf(1920 to 1080, 720 to 1280, 1920 to 1080), effectInputs)
        assertEquals(listOf(720 to 1280, 1920 to 1080), reportedSizes)
    }

    @Test
    fun usesVisibleDecoderCropAndAppliedRotation() {
        val output = decoderSize(1920, 1088).apply {
            setInteger(MediaFormat.KEY_CROP_LEFT, 0)
            setInteger(MediaFormat.KEY_CROP_RIGHT, 1919)
            setInteger(MediaFormat.KEY_CROP_TOP, 0)
            setInteger(MediaFormat.KEY_CROP_BOTTOM, 1079)
        }
        val ad = format(1920, 1080)
        assertNull(changedEffectInput(ad, ad, output))
        val rotated = ad.buildUpon().setRotationDegrees(90).build()
        val input = requireNotNull(changedEffectInput(ad, rotated, output))
        assertEquals(1080, input.width)
        assertEquals(1920, input.height)
        assertEquals(0, input.rotationDegrees)
    }

    @Test
    fun keepsPixelAspectAndIgnoresUnknownDimensions() {
        val registered = format(720, 576)
        val decoded = registered.buildUpon().setPixelWidthHeightRatio(16f / 15).build()
        val input = requireNotNull(changedEffectInput(registered, decoded, null))
        assertEquals(16f / 15, input.pixelWidthHeightRatio, 0f)
        assertNull(changedEffectInput(registered, Format.Builder().build(), null))
    }

    private class TestRenderer(reportSize: (VideoSize) -> Unit) : AdaptiveVideoEffectRenderer(
        MediaCodecVideoRenderer.Builder(RuntimeEnvironment.getApplication()), reportSize,
    ) {
        fun register(sink: VideoSink, format: Format) = changeVideoSinkInputStream(
            sink, VideoSink.INPUT_TYPE_SURFACE, format, VideoSink.RELEASE_FIRST_FRAME_IMMEDIATELY,
        )

        fun output(format: Format, output: MediaFormat) = onOutputFormatChanged(format, output)
    }

    private fun format(width: Int, height: Int) = Format.Builder().setWidth(width).setHeight(height).build()

    private fun decoderSize(width: Int, height: Int) = MediaFormat().apply {
        setInteger(MediaFormat.KEY_WIDTH, width)
        setInteger(MediaFormat.KEY_HEIGHT, height)
    }
}
