package io.legado.app.integration.listresult

import android.content.Context.MODE_PRIVATE
import android.content.Intent
import android.os.SystemClock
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
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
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
    private const val EXTRA_NEW_BOOK = "ng.listResultVideo.newBook"
    private const val PREF_DIRECT = "openVideoDirectlyFromResults"
    private val prefs get() = appCtx.getSharedPreferences(VideoPlay.VIDEO_PREF_NAME, MODE_PRIVATE)
    private var directBook: Book? = null

    private var reuseCoverDetails = false
    private data class Launch(val inBookshelf: Boolean, val newBook: Boolean = false)

    var enabled: Boolean
        get() = prefs.getBoolean(PREF_DIRECT, false)
        private set(value) { prefs.edit().putBoolean(PREF_DIRECT, value).apply() }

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
            val launch = try {
                withContext(IO) { prepareLaunch(result) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.put("准备直达视频播放失败", error)
                null
            }
            if (activity.isFinishing) return@launch
            if (launch == null) openDetails() else {
                activity.startActivity<VideoPlayerActivity> {
                    putExtra(EXTRA_DIRECT, true)
                    putExtra("bookUrl", result.bookUrl)
                    putExtra("inBookshelf", launch.inBookshelf)
                    putExtra(EXTRA_NEW_BOOK, launch.newBook)
                }
            }
        }
    }

    private fun prepareLaunch(result: SearchBook): Launch? {
        val source = appDb.bookSourceDao.getBookSource(result.origin) ?: return null
        if ((result.type or source.getBookType()) and BookType.video == 0) return null
        return appDb.runInTransaction(Callable<Launch?> {
            val stored = appDb.bookDao.getBook(result.bookUrl)
            if (stored != null) {
                if (stored.origin != result.origin || stored.readConfig?.customBookType != null && !stored.isVideo) {
                    return@Callable null
                }
                Launch(!stored.isNotShelf)
            } else {
                result.toDirectVideoBook().save()
                Launch(inBookshelf = false, newBook = true)
            }
        })
    }

    fun start(intent: Intent, detailToken: Long?) {
        directBook = VideoPlay.book.takeIf { intent.getBooleanExtra(EXTRA_DIRECT, false) }
        reuseCoverDetails = directBook != null && intent.getBooleanExtra(EXTRA_NEW_BOOK, false)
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
        val reuseDetails = reuseCoverDetails
        val canOverlap = VideoPlay.toc.isNullOrEmpty()
        VideoPlaybackBridge.onEpisodeResolving()
        scope.launch(Main) {
            var token: Long? = null
            try {
                val (loadedBook, chapters) = withTimeout(60_000L.milliseconds) {
                    val (updated, episodes) = withContext(IO) { fetchEpisodes(book, source, reuseDetails) }
                    if (VideoPlay.book !== book || directBook !== book) throw CancellationException("视频已切换")
                    if (canOverlap) token = NgVideoPreload.offerListEpisode(book, source, updated, episodes)
                    withContext(IO) {
                        timed("目录保存") {
                            val context = currentCoroutineContext()
                            withChapterCachePublication(book.bookUrl) {
                                val latest = appDb.bookDao.getBook(book.bookUrl) ?: error("视频记录已移除")
                                updated.keepBookInfoEdits(book, latest)
                                publishOnlineChaptersLocked(book, updated, episodes) { context.ensureActive() }
                            }
                        }
                    }
                    updated to episodes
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
                VideoPlay.startPlay(VideoPlaybackBridge, token)
                token = null
                if (VideoPlay.chapter != null) VideoPlay.saveRead(VideoPlay.durChapterPos)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (VideoPlay.book === book && directBook === book) {
                    player.loadError(if (error is TimeoutCancellationException) "加载剧集目录超时" else "加载剧集目录失败")
                    AppLog.put("加载剧集目录失败：${error.localizedMessage}", error)
                }
            } finally {
                token?.let(NgVideoPreload::discardDetailOffer)
            }
        }
        return true
    }

    private suspend fun fetchEpisodes(book: Book, source: BookSource, reuseDetails: Boolean): Pair<Book, List<BookChapter>> {
        suspend fun fetchDetails() = timed("详情") {
            WebBook.getBookInfoAwait(source, book.copyForBookInfo(), canReName = false)
        }
        suspend fun fetchToc(input: Book) = timed("目录") {
            check(input.bookUrl == book.bookUrl && input.origin == book.origin) { "视频来源已变更" }
            WebBook.getChapterListAwait(source, input, resetTypeFromSource = false).getOrThrow().also { episodes ->
                check(episodes.any { it.url.isNotBlank() && (!it.isVolume || NgVideoPreload.playableVolume(it)) }) {
                    "没有可播放的剧集"
                }
                check(input.bookUrl == book.bookUrl && input.origin == book.origin) { "视频来源已变更" }
            }
        }
        if (book.tocUrl.isNotBlank()) {
            val draft = book.copyForBookInfo()
            return draft to fetchToc(draft)
        }
        if (reuseDetails) ListResultVideoDetails.take(book, source)?.let { cached ->
            try {
                val chapters = fetchToc(cached)
                AppLog.putDebug("列表直达：复用补封面时取得的详情")
                return cached to chapters
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // If the cached directory address fails, refresh details normally.
            }
        }
        val fresh = fetchDetails()
        return fresh to fetchToc(fresh)
    }

    private suspend fun <T> timed(stage: String, block: suspend () -> T): T {
        val start = SystemClock.elapsedRealtime()
        return try {
            block()
        } finally {
            AppLog.putDebug("列表直达：$stage ${SystemClock.elapsedRealtime() - start}ms")
        }
    }
}
