package io.legado.app.integration.listresult

import android.content.Context.MODE_PRIVATE
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.book.addType
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.publishOnlineChaptersLocked
import io.legado.app.help.book.withChapterCachePublication
import io.legado.app.help.source.getBookType
import io.legado.app.help.video.VideoPlaybackBridge
import io.legado.app.integration.video.NgVideoPreload
import io.legado.app.model.VideoPlay
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.info.copyForBookInfo
import io.legado.app.ui.book.info.keepBookInfoEdits
import io.legado.app.ui.design.components.compose.NgCompactSettingsDivider
import io.legado.app.ui.design.components.compose.NgFormSwitchRow
import io.legado.app.ui.design.components.compose.NgFormSwitchRowVariant
import io.legado.app.ui.video.VideoPlayerActivity
import io.legado.app.utils.startActivity
import io.legado.features.playback.VideoPlaybackTarget
import io.legado.features.preload.videoEpisode
import io.legado.features.preload.videoVolume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import splitties.init.appCtx
import java.util.concurrent.Callable
import kotlin.time.Duration.Companion.milliseconds

internal object ListResultVideo {
    const val EXTRA_DIRECT = "ng.listResultVideo"
    private const val PREF_DIRECT = "openVideoDirectlyFromResults"
    private val prefs get() = appCtx.getSharedPreferences(VideoPlay.VIDEO_PREF_NAME, MODE_PRIVATE)
    private var directBook: Book? = null

    private var enabled: Boolean
        get() = prefs.getBoolean(PREF_DIRECT, false)
        set(value) { prefs.edit().putBoolean(PREF_DIRECT, value).apply() }

    @Composable
    fun Setting() {
        var checked by remember { mutableStateOf(enabled) }
        NgCompactSettingsDivider()
        NgFormSwitchRow(
            title = "发现和搜索直接播放视频",
            checked = checked,
            onCheckedChange = { checked = it; enabled = it },
            variant = NgFormSwitchRowVariant.GROUPED,
        )
    }

    fun open(activity: ComponentActivity, result: SearchBook, openDetails: () -> Unit) {
        if (!enabled || result.bookUrl.isBlank() || result.origin.isBlank()) {
            openDetails()
            return
        }
        activity.lifecycleScope.launch {
            val inBookshelf = try {
                withContext(IO) { prepareLaunch(result) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.put("准备直达视频播放失败", error)
                null
            }
            if (activity.isFinishing) return@launch
            if (inBookshelf == null) openDetails() else {
                activity.startActivity<VideoPlayerActivity> {
                    putExtra(EXTRA_DIRECT, true)
                    putExtra("bookUrl", result.bookUrl)
                    putExtra("inBookshelf", inBookshelf)
                }
            }
        }
    }

    private fun prepareLaunch(result: SearchBook): Boolean? {
        val source = appDb.bookSourceDao.getBookSource(result.origin) ?: return null
        if ((result.type or source.getBookType()) and BookType.video == 0) return null
        return appDb.runInTransaction(Callable<Boolean?> {
            val stored = appDb.bookDao.getBook(result.bookUrl)
            if (stored != null) {
                if (stored.origin != result.origin || stored.readConfig?.customBookType != null && !stored.isVideo) {
                    return@Callable null
                }
                !stored.isNotShelf
            } else {
                result.toBook().apply { addType(BookType.video, BookType.notShelf) }.save()
                false
            }
        })
    }

    fun start(intent: Intent, detailToken: Long?) {
        directBook = VideoPlay.book.takeIf { intent.getBooleanExtra(EXTRA_DIRECT, false) }
        VideoPlay.startPlay(VideoPlaybackBridge, detailToken)
        if (!VideoPlay.singleUrl && (directBook == null || VideoPlay.chapter != null)) {
            VideoPlay.saveRead(VideoPlay.durChapterPos)
        }
    }

    fun loadMissingEpisodes(
        scope: CoroutineScope,
        book: Book,
        source: BookSource,
        target: VideoPlaybackTarget,
        player: VideoPlaybackTarget,
    ): Boolean {
        if (directBook !== book || target !== VideoPlaybackBridge) return false
        VideoPlaybackBridge.onEpisodeResolving()
        scope.launch(Main) {
            try {
                val (loadedBook, chapters) = withContext(IO) {
                    withTimeout(60_000L.milliseconds) {
                        val draft = book.copyForBookInfo()
                        val updated = if (draft.tocUrl.isBlank()) {
                            WebBook.getBookInfoAwait(source, draft, canReName = false)
                        } else draft
                        val episodes = WebBook.getChapterListAwait(source, updated, resetTypeFromSource = false).getOrThrow()
                        check(episodes.any { it.url.isNotBlank() && (!it.isVolume || NgVideoPreload.playableVolume(it)) }) {
                            "没有可播放的剧集"
                        }
                        check(updated.bookUrl == book.bookUrl && updated.origin == book.origin) { "视频来源已变更" }
                        val context = currentCoroutineContext()
                        withChapterCachePublication(book.bookUrl) {
                            val latest = appDb.bookDao.getBook(book.bookUrl) ?: error("视频记录已移除")
                            updated.keepBookInfoEdits(book, latest)
                            publishOnlineChaptersLocked(book, updated, episodes) { context.ensureActive() }
                        }
                        updated to episodes
                    }
                }
                if (VideoPlay.book !== book || directBook !== book) return@launch
                VideoPlay.book = loadedBook
                directBook = null
                VideoPlay.toc = chapters
                VideoPlay.volumes = ArrayList(chapters.filter { it.isVolume })
                VideoPlay.upEpisodes()
                if (videoEpisode(VideoPlay.episodes.orEmpty(), VideoPlay.durVolume,
                        VideoPlay.chapterInVolumeIndex, NgVideoPreload::playableVolume) == null
                ) {
                    val first = VideoPlay.volumes.indices.firstOrNull { index ->
                        val volume = videoVolume(chapters, VideoPlay.volumes, index) { it.index }
                        videoEpisode(volume.episodes, volume.marker, 0, NgVideoPreload::playableVolume) != null
                    }
                    if (first != null) {
                        VideoPlay.durVolumeIndex = first
                        VideoPlay.chapterInVolumeIndex = 0
                        VideoPlay.durChapterPos = 0
                        VideoPlay.upEpisodes()
                    }
                }
                VideoPlay.startPlay(VideoPlaybackBridge)
                if (VideoPlay.chapter != null) VideoPlay.saveRead(VideoPlay.durChapterPos)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (VideoPlay.book === book && directBook === book) {
                    player.loadError(if (error is TimeoutCancellationException) "加载剧集目录超时" else "加载剧集目录失败")
                    AppLog.put("加载剧集目录失败：${error.localizedMessage}", error)
                }
            }
        }
        return true
    }
}
