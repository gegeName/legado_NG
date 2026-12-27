package io.legado.features.playback

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import master.flame.danmaku.controller.DrawTask
import master.flame.danmaku.danmaku.model.AbsDanmakuSync
import master.flame.danmaku.danmaku.model.DanmakuTimer
import master.flame.danmaku.danmaku.model.android.DanmakuContext
import master.flame.danmaku.danmaku.parser.android.AndroidFileSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VideoDanmakuSyncTest {
    @Test
    fun playbackClockExtrapolatesAtVideoSpeedAndFreezesWhenStopped() {
        var now = 10_000L
        val clock = VideoDanmakuSync { now }
        clock.update(2_000, speed = 2f, playing = true)
        now += 250
        assertEquals(2_500L, clock.getUptimeMillis())
        assertEquals(AbsDanmakuSync.SYNC_STATE_PLAYING, clock.getSyncState())

        clock.update(2_500, speed = 2f, playing = false)
        now += 2_000
        assertEquals(2_500L, clock.getUptimeMillis())
        assertEquals(AbsDanmakuSync.SYNC_STATE_HALT, clock.getSyncState())
    }

    @Test
    fun slowerScrollingKeepsShortAndLongCommentsUntilTheLeftEdge() {
        val (old) = parser(1.2f)
        val (slow) = parser(DEFAULT_DANMAKU_SCROLL_DURATION_FACTOR)
        val oldDuration = old.danmakus.first().duration.value
        val items = slow.danmakus.collection
        assertEquals(2, items.size)
        for (item in items) {
            item.measure(slow.displayer, false)
            assertTrue(item.duration.value >= oldDuration * 1.8)
            val end = item.time + item.duration.value
            val rightBeforeExit = item.getRectAtTime(slow.displayer, end - 50)[2]
            assertTrue(rightBeforeExit > 0f)
            assertEquals(0f, item.getRectAtTime(slow.displayer, end)[2], 0.01f)
        }
    }

    @Test
    fun softSyncKeepsTheOnScreenCommentAtItsExistingPosition() {
        val (parser, config) = parser(DEFAULT_DANMAKU_SCROLL_DURATION_FACTOR)
        val displayer = config.displayer
        displayer.setExtraData(Canvas(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)))
        val timer = parser.timer
        val item = parser.danmakus.first()
        val drawTask = DrawTask(timer, config, null).apply {
            setParser(parser)
            prepare()
            start()
        }
        val from = item.time + 1_000
        timer.update(from)
        drawTask.draw(displayer)
        assertTrue(item.isShown)
        val initialLeft = item.left
        val to = from + 1_500
        drawTask.requestSync(from, to, to - from)
        timer.update(to)
        drawTask.draw(displayer)
        assertTrue(item.isShown)
        assertEquals(initialLeft, item.left, 0.01f)
        timer.update(to + 500)
        drawTask.draw(displayer)
        assertTrue(item.left < initialLeft)
    }

    private fun parser(factor: Float): Pair<BiliDanmukuParser, DanmakuContext> {
        val context = DanmakuContext.create().setScrollSpeedFactor(factor)
        context.displayer.apply {
            setSize(1280, 720)
            setDensities(1f, 160, 1f)
        }
        val xml = """
            <i>
                <d p="1,1,25,16777215">short</d>
                <d p="20,1,25,16777215">${"long comment ".repeat(20)}</d>
            </i>
        """.trimIndent()
        return BiliDanmukuParser().apply {
            setConfig(context)
            setDisplayer(context.displayer)
            setTimer(DanmakuTimer())
            load(AndroidFileSource(xml.byteInputStream()))
        } to context
    }
}
