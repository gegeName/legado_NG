package io.legado.features.playback

import android.app.Application
import master.flame.danmaku.danmaku.model.BaseDanmaku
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
class BiliDanmukuParserTest {
    @Test
    fun regularCommentsKeepTheirTimingAndScrollFromRightToLeft() {
        val xml = """
            <i>
                <d p="1,1,25,16777215">original</d>
                <d p="2,4,25,65280">bottom</d>
                <d p="3,5,25,16777215">top</d>
                <d p="4,6,25,16777215">reverse</d>
            </i>
        """.trimIndent()
        val context = DanmakuContext.create()
        val displayer = context.displayer.apply {
            setSize(1280, 720)
            setDensities(1f, 160, 1f)
        }
        val items = BiliDanmukuParser()
            .setConfig(context)
            .setDisplayer(displayer)
            .setTimer(DanmakuTimer())
            .load(AndroidFileSource(xml.byteInputStream()))
            .danmakus.collection.sortedBy { it.time }

        assertEquals(listOf(1000L, 2000L, 3000L, 4000L), items.map { it.time })
        assertEquals(listOf("original", "bottom", "top", "reverse"), items.map { it.text.toString() })
        assertEquals(0xff00ff00.toInt(), items[1].textColor)
        items.forEach { item ->
            assertEquals(BaseDanmaku.TYPE_SCROLL_RL, item.type)
            item.measure(displayer, false)
            val startX = item.getRectAtTime(displayer, item.time)[0]
            val laterX = item.getRectAtTime(displayer, item.time + 500)[0]
            assertEquals(1280f, startX, 0f)
            assertTrue(laterX < startX)
        }
    }
}
