package io.legado.app.help.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.AudioManager
import android.view.Surface
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.exoplayer.VideoDiskCache
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.VideoPlay
import io.legado.app.utils.MD5Utils
import io.legado.app.integration.video.NgVideoBridge
import io.legado.app.integration.video.NgVideoPreload
import io.legado.features.adapter.VideoFeatures
import io.legado.features.adskip.AdDetectionParams
import io.legado.features.adskip.AdSharedAdCache
import io.legado.features.adskip.AdSkipCache
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.AdSkipTimeline
import io.legado.features.adskip.ContentAdDetector
import io.legado.features.adskip.HlsAdBreaks
import io.legado.features.adskip.mergeAdSegments
import io.legado.features.preload.AdPreviewPolicy
import io.legado.features.preload.PlaybackLoadingGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import splitties.init.appCtx
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.time.Duration.Companion.milliseconds

data class VideoPlaybackState(
    val title: String = "",
    val preparing: Boolean = false,
    val resolvingEpisode: Boolean = false,
    val prepared: Boolean = false,
    val playing: Boolean = false,
    val ended: Boolean = false,
    val buffering: Boolean = false,
    val position: Long = 0,
    val duration: Long = 0,
    val buffered: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val rotation: Int = 0,
    val speed: Float = 1f,
    val error: String? = null,
    val mediaRevision: Int = 0,
    val seekRevision: Int = 0,
    val networkConfirmation: Boolean = false,
    val showLoading: Boolean = false,
    val canUndoAdSkip: Boolean = false,
    val canSkipSuspectedAd: Boolean = false,
    /** 用户已点击跳过，正在后台定位广告真实终点，此时按钮变为不可点的进度提示。 */
    val adSkipPending: Boolean = false,
    val detectAds: Boolean = true,
    val previewAds: Boolean = true,
    /** 广告检测灵敏度档位：0=保守 1=标准 2=激进。 */
    val adSensitivity: Int = 1,
    val manualAdCount: Int = 0,
    val adMarkStart: Long? = null,
) {
    val aspect: Float get() = if (width > 0 && height > 0) {
        if (rotation % 180 == 0) width.toFloat() / height else height.toFloat() / width
    } else 16f / 9f
}

/** A single media session shared by the activity and the overlay, independent of composition. */
object VideoPlaybackBridge : VideoPlaybackTarget, VideoPlaybackListener {
    /** 跳过后的决策冷却：给各检测源留出收敛时间，避免同一广告被多次跳转。 */
    private const val SKIP_DECISION_COOLDOWN_MS = 2_000L
    /** 文案消失后再给视觉转场一点确认时间；超时就收起「正在定位」并跳到安全落点。 */
    private const val COPY_END_GRACE_MS = 6_000L
    /**
     * 挂起跳过的最长挂钟时间。无论播放位置是否推进、是否找到终点，到点必须收起提示。
     * 这是 loading 不会挂在正片上的最后保险。
     */
    private const val SKIP_LOCATE_WALL_TIMEOUT_MS = 12_000L
    /** 广告已经播过这个安全落点后，就只收起提示，绝不再向前 seek。 */
    private const val AD_SETTLED_TAIL_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(VideoPlaybackState(
        detectAds = detectionEnabled, previewAds = previewEnabled, adSensitivity = sensitivityLevel,
    ))
    val state = mutableState.asStateFlow()
    private val mutableOwner = MutableStateFlow<Any?>(null)
    val owner = mutableOwner.asStateFlow()
    private val completionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val completions = completionEvents.asSharedFlow()
    private var manager = Media3VideoEngine()
    private val loadingGate = PlaybackLoadingGate()
    init {
        scope.launch {
            state.map { it.mediaRevision to ((it.preparing || it.buffering) && it.error == null) }
                .distinctUntilChanged().collectLatest { (_, waiting) ->
                    loadingGate.reset()
                    mutableState.update { it.copy(showLoading = loadingGate.update(waiting, SystemClock.elapsedRealtime())) }
                    if (waiting) {
                        delay(500)
                        mutableState.update { it.copy(showLoading = loadingGate.update(true, SystemClock.elapsedRealtime())) }
                    }
                }
        }
    }
    private val audio by lazy { appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            scope.launch {
                onVideoPause()
                if (change == AudioManager.AUDIOFOCUS_LOSS) {
                    seekOnStart = state.value.position
                    ticker?.cancel()
                    recovery.restarted()
                    resetAdTimeline()
                    manager.releaseMediaPlayer()
                    mutableState.update { it.copy(prepared = false, preparing = false, buffering = false) }
                }
            }
        }
    }
    override var seekOnStart = 0L
    override var mapHeadData: Map<String, String>? = null
    private var url: String? = null
    private var cachePath: File? = null
    private var cache = false
    private val lease = VideoOutputLease<Surface>()
    private var outputWidth = 0
    private var outputHeight = 0
    private var ticker: Job? = null
    private val framePreview = VideoFramePreview(scope)
    internal val framePreviewState = framePreview.state
    private val scrubPlayer = ScrubPreviewPlayer()
    private var scrubRevision: Int? = null
    private val mutableScrubReady = MutableStateFlow(false)
    val scrubPreviewReady = mutableScrubReady.asStateFlow()
    private val mutableScrubRendered = MutableStateFlow(false)
    val scrubFrameRendered = mutableScrubRendered.asStateFlow()
    init {
        scrubPlayer.onReadyChanged = { ready -> mutableScrubReady.value = ready }
        scrubPlayer.onRendered = { rendered -> mutableScrubRendered.value = rendered }
    }
    private var cacheFillJob: Job? = null
    private var cacheFillTransfer: VideoDiskCache.FillTransfer? = null
    private var cacheFillNextAt = 0L
    private var cacheFillFailures = 0
    private var cacheFillHlsIndex = 0
    private val cacheFillWorker = Dispatchers.IO.limitedParallelism(1)
    private var dimensionFallback: Job? = null
    private var hasPlaybackPosition = false
    private var dimensionsForEnhancementRestart: Triple<Int, Int, Int>? = null
    private var playWhenReady = true
    private var selectedSpeed = 1f
    private val connectivity get() = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var networkRetry: Job? = null
    private val recovery = VideoFeatures.Recovery()
    private val adPreferences get() = appCtx.getSharedPreferences("video_ad_skip", Context.MODE_PRIVATE)
    private val detectionEnabled get() = adPreferences.getBoolean("detect_hls", true)
    private val previewEnabled get() = adPreferences.getBoolean("preview_content", true)
    private val sensitivityLevel get() = adPreferences.getInt("sensitivity", 1).coerceIn(0, 2)
    private var adPerformance: VideoAdPerformance? = null
    private val adPreview = VideoAdPreview { adPerformance }
    private val adTemplates by lazy { AdAudioTemplates(adPreferences) }
    /** 用户确认跳过的广告区间缓存：按完整 URL（含集数参数）命中，下次直接跳、不再检测。 */
    private const val SKIP_CACHE_PREF_KEY = "ad_skip_intervals_v1"
    private val adSkipCache by lazy {
        AdSkipCache().also { it.load(adPreferences.getString(SKIP_CACHE_PREF_KEY, null).orEmpty()) }
    }
    /**
     * 跨片源广告特征缓存：按文案签名记住广告时长，同一段片头广告在多部电影开头出现时，
     * 高置信命中（域名或两个强业务词）自动跳过，单通用词只落定终点并提示手动跳过。
     * 与 URL key 缓存互补（前者精确到集，后者跨片源），不再重复 OCR 找终点。
     */
    private const val SHARED_AD_PREF_KEY = "ad_shared_ads_v1"
    private val sharedAdCache by lazy {
        AdSharedAdCache().also { it.load(adPreferences.getString(SHARED_AD_PREF_KEY, null).orEmpty()) }
    }
    /** 当前片源从缓存读出的广告区间，注入时间线实现零检测直接跳过。 */
    private var cachedAdSegments = emptyList<AdSegment>()
    /** 当前文案广告会话的内容签名（域名/业务词），用于命中/记录跨片源缓存。 */
    private var copySignatureKeys = emptySet<String>()
    /** 最近一次跳过所依据的跨片源签名，撤销时用于撤回缓存记录。 */
    private var lastSkippedSignature = emptySet<String>()
    private var previewJob: Job? = null
    private var openingAudioScanned = false
    private var openingAudioRetryAt = 0L
    private var firstFrameRendered = false
    private var stablePlaybackSince: Long? = null
    private var adLearningJob: Job? = null
    private var adLearningScanning = false
    private var previewIdentity: Any? = null
    private var previewCoveredUntil = 0L
    private var previewNextAttempt = 0L
    private var previewAudioOnly = false
    private var previewMatches = emptyList<AdSegment>()
    private var previewSuspicions = emptyList<AdSegment>()
    private var previewAudio = emptyMap<Long, Int>()
    private var previewPictures = emptyList<ContentAdDetector.Picture>()
    private var playbackPictures = emptyList<ContentAdDetector.Picture>()
    private var playbackMatches = emptyList<AdSegment>()
    private var playbackSuspicions = emptyList<AdSegment>()
    private var analyzedPictures = emptyList<ContentAdDetector.Picture>()
    private var playbackMatchJob: Job? = null
    private var playbackAudioVersion = -1L
    private var playbackMatchAt = 0L
    private var contentSkipUndone = false
    private val adTimeline = AdSkipTimeline()
    private var manualAds = emptyList<AdSegment>()
    private var hlsAdPlaylist: HlsMediaPlaylist? = null
    private var hlsAdSession: Any? = null
    private val hlsAdResults = IdentityHashMap<HlsMediaPlaylist, HlsAdBreaks>()
    private var hlsAdJob: Job? = null
    private var detectedAds = HlsAdBreaks()
    private val skippedSuspicions = mutableSetOf<AdSegment>()
    private var suspectedAd: AdSegment? = null
    private var frameAds = emptyList<AdSegment>()
    private var copySuspicions = emptyList<AdSegment>()
    private var copyBoundaryJob: Job? = null
    /** 当前已落定的精确终点属于哪条广告（用 startMs 绑定，避免串集/串段复用旧终点）。 */
    private var copyEndStart: Long? = null
    /** 前置预扫/缓存/画面转场给出的强终点，只有它可以作为跳转落点。 */
    private var copyAdEnd: Long? = null
    /** 文案消失时间只是下界：只能否决更早的视觉边界，绝不能单独作为终点。 */
    private var copyLowerBound: Long? = null
    private var copyLowerBoundStart: Long? = null
    private var copySkipWatchdog: Job? = null
    private var pendingCopySkip = false
    private var pendingCopyStart: Long? = null
    /** 刚执行过跳过的目标点；seek 完成前禁止再做跳过决策，避免同一次广告被跳两次。 */
    private var skipSeekTarget: Long? = null
    private var skipSeekAt = 0L
    private val frameAdScanner = VideoFrameAdScanner().also {
        it.configure(AdDetectionParams.forLevel(sensitivityLevel))
    }
    private var captureThumbnail: (() -> Bitmap?)? = null
    private var captureAdFrame: ((Int) -> Bitmap?)? = null
    private var adFrameVisible: (() -> Boolean)? = null
    private var adSkipUndo: Long? = null
    private var adSkipNotice: Job? = null

    internal fun attach(
        owner: Any, surface: Surface, width: Int, height: Int,
        isFrameVisible: () -> Boolean, capturePreview: () -> Bitmap?, captureFrame: (Int) -> Bitmap?,
    ) {
        lease.attach(owner, surface)
        captureThumbnail = capturePreview
        captureAdFrame = captureFrame
        adFrameVisible = isFrameVisible
        frameAdScanner.reset()
        outputWidth = width
        outputHeight = height
        manager.setDisplay(surface, width, height)
        if (state.value.prepared && !state.value.playing) {
            manager.seekTo(state.value.position.coerceAtMost((state.value.duration - 1).coerceAtLeast(0)))
        }
        mutableOwner.value = owner
    }

    internal fun beginFramePreview(revision: Int, position: Long) {
        val current = state.value
        if (current.mediaRevision != revision || !current.prepared || current.resolvingEpisode ||
            current.error != null || current.duration <= 0 || !manager.canSeek
        ) return
        interruptBackgroundVideo()
        frameAdScanner.reset()
        val target = position.coerceIn(0, current.duration - 1)
        manager.scrubConfig()?.let { config ->
            scrubPlayer.configure(revision, config.key, config.item, config.factory)
            scrubPlayer.seekParameters(SeekParameters.EXACT)
            scrubRevision = revision
            scrubPlayer.seekTo(target)
            mutableScrubReady.value = scrubPlayer.ready
            mutableScrubRendered.value = scrubPlayer.frameRendered
            scrubPlayer.refresh()
        }
        framePreview.begin(revision, target)
    }

    internal fun updateFramePreview(revision: Int, position: Long) {
        val current = state.value
        if (current.mediaRevision != revision || current.duration <= 0) return
        val target = position.coerceIn(0, current.duration - 1)
        if (scrubRevision == revision) scrubPlayer.seekTo(target)
        framePreview.move(revision, target)
    }

    /** UI 的 TextureView 就绪/销毁时把 Surface 交给第二个 player。 */
    internal fun attachScrubSurface(surface: Surface?, revision: Int) {
        if (surface == null) {
            scrubPlayer.detachSurface()
            mutableScrubRendered.value = false
            return
        }
        if (state.value.mediaRevision != revision) return
        scrubPlayer.setSurface(surface)
        mutableScrubRendered.value = scrubPlayer.frameRendered
        scrubPlayer.refresh()
    }

    internal fun releaseScrubPreview() = scrubPlayer.release()

    internal fun finishFrameScrub(revision: Int, position: Long) {
        val current = state.value
        if (current.mediaRevision != revision || !current.prepared || current.resolvingEpisode ||
            current.error != null || current.duration <= 0 || !manager.canSeek
        ) {
            cancelFramePreview(revision)
            return
        }
        val target = position.coerceIn(0, current.duration)
        endFrameScrub(revision)
        seekTo(target, exact = !manager.isLive)
    }

    internal fun endFrameScrub(revision: Int) {
        framePreview.endScrub(revision)
        scrubPlayer.detachSurface()
        mutableScrubReady.value = false
        mutableScrubRendered.value = false
    }

    internal fun cancelFramePreview(revision: Int? = null) {
        framePreview.cancel(revision)
        scrubPlayer.release()
        scrubRevision = null
        mutableScrubReady.value = false
        mutableScrubRendered.value = false
    }

    fun resize(owner: Any, surface: Surface, width: Int, height: Int) {
        if (lease.owner !== owner || lease.output !== surface) return
        outputWidth = width
        outputHeight = height
        manager.setDisplay(surface, width, height)
    }

    fun detach(owner: Any, surface: Surface) {
        if (lease.detach(owner, surface)) {
            interruptBackgroundVideo()
            captureThumbnail = null
            captureAdFrame = null
            adFrameVisible = null
            frameAdScanner.reset()
            manager.setDisplay(null)
        }
    }

    override fun loading() {
        NgVideoPreload.clear()
        onVideoPause()
        recovery.reset()
        ticker?.cancel()
        networkRetry?.cancel()
        url = null
        resetAdTimeline()
        hasPlaybackPosition = false
        manager.releaseMediaPlayer()
        mutableState.update { it.copy(preparing = true, resolvingEpisode = false, prepared = false, ended = false, position = seekOnStart,
            duration = 0, buffering = false, error = null, networkConfirmation = false) }
    }

    fun onEpisodeResolving() {
        interruptBackgroundVideo()
        cancelFramePreview()
        mutableState.update { it.copy(resolvingEpisode = true) }
    }

    fun cancelEpisodeResolution() {
        if (!state.value.resolvingEpisode) return
        VideoPlay.stopLoading(byUser = true)
        loadError("已停止解析")
    }

    override fun loadError(message: String) {
        finishAdPerformance()
        stopCacheFill()
        cancelFramePreview()
        ticker?.cancel()
        networkRetry?.cancel()
        dimensionsForEnhancementRestart = null
        mutableState.update { it.copy(preparing = false, resolvingEpisode = false, error = message) }
    }

    fun preserveVideoDimensionsForEnhancementRestart() {
        val current = state.value
        dimensionsForEnhancementRestart = if (current.width > 0 && current.height > 0) {
            Triple(current.width, current.height, current.rotation)
        } else null
    }

    override fun setUp(url: String?, cache: Boolean, cachePath: File?, title: String?): Boolean {
        recovery.reset()
        networkRetry?.cancel()
        ticker?.cancel()
        dimensionFallback?.cancel()
        hasPlaybackPosition = false
        finishAdPerformance()
        manager.releaseMediaPlayer()
        this.url = url
        resetAdTimeline()
        this.cache = cache
        this.cachePath = cachePath
        val dimensions = dimensionsForEnhancementRestart.also { dimensionsForEnhancementRestart = null }
        mutableState.value = VideoPlaybackState(title = title.orEmpty(), speed = selectedSpeed,
            position = seekOnStart, width = dimensions?.first ?: 0, height = dimensions?.second ?: 0,
            rotation = dimensions?.third ?: 0, mediaRevision = state.value.mediaRevision + 1, detectAds = detectionEnabled, previewAds = previewEnabled)
        if (!url.isNullOrBlank() && (url.startsWith('/') || Uri.parse(url).scheme in setOf("file", "content"))) {
            fetchLocalVideoDimensions(url, state.value.mediaRevision)
        }
        return !url.isNullOrBlank()
    }

    private fun fetchLocalVideoDimensions(url: String, revision: Int) {
        dimensionFallback = scope.launch(Dispatchers.IO) {
            delay(1500)
            if (state.value.mediaRevision != revision || state.value.width > 0 && state.value.height > 0) return@launch
            val retriever = MediaMetadataRetriever()
            try {
                val uri = Uri.parse(url)
                if (uri.scheme == null) retriever.setDataSource(url) else retriever.setDataSource(appCtx, uri)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()?.let { ((it % 360) + 360) % 360 } ?: 0
                if (width <= 0 || height <= 0) return@launch
                withContext(Dispatchers.Main.immediate) {
                    mutableState.update { current ->
                        if (current.mediaRevision != revision || current.width > 0 && current.height > 0) {
                            current
                        } else {
                            current.copy(width = width, height = height, rotation = rotation)
                        }
                    }
                    if (state.value.mediaRevision == revision && state.value.width > 0 && state.value.height > 0) {
                        VideoPlay.isPortraitVideo = state.value.aspect < 1f / 1.2f
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Decoder callbacks remain the primary source when metadata probing is unavailable.
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun startPlayLogic() {
        val url = url ?: return
        resetAdTimeline()
        playWhenReady = true
        recovery.restarted()
        ticker?.cancel()
        networkRetry?.cancel()
        manager.setListener(this)
        audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        mutableState.update { it.copy(preparing = true, error = null) }
        startAdPerformance()
        try {
            manager.setAdSampling(state.value.detectAds && state.value.previewAds)
            manager.prepare(url, mapHeadData, false, selectedSpeed, cache, cachePath, seekOnStart, playWhenReady)
            startTicker()
        } catch (error: Exception) {
            manager.releaseMediaPlayer()
            loadError("播放器初始化失败：${error.localizedMessage.orEmpty()}")
        }
    }

    override fun onPrepared() {
        seekOnStart = 0
        hasPlaybackPosition = true
        if (VideoPlay.framePreviewEnabled && manager.canSeek && !manager.isLive && manager.duration > 0) {
            openFramePreview(manager.duration)
            val revision = state.value.mediaRevision
            manager.scrubConfig()?.let { config ->
                scrubPlayer.configure(revision, config.key, config.item, config.factory)
                scrubPlayer.seekParameters(SeekParameters.EXACT)
                scrubRevision = revision
            }
        }
        onVideoSizeChanged(state.value.rotation)
        mutableState.update { it.copy(preparing = false, prepared = true, playing = playWhenReady, ended = false,
            duration = manager.duration.coerceAtLeast(0), error = null) }
        loadCachedAdSegments()
    }

    @Suppress("DEPRECATION")
    internal fun adoptPrepared(prepared: Media3VideoEngine, address: String, title: String) {
        finishAdPerformance()
        ticker?.cancel()
        networkRetry?.cancel()
        dimensionFallback?.cancel()
        recovery.reset()
        manager.setListener(null)
        manager.pause()
        manager.setDisplay(null)
        manager.releaseMediaPlayer()
        manager = prepared
        url = address
        cache = true
        cachePath = null
        seekOnStart = 0
        playWhenReady = VideoPlay.autoPlay
        hasPlaybackPosition = prepared.ready
        resetAdTimeline()
        mutableState.value = VideoPlaybackState(title = title, preparing = !prepared.ready,
            position = 0, speed = selectedSpeed, mediaRevision = state.value.mediaRevision + 1, detectAds = detectionEnabled, previewAds = previewEnabled)
        startAdPerformance(alreadyLoaded = true)
        prepared.setDisplay(lease.output, outputWidth, outputHeight)
        if (playWhenReady) audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        prepared.setAdSampling(state.value.detectAds && state.value.previewAds)
        prepared.activate(this, selectedSpeed, playWhenReady)
        onTimelineChanged()
        loadCachedAdSegments()
        startTicker()
    }

    private fun openFramePreview(duration: Long) {
        if (framePreview.hasMedia) return
        val address = url ?: return
        framePreview.open(address, mapHeadData.orEmpty(), duration,
            diskCacheKey = manager.diskCacheKey,
            thumbnails = NgVideoBridge.currentRequest()?.takeIf { it.url == address }?.thumbnails,
            loadThumbnails = NgVideoBridge.thumbnailLoader(address, duration))
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                adPerformance?.report()
                val canStartBackground = updateBackgroundVideo()
                validateAdPreviewIdentity()
                if (!maybeSkipAd()) {
                    inspectAdFrame()
                    inspectPlaybackSamples()
                    if (canStartBackground && !NgVideoPreload.hasBackgroundWork) {
                        if (!adScanBusy && !updateCacheFill()) {
                            inspectUpcomingAds()
                            if (!adScanBusy) NgVideoPreload.update()
                        }
                    }
                }
                mutableState.update { if (it.ended || !it.prepared) it else it.copy(position = manager.currentPosition.coerceAtLeast(0),
                    duration = manager.duration.coerceAtLeast(0), buffered = manager.bufferedPercentage) }
                val current = state.value
                if (cacheFillJob?.isCompleted == false && !canFillCache()) stopCacheFill()
                val capture = captureThumbnail
                if (VideoPlay.framePreviewEnabled && firstFrameRendered && current.duration > 0 &&
                    current.prepared && !current.buffering && !current.resolvingEpisode &&
                    current.error == null && manager.canSeek && !manager.isLive &&
                    adFrameVisible?.invoke() == true
                ) {
                    openFramePreview(current.duration)
                    if (capture != null && manager.isPlaying) {
                        framePreview.sample(current.position.coerceAtMost(current.duration - 1), capture)
                    }
                    framePreview.fill(current.duration, manager.timelineSegments(), manager.hlsDiskCache)
                    if (!playWhenReady && !manager.warming && !NgVideoPreload.hasBackgroundWork &&
                        previewJob?.isActive != true && adLearningJob?.isActive != true
                    ) framePreview.prefetchSource() else framePreview.stopPrefetch()
                } else framePreview.stopPrefetch()
                if (!current.ended && recovery.stalled(SystemClock.elapsedRealtime(), current.position,
                        manager.bufferedPosition, current.preparing || current.buffering,
                        manager.isPlaying, playWhenReady)) {
                    if (!recoverPlayback("缓冲超时")) failPlayback("视频缓冲超时，请重试或切换线路")
                    return@launch
                }
                delay(500)
            }
        }
    }

    fun toggle() {
        if (state.value.playing) onVideoPause()
        else if (!state.value.prepared && url?.startsWith("http", true) == true &&
            !isWifiConnected()) {
            mutableState.update { it.copy(networkConfirmation = true) }
        } else onVideoResume()
    }
    fun confirmNetwork(play: Boolean) {
        mutableState.update { it.copy(networkConfirmation = false) }
        if (play) onVideoResume()
    }
    override fun onVideoPause() {
        interruptBackgroundVideo(cancelLearning = adLearningScanning)
        frameAdScanner.reset()
        NgVideoPreload.clear()
        playWhenReady = false
        val pendingRetry = networkRetry?.isActive == true
        networkRetry?.cancel()
        recovery.restarted()
        manager.pause()
        mutableState.update { it.copy(playing = false,
            preparing = if (pendingRetry) false else it.preparing,
            buffering = if (pendingRetry) false else it.buffering) }
    }
    override fun onVideoResume() = onVideoResume(false)
    override fun onVideoResume(seek: Boolean) {
        framePreview.stopPrefetch()
        stablePlaybackSince = null
        playWhenReady = true
        if (state.value.error != null) recovery.reset()
        recovery.restarted()
        if (state.value.ended || state.value.duration > 0 && state.value.position >= state.value.duration) {
            adTimeline.reset()
            skippedSuspicions.clear()
            seekTo(0)
        }
        if (!state.value.prepared) {
            if (url == null && state.value.error != null) {
                retry()
                return
            }
            startPlayLogic()
            return
        }
        @Suppress("DEPRECATION")
        audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        manager.start()
        mutableState.update { it.copy(playing = true) }
    }
    fun seekTo(position: Long) {
        cancelFramePreview()
        seekTo(position, exact = false)
    }

    private fun seekTo(position: Long, exact: Boolean) {
        framePreview.stopPrefetch()
        interruptBackgroundVideo(cancelLearning = adLearningScanning)
        frameAdScanner.reset()
        playbackPictures = emptyList()
        clearAdSkipNotice()
        setSuspectedAd(null)
        recovery.restarted()
        val target = if (state.value.duration > 0) position.coerceIn(0, state.value.duration) else position.coerceAtLeast(0)
        if (state.value.prepared) manager.seekTo(target, exact) else seekOnStart = target
        mutableState.update { it.copy(position = target, ended = false, seekRevision = it.seekRevision + 1) }
    }

    private fun startAdPerformance(alreadyLoaded: Boolean = false) {
        if (!AppConfig.recordLog) return
        val engine = manager
        adPerformance = VideoAdPerformance(state.value.previewAds, { engine.playbackNetworkBytes },
            if (alreadyLoaded) engine.playbackNetworkBytes else 0L)
    }

    private fun finishAdPerformance() {
        adPerformance?.report(force = true)
        adPerformance = null
    }

    private fun canFillCache(): Boolean {
        val current = state.value
        val headroom = bufferAheadMs()
        return isWifiConnected() && !connectivity.isActiveNetworkMetered &&
            lease.output != null && VideoPlay.framePreviewEnabled &&
            current.prepared && current.error == null && manager.canSeek && !manager.warming &&
            !backgroundVideoBlocked(headroom) && headroom >= 30_000
    }

    private fun updateCacheFill(): Boolean {
        if (cacheFillJob?.isCompleted == false) return true
        val specs = manager.hlsDiskCache?.resources
        val progressive = manager.progressiveCacheUri?.let { uri ->
            manager.diskCacheKey?.let { key -> DataSpec.Builder().setUri(uri).setKey(key).build() }
        }
        val now = SystemClock.elapsedRealtime()
        if (progressive == null && (specs == null || cacheFillHlsIndex >= specs.size) ||
            cacheFillFailures >= 3 || now < cacheFillNextAt || !canFillCache()
        ) return false
        cacheFillNextAt = now + 4_000
        val transfer = VideoDiskCache.FillTransfer(okHttpClient, mapHeadData.orEmpty().toMap())
        val startIndex = cacheFillHlsIndex
        cacheFillTransfer = transfer
        cacheFillJob = scope.launch {
            try {
                val (index, written) = withContext(cacheFillWorker) {
                    var index = startIndex
                    val range = if (progressive != null) VideoDiskCache.nextRange(progressive, false) else {
                        val resources = checkNotNull(specs)
                        var missing: DataSpec? = null
                        while (index < resources.size && missing == null) {
                            ensureActive()
                            missing = VideoDiskCache.nextRange(resources[index], true)
                            if (missing == null) index++
                        }
                        missing
                    }
                    ensureActive()
                    val success = try {
                        range?.let(transfer::write)
                    } catch (_: IOException) {
                        VideoDiskCache.FillResult.FAILED
                    }
                    index to success
                }
                if (cacheFillHlsIndex != index) cacheFillFailures = 0
                cacheFillHlsIndex = index
                when (written) {
                    VideoDiskCache.FillResult.PROGRESSED -> cacheFillFailures = 0
                    VideoDiskCache.FillResult.FAILED -> {
                        cacheFillFailures++
                        if (progressive == null && cacheFillFailures >= 3) {
                            cacheFillHlsIndex++
                            cacheFillFailures = 0
                        }
                        cacheFillNextAt = SystemClock.elapsedRealtime() + 15_000
                    }
                    VideoDiskCache.FillResult.DEFERRED, null -> {
                        cacheFillNextAt = SystemClock.elapsedRealtime() + 15_000
                    }
                }
            } finally {
                if (cacheFillTransfer === transfer) cacheFillTransfer = null
            }
        }
        return true
    }

    private fun stopCacheFill() {
        cacheFillJob?.cancel()
        cacheFillTransfer?.cancel()
    }

    private fun resetAdTimeline() {
        stopCacheFill()
        cacheFillFailures = 0
        cacheFillHlsIndex = 0
        cacheFillNextAt = 0
        finishAdPerformance()
        adLearningJob?.cancel()
        framePreview.clear()
        clearAdPreview()
        clearPlaybackSamples()
        firstFrameRendered = false
        stablePlaybackSince = null
        contentSkipUndone = false
        clearAdSkipNotice()
        skipSeekTarget = null
        frameAdScanner.reset()
        resetCopyAd()
        manualAds = emptyList()
        frameAds = emptyList()
        cachedAdSegments = emptyList()
        hlsAdJob?.cancel()
        hlsAdPlaylist = null
        hlsAdSession = null
        hlsAdResults.clear()
        detectedAds = HlsAdBreaks()
        skippedSuspicions.clear()
        suspectedAd = null
        rebuildAdTimeline()
        adTimeline.reset()
        mutableState.update { it.copy(manualAdCount = 0, adMarkStart = null, canSkipSuspectedAd = false) }
    }

    private fun rebuildAdTimeline() {
        adTimeline.replace(manualAds + detectedAds.confirmed + frameAds + previewMatches + playbackMatches + cachedAdSegments)
    }

    private fun validateAdPreviewIdentity() {
        if (previewIdentity != null && previewIdentity != manager.adPreviewMedia()?.identity) clearAdPreview()
    }

    override fun onTimelineChanged() {
        validateAdPreviewIdentity()
        val session = manager.adSession
        val snapshot = if (canScanHls()) manager.hlsAdPlaylist() else null
        if (session === hlsAdSession && snapshot === hlsAdPlaylist) return
        hlsAdJob?.cancel()
        if (session !== hlsAdSession) {
            hlsAdSession = session
            hlsAdResults.clear()
        }
        hlsAdPlaylist = snapshot
        clearPlaybackSamples()
        rebuildAdTimeline()
        val cached = snapshot?.let(hlsAdResults::get)
        updateHlsAds(cached ?: HlsAdBreaks())
        if (snapshot != null && cached == null) {
            hlsAdJob = scope.launch {
                val result = withContext(Dispatchers.Default) { snapshot.detectAds() }
                if (manager.adSession !== session || hlsAdPlaylist !== snapshot) return@launch
                if (hlsAdResults.size == 4) hlsAdResults.remove(hlsAdResults.keys.first())
                hlsAdResults[snapshot] = result
                updateHlsAds(result)
            }
        }
    }

    private fun updateHlsAds(result: HlsAdBreaks) {
        if (result == detectedAds) return
        detectedAds = result
        adPerformance?.detected("hls", result.confirmed.size)
        rebuildAdTimeline()
        setSuspectedAd(null)
    }

    fun setAdDetection(enabled: Boolean) {
        adPreferences.edit().putBoolean("detect_hls", enabled).apply()
        mutableState.update { it.copy(detectAds = enabled) }
        manager.setAdSampling(enabled && state.value.previewAds)
        if (!enabled) {
            adLearningJob?.cancel()
            clearPlaybackSamples()
            clearAdPreview()
            frameAdScanner.reset()
            resetCopyAd()
            frameAds = emptyList()
            previewMatches = emptyList()
            playbackMatches = emptyList()
            previewSuspicions = emptyList()
            playbackSuspicions = emptyList()
            setSuspectedAd(null)
        } else {
            loadCachedAdSegments()
        }
        rebuildAdTimeline()
        onTimelineChanged()
    }

    fun setAdPreview(enabled: Boolean) {
        adPreferences.edit().putBoolean("preview_content", enabled).apply()
        mutableState.update { it.copy(previewAds = enabled) }
        manager.setAdSampling(enabled && state.value.detectAds)
        if (!enabled) {
            adLearningJob?.cancel()
            clearPlaybackSamples()
            clearAdPreview()
            previewMatches = emptyList()
            playbackMatches = emptyList()
            rebuildAdTimeline()
            setSuspectedAd(null)
        }
    }

    /** 切换检测灵敏度：0=保守 1=标准 2=激进。即时作用于倒计时采样与配对。 */
    fun setAdSensitivity(level: Int) {
        val normalized = level.coerceIn(0, 2)
        adPreferences.edit().putInt("sensitivity", normalized).apply()
        frameAdScanner.configure(AdDetectionParams.forLevel(normalized))
        mutableState.update { it.copy(adSensitivity = normalized) }
    }

    fun clearLearnedAds() {
        adLearningJob?.cancel()
        adTemplates.clear()
        adSkipCache.clear()
        persistSkipCache()
        sharedAdCache.clear()
        persistSharedAdCache()
        cachedAdSegments = emptyList()
        copySignatureKeys = emptySet()
        clearPlaybackSamples()
        clearAdPreview()
        rebuildAdTimeline()
    }

    private fun clearAdPreview(resetOpening: Boolean = true) {
        previewJob?.cancel()
        previewIdentity = null
        if (resetOpening) {
            openingAudioScanned = false
            openingAudioRetryAt = 0L
        }
        previewCoveredUntil = 0L
        previewNextAttempt = 0L
        previewAudioOnly = false
        previewMatches = emptyList()
        previewSuspicions = emptyList()
        previewAudio = emptyMap()
        previewPictures = emptyList()
        rebuildAdTimeline()
        setSuspectedAd(null)
    }

    private fun clearPlaybackSamples() {
        playbackMatchJob?.cancel()
        playbackAudioVersion = -1L
        playbackMatchAt = 0L
        playbackMatches = emptyList()
        playbackSuspicions = emptyList()
        playbackPictures = emptyList()
        analyzedPictures = emptyList()
    }

    private fun inspectPlaybackSamples() {
        if (!state.value.previewAds || !canInspectAdFrame() || playbackMatchJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now < playbackMatchAt) return
        playbackMatchAt = now + 2_000
        val templates = if (contentSkipUndone) emptyList() else adTemplates.read(currentSourceKey)
        val pictures = playbackPictures
        if (templates.isEmpty() && pictures.size < 2) return
        val versionToSkip = if (pictures === analyzedPictures) playbackAudioVersion else -1L
        val (version, samples) = manager.adAudioSnapshot(versionToSkip) ?: return
        playbackAudioVersion = version
        analyzedPictures = pictures
        val session = manager.adSession ?: return
        val playlist = hlsAdPlaylist
        val position = manager.currentPosition
        playbackMatchJob = scope.launch {
            val (matches, candidates) = withContext(Dispatchers.Default) {
                val oldest = position - ContentAdDetector.MAX_AD_MS - 2_000
                val audio = samples.filterKeys { it in oldest..(position + 2_000) }
                val recentPictures = pictures.filter { it.positionMs in oldest..position }.sortedBy { it.positionMs }
                ContentAdDetector.match(templates, audio) to ContentAdDetector.suggest(recentPictures, audio)
            }
            if (manager.adSession !== session || hlsAdPlaylist !== playlist ||
                !state.value.previewAds || !state.value.detectAds) return@launch
            if (candidates.isNotEmpty()) {
                playbackSuspicions = mergeAdSegments(playbackSuspicions + candidates).takeLast(32)
            }
            if (!contentSkipUndone && matches.isNotEmpty()) {
                val previousMatches = playbackMatches
                playbackMatches = mergeAdSegments(previousMatches + matches).takeLast(32)
                if (playbackMatches != previousMatches) adPerformance?.detected("pcm", matches.size)
                rebuildAdTimeline()
                if (canInspectAdFrame()) maybeSkipAd()
            }
        }
    }

    private fun inspectUpcomingAds() {
        if (!state.value.previewAds || !canInspectAdFrame() || adScanBusy || adFrameVisible?.invoke() != true) return
        if (inspectOpeningAudio()) return
        val now = SystemClock.elapsedRealtime()
        if (now < previewNextAttempt) return
        val position = manager.currentPosition
        val media = manager.adPreviewMedia() ?: return
        if (previewCoveredUntil - position > 55_000 || previewIdentity != media.identity) {
            clearAdPreview(resetOpening = previewIdentity != media.identity && previewIdentity != null)
            previewIdentity = media.identity
        }
        val requested = VideoAdPreview.forwardWindow(position, manager.bufferedPosition, manager.duration, previewCoveredUntil)
            ?: return
        val cacheOnly = media.hasSegmentCache
        val window = if (cacheOnly) media.cachedWindow(requested, VideoAdPreview.MIN_FORWARD_WINDOW_MS, allowLaterStart = true) ?: run {
            previewNextAttempt = now + 5_000
            return
        } else requested
        val templates = adTemplates.read(currentSourceKey)
        val session = manager.adSession
        val picture = !previewAudioOnly
        previewJob = scope.launch {
            val samples = adPreview.scanForward(media, window, picture = picture, cacheOnly = cacheOnly)
            if (!isActive || manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity) return@launch
            if (samples == null) {
                val retryAudio = picture && templates.isNotEmpty()
                if (retryAudio) previewAudioOnly = true
                previewNextAttempt = SystemClock.elapsedRealtime() + if (retryAudio) 5_000L else 45_000L
                return@launch
            }
            val oldest = (manager.currentPosition - ContentAdDetector.MAX_AD_MS - 2_000).coerceAtLeast(0)
            val audio = (previewAudio + samples.audio).filterKeys { it >= oldest }
            val pictures = (previewPictures + samples.pictures).filter { it.positionMs >= oldest }
                .distinctBy { it.positionMs / 240 }.sortedBy { it.positionMs }
            val playedAudio = manager.adAudioSnapshot()?.second.orEmpty()
            val playedPictures = playbackPictures
            val (matches, candidates) = withContext(Dispatchers.Default) {
                val combinedAudio = playedAudio.filterKeys { it >= oldest } + audio
                val combinedPictures = (pictures + playedPictures.filter { it.positionMs >= oldest })
                    .distinctBy { it.positionMs / 240 }.sortedBy { it.positionMs }
                ContentAdDetector.match(templates, combinedAudio) to ContentAdDetector.suggest(combinedPictures, combinedAudio)
            }
            if (manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity) return@launch
            previewNextAttempt = SystemClock.elapsedRealtime() + 5_000
            previewCoveredUntil = window.endMs
            adPerformance?.detected("forward", matches.size)
            previewAudio = audio
            previewPictures = pictures
            previewMatches = if (contentSkipUndone) emptyList() else mergeAdSegments(
                previewMatches.filter { it.endMs >= oldest } + matches,
            )
            previewSuspicions = candidates.filter { candidate -> previewMatches.none {
                it.startMs < candidate.endMs && candidate.startMs < it.endMs
            } }
            rebuildAdTimeline()
        }
    }

    private fun inspectOpeningAudio(): Boolean {
        if (openingAudioScanned || contentSkipUndone || SystemClock.elapsedRealtime() < openingAudioRetryAt) return false
        val templates = adTemplates.read(currentSourceKey)
        if (templates.isEmpty()) return false
        val media = manager.adPreviewMedia() ?: return false
        val longest = templates.maxOf { it.size } * ContentAdDetector.AUDIO_STEP_MS
        val end = minOf(longest + 3_000, ContentAdDetector.MAX_AD_MS, manager.duration)
        if (manager.currentPosition >= end || playbackMatches.any { it.startMs < end }) {
            openingAudioScanned = true
            return false
        }
        if (manager.bufferedPosition < end) return false
        val session = manager.adSession
        previewIdentity = media.identity
        previewJob = scope.launch {
            val window = AdSegment(0, end)
            val samples = withTimeoutOrNull(30_000) {
                val cacheOnly = media.cachedWindow(window, end) != null
                adPreview.scanOpeningAudio(media, window, templates, cacheOnly = cacheOnly)
            }
            if (samples == null) {
                openingAudioScanned = false
                openingAudioRetryAt = SystemClock.elapsedRealtime() + 45_000
                return@launch
            }
            if (manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity || contentSkipUndone) {
                openingAudioScanned = false
                return@launch
            }
            openingAudioScanned = true
            previewAudio = samples.audio + previewAudio
            previewMatches = mergeAdSegments(previewMatches + samples.matches)
            rebuildAdTimeline()
            adPerformance?.detected("opening", samples.matches.size)
            if (samples.matches.isNotEmpty()) maybeSkipAd()
        }
        return true
    }

    private fun learnAdAudio(segment: AdSegment): String {
        val marked = "已标记广告位置，本次播放将跳过"
        if (!state.value.detectAds || !state.value.previewAds) {
            return "$marked。开启预扫内嵌广告后可学习声音"
        }
        val length = segment.endMs - segment.startMs
        if (length !in 5_000..ContentAdDetector.MAX_AD_MS) {
            return "$marked。声音学习支持 5–45 秒的片段"
        }
        val media = manager.adPreviewMedia()
        val played = manager.adAudioSnapshot()?.second.orEmpty()
        val scanned = if (media != null && previewIdentity == media.identity) previewAudio else emptyMap()
        val cached = ContentAdDetector.learn(segment, scanned + played)
        if (cached != null) {
            adTemplates.add(cached, currentSourceKey)
            return "$marked，已保存广告声音样本"
        }
        if (media == null) return "$marked。尚未播放完整片段，此片源不支持后台补采"
        if (adLearningJob?.isCompleted == false) return "$marked。已有声音学习任务在处理"
        val readyToScan = canStartBackgroundVideo()
        previewJob?.cancel()
        NgVideoPreload.suspendBackground()
        val window = AdSegment((segment.startMs - 500).coerceAtLeast(0), minOf(manager.duration, segment.endMs + 500))
        val session = manager.adSession
        adLearningJob = scope.launch {
            val template = try {
                withTimeout(60_000.milliseconds) {
                    previewJob?.join()
                    NgVideoPreload.awaitPendingStop()
                    while (manager.adSession === session && !canStartBackgroundVideo()) delay(500)
                    if (manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity) return@withTimeout null
                    val audio = manager.adAudioSnapshot()?.second.orEmpty()
                    ContentAdDetector.learn(segment, audio)?.let { return@withTimeout it }
                    val cacheOnly = media.cachedWindow(window, window.endMs - window.startMs) != null
                    adLearningScanning = true
                    try {
                        adPreview.learnAudio(media, window, cacheOnly = cacheOnly)
                            ?.let { ContentAdDetector.learn(segment, it.audio) }
                    } finally {
                        adLearningScanning = false
                    }
                }
            } catch (_: TimeoutCancellationException) {
                AppLog.put("广告声音学习超时，样本未保存", toast = true)
                return@launch
            }
            if (manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity) {
                AppLog.put("片源已变化，广告声音样本未保存", toast = true)
                return@launch
            }
            if (template == null) {
                AppLog.put("广告音频缺少足够的声音特征，样本未保存", toast = true)
            } else {
                adTemplates.add(template, currentSourceKey)
                AppLog.put("已保存广告声音样本，后续播放可自动匹配", toast = true)
            }
        }
        return if (readyToScan) "$marked。正在学习广告声音" else "$marked。播放稳定后补采广告声音"
    }

    private fun inspectAdFrame() {
        val capture = captureAdFrame ?: return
        if (!canCaptureAdFrame() || adFrameVisible?.invoke() != true) {
            frameAdScanner.suspendSampling()
            return
        }
        val position = manager.currentPosition
        val duration = manager.duration
        if (frameAds.any { position >= it.startMs && position < it.endMs }) return
        val collectPictures = state.value.previewAds || pendingCopySkip || copySuspicions.isNotEmpty()
        val onPicture: ((ContentAdDetector.Picture) -> Unit)? = if (collectPictures) { picture ->
            playbackPictures = (playbackPictures.filter { it.positionMs != picture.positionMs } + picture).takeLast(120)
        } else null
        frameAdScanner.inspect(position, duration, capture, onPicture,
            onAd = onAd@{ segment ->
                if (!canCaptureAdFrame() || adFrameVisible?.invoke() != true ||
                    manager.currentPosition !in segment.startMs until segment.endMs) return@onAd
                frameAds = mergeAdSegments(frameAds + segment)
                adPerformance?.detected("ocr", 1)
                rebuildAdTimeline()
            },
            onCopyAd = onCopyAd@{ segment, keys ->
                if (!canCaptureAdFrame() || adFrameVisible?.invoke() != true) return@onCopyAd
                val start = segment.startMs
                if (keys.isNotEmpty()) copySignatureKeys = keys
                if (copyEndStart != null && copyEndStart != start) clearCopyEnd()
                val position = manager.currentPosition
                val shared = sharedAdCache.findMatch(keys, System.currentTimeMillis())
                if (shared != null) {
                    val end = start + shared.durationMs
                    if (end > position && end <= manager.duration) {
                        val confirmed = adTimeline.peekSegmentAt(position)
                        if (confirmed != null) {
                            adPerformance?.detected("confirmed-priority", 1)
                            maybeSkipAd()
                            return@onCopyAd
                        }
                        copyEndStart = start
                        copyAdEnd = end
                        copyLowerBound = null
                        copyLowerBoundStart = null
                        copySuspicions = listOf(AdSegment(start, end))
                        rebuildAdTimeline()
                        if (shared.canAutoSkip) {
                            if (skipDecisionBlocked()) return@onCopyAd
                            skippedSuspicions += AdSegment(start, end)
                            lastSkippedSignature = keys
                            adPerformance?.detected("shared-ad-auto-skip", 1)
                            skipAd(AdSegment(start, end), position)
                        } else {
                            adPerformance?.detected("shared-ad-hit", 1)
                            maybeSkipAd()
                        }
                        return@onCopyAd
                    }
                }
                val stale = preciseCopyEnd(start)
                if (stale != null && stale <= position + 1_000L) {
                    adPerformance?.detected("copy-end-stale", 1)
                    clearCopyEnd()
                }
                val precise = preciseCopyEnd(start)
                if (precise != null && precise > position) {
                    copySuspicions = listOf(AdSegment(start, precise))
                } else {
                    copySuspicions = listOf(segment)
                    refineCopyAdEnd(start)
                }
                maybeSkipAd()
            },
            onCopyAdEnd = onCopyAdEnd@{ end ->
                val start = copySuspicions.firstOrNull()?.startMs ?: return@onCopyAdEnd
                if (end <= start) return@onCopyAdEnd
                scope.launch {
                    val session = manager.adSession
                    val audio = manager.adAudioSnapshot()?.second.orEmpty()
                    val pictures = playbackPictures
                    val visualEnd = withContext(Dispatchers.Default) {
                        ContentAdDetector.findAdEnd(start, pictures, audio, hintMs = end)
                    }
                    if (manager.adSession !== session) return@launch
                    copyLowerBoundStart = start
                    copyLowerBound = end
                    val confirmed = visualEnd?.let { ContentAdDetector.reconcileEnd(it, end) }
                        ?: if (copyEndStart == start) ContentAdDetector.reconcileEnd(copyAdEnd, end) else null
                    if (confirmed == null || confirmed <= start) {
                        if (copyEndStart == start) {
                            copyEndStart = null
                            copyAdEnd = null
                        }
                        val uiEnd = minOf(start + ContentAdDetector.MAX_AD_MS, manager.duration)
                        if (uiEnd > start) copySuspicions = listOf(AdSegment(start, uiEnd))
                        adPerformance?.detected("copy-lower-bound", 1)
                        if (pendingCopySkip && pendingCopyStart == start) armCopySkipWatchdog(start)
                        refineCopyAdEnd(start)
                        maybeSkipAd()
                        return@launch
                    }
                    copyAdEnd = confirmed
                    copyEndStart = start
                    copySuspicions = listOf(AdSegment(start, confirmed))
                    adPerformance?.detected("copy-observed-end", 1)
                    rebuildAdTimeline()
                    finishCopySkip(start, confirmed)
                    maybeSkipAd()
                }
            },
            onCopyAdCancel = {
                clearCopyEnd()
                copySuspicions = emptyList()
                copySignatureKeys = emptySet()
                clearPendingCopySkip()
                setSuspectedAd(null)
                adPerformance?.detected("copy-watermark-cancel", 1)
            },
        )
    }

    /**
     * 只返回强终点；文案消失时间仅用于否决早于它的视觉边界，绝不能单独成为终点。
     * 这修复了「24s 文案消失但后面仍是无切镜视频广告」被误跳到 24s 的问题。
     */
    private fun preciseCopyEnd(startMs: Long): Long? =
        if (copyEndStart == startMs) ContentAdDetector.reconcileEnd(copyAdEnd, copyLowerBound) else null

    /** 只有视觉转场/预扫/缓存给出的终点算强证据；纯文案消失需要继续等视觉确认。 */
    private fun strongCopyEnd(startMs: Long): Long? =
        if (copyEndStart == startMs) copyAdEnd else null

    private fun clearCopyEnd() {
        copyBoundaryJob?.cancel()
        copyBoundaryJob = null
        copyEndStart = null
        copyAdEnd = null
        copyLowerBound = null
        copyLowerBoundStart = null
    }

    /**
     * 文案命中后定位广告真正的结束边界。优先用实时 OCR 的「文案消失」信号；
     * 没有时在后台用第二播放器快进扫描画面，找黑场转场或静态广告图→正片的切换。
     */
    private fun refineCopyAdEnd(startMs: Long) {
        if (copyBoundaryJob?.isActive == true) return
        if (copyEndStart == startMs && copyAdEnd != null) return
        val media = manager.adPreviewMedia() ?: return
        val session = manager.adSession
        val cacheOnly = media.hasSegmentCache
        val end = minOf(startMs + ContentAdDetector.MAX_AD_MS, manager.duration)
        if (end - startMs < 6_000L) return
        copyBoundaryJob = scope.launch {
            val hint = if (copyLowerBoundStart == startMs) copyLowerBound else null
            val result = adPreview.scanForward(media, AdSegment(startMs, end), picture = true, cacheOnly = cacheOnly)
            if (!isActive || manager.adSession !== session || (copyEndStart != null && copyAdEnd != null)) {
                settleCopyEndFailure(startMs)
                return@launch
            }
            if (result == null) {
                adPerformance?.detected("copy-end-fail", 1)
                settleCopyEndFailure(startMs)
                return@launch
            }
            val visualEnd = withContext(Dispatchers.Default) {
                ContentAdDetector.findAdEnd(startMs, result.pictures, result.audio, hintMs = hint)
            }
            if (!isActive || manager.adSession !== session || (copyEndStart != null && copyAdEnd != null)) {
                settleCopyEndFailure(startMs)
                return@launch
            }
            if (visualEnd == null) {
                settleCopyEndFailure(startMs)
                return@launch
            }
            val merged = ContentAdDetector.reconcileEnd(visualEnd, hint)
            if (merged == null) {
                settleCopyEndFailure(startMs)
                return@launch
            }
            copyAdEnd = merged
            copyEndStart = startMs
            copySuspicions = listOf(AdSegment(startMs, merged))
            adPerformance?.detected("copy-end", 1)
            rebuildAdTimeline()
            finishCopySkip(startMs, merged)
            maybeSkipAd()
        }
    }

    /**
     * 预扫没能定位终点：不假装成功跳到临时尾巴（那正是「跳完还在广告里」的根因）。
     * 保留挂起状态，交给挂起轮询继续找精确终点。
     */
    private fun settleCopyEndFailure(startMs: Long) {
        if (!pendingCopySkip || pendingCopyStart != startMs) return
        armCopySkipWatchdog(startMs)
    }

    /**
     * 挂起跳过：找精确终点（预扫/实时画面/缓存/文案下界）一次性跳到正片。
     *
     * 提示的生命周期由两条独立保险控制，任何一条命中都立即收起，绝不挂在正片上：
     * 1. 广告其实已经播过去了（当前位置越过终点或文案下界）——只收提示，不向前 seek；
     * 2. [SKIP_LOCATE_WALL_TIMEOUT_MS] 挂钟预算耗尽——不管播放位置是否推进都收提示。
     * 这样即使广告和正片之间没有黑屏转场、终点找不到，也不会出现「正片出来了还在转圈」。
     */
    private fun armCopySkipWatchdog(startMs: Long) {
        if (copySkipWatchdog?.isActive == true) return
        val session = manager.adSession
        val wallDeadline = SystemClock.elapsedRealtime() + SKIP_LOCATE_WALL_TIMEOUT_MS
        copySkipWatchdog = scope.launch {
            while (isActive) {
                if (!pendingCopySkip || pendingCopyStart != startMs) return@launch
                if (manager.adSession !== session) {
                    clearPendingCopySkip()
                    return@launch
                }
                val position = manager.currentPosition
                val lowerBound = copyLowerBound?.takeIf { copyLowerBoundStart == startMs }
                val strong = strongCopyEnd(startMs)

                // 保险 1：终点已经播过去、或文案下界已过落版宽限期 → 广告自然结束，只收提示。
                // 文案消失后常有几秒落版，因此下界要加宽限期再判「已播过」；宁可让广告尾巴
                // 自然播完，也不能在正片里还往前 seek 或一直转圈。
                val settledAt = strong?.minus(AD_SETTLED_TAIL_MS)
                    ?: lowerBound?.plus(COPY_END_GRACE_MS)?.minus(AD_SETTLED_TAIL_MS)
                if (settledAt != null && position >= settledAt) {
                    adPerformance?.detected("copy-end-already-passed", 1)
                    clearPendingCopySkip()
                    return@launch
                }
                // 保险 2：挂钟预算耗尽，覆盖暂停/缓冲/拖动导致 position 不推进的情况。
                if (SystemClock.elapsedRealtime() >= wallDeadline) {
                    settleLocateTimeout(startMs, position, lowerBound)
                    return@launch
                }

                if (strong != null && strong > position) {
                    finishCopySkip(startMs, strong)
                    return@launch
                }
                val audio = manager.adAudioSnapshot()?.second.orEmpty()
                val visualEnd = withContext(Dispatchers.Default) {
                    ContentAdDetector.findAdEnd(
                        startMs, playbackPictures, audio,
                        hintMs = if (copyLowerBoundStart == startMs) copyLowerBound else null,
                    )
                }
                if (visualEnd != null && visualEnd - startMs in 5_000..ContentAdDetector.MAX_AD_MS) {
                    val merged = ContentAdDetector.reconcileEnd(visualEnd, lowerBound)
                    if (merged != null) {
                        if (merged > position + AD_SETTLED_TAIL_MS) {
                            copyAdEnd = merged
                            copyEndStart = startMs
                            copySuspicions = listOf(AdSegment(startMs, merged))
                            adPerformance?.detected("copy-watch-end", 1)
                            rebuildAdTimeline()
                            finishCopySkip(startMs, merged)
                        } else {
                            // 找到的终点已经在身后：广告自然播完了，收提示即可。
                            adPerformance?.detected("copy-visual-passed", 1)
                            clearPendingCopySkip()
                        }
                        return@launch
                    }
                }
                if (copyBoundaryJob?.isActive != true) refineCopyAdEnd(startMs)
                delay(300L.milliseconds)
            }
        }
    }

    /** 挂钟预算耗尽：有可信落点且仍在广告内才跳（可撤销），否则只收提示不 seek。 */
    private fun settleLocateTimeout(startMs: Long, position: Long, lowerBound: Long?) {
        if (!pendingCopySkip || pendingCopyStart != startMs) return
        adPerformance?.detected("copy-locate-timeout", 1)
        copyBoundaryJob?.cancel()
        copyBoundaryJob = null
        val target = (copyAdEnd?.takeIf { copyEndStart == startMs }
            ?: lowerBound?.plus(COPY_END_GRACE_MS))
            ?.coerceAtMost(manager.duration)
        clearPendingCopySkip()
        if (target != null && target > position + AD_SETTLED_TAIL_MS) {
            skippedSuspicions += AdSegment(startMs, target)
            skipAd(AdSegment(startMs, target), position, remember = true)
        }
    }

    /** 拿到精确终点后一次性兑现挂起的跳过（若用户已点）。 */
    private fun finishCopySkip(startMs: Long, end: Long) {
        copySkipWatchdog?.cancel()
        copySkipWatchdog = null
        copyBoundaryJob?.cancel()
        copyBoundaryJob = null
        if (!pendingCopySkip || pendingCopyStart != startMs) return
        clearPendingCopySkip()
        val position = manager.currentPosition
        if (position in startMs until end) {
            skippedSuspicions += AdSegment(startMs, end)
            skipAd(AdSegment(startMs, end), position, remember = true)
        }
    }

    private fun resetCopyAd() {
        clearCopyEnd()
        copySkipWatchdog?.cancel()
        copySkipWatchdog = null
        clearPendingCopySkip()
        copySuspicions = emptyList()
        copySignatureKeys = emptySet()
        lastSkippedSignature = emptySet()
    }

    /** 统一清理挂起跳过状态，避免等待框残留或旧 watchdog 二次跳转。 */
    private fun clearPendingCopySkip() {
        pendingCopySkip = false
        pendingCopyStart = null
        mutableState.update { it.copy(adSkipPending = false) }
    }

    /**
     * HLS 标记检测是纯 CPU 解析播放列表，不依赖画面，不应被缓冲/拖动/预览阻断。
     * onTimelineChanged() 只据此决定是否检测；播放状态只影响画面采样那一路。
     */
    private fun canScanHls(): Boolean =
        state.value.detectAds && !url.isNullOrBlank() && manager.duration > 0

    /**
     * 画面采样（OCR / 指纹）门槛。缓冲态允许继续：TextureView 在缓冲时保留最后一帧，
     * 且 AdCountdownDetector 用播放位置而非墙钟计时，重复帧不会误配成递减读数。
     * framePreview 可见时不硬性阻断，只是暂停采样，松手后可立即续采。
     */
    private fun canInspectAdFrame(): Boolean {
        val current = state.value
        return current.detectAds && current.prepared && !current.preparing &&
            !current.resolvingEpisode && firstFrameRendered && current.adMarkStart == null &&
            manager.canSeek && !manager.isLive && manager.duration > 0
    }

    /** 画面是否允许真正抓帧（比 canInspectAdFrame 更严：拖动预览时不抓，避免抓到预览层）。 */
    private fun canCaptureAdFrame(): Boolean =
        canInspectAdFrame() && !framePreview.state.value.visible && state.value.playing

    private val adScanBusy: Boolean
        get() = previewJob?.isCompleted == false || adLearningJob?.isCompleted == false

    private fun bufferAheadMs(): Long =
        AdPreviewPolicy.bufferAheadMs(manager.currentPosition, manager.bufferedPosition, manager.playbackSpeed)

    private fun backgroundVideoBlocked(headroom: Long): Boolean {
        val current = state.value
        return current.preparing || current.resolvingEpisode || framePreview.state.value.visible ||
            current.adMarkStart != null || !firstFrameRendered || !manager.isPlaying ||
            manager.isLive || manager.duration <= 0 || AdPreviewPolicy.shouldCancel(current.buffering, headroom)
    }

    private fun canStartBackgroundVideo(headroom: Long = bufferAheadMs()): Boolean {
        val stableSince = stablePlaybackSince ?: return false
        return !backgroundVideoBlocked(headroom) &&
            AdPreviewPolicy.canStart(SystemClock.elapsedRealtime() - stableSince, headroom)
    }

    private fun updateBackgroundVideo(): Boolean {
        val headroom = bufferAheadMs()
        if (backgroundVideoBlocked(headroom)) {
            interruptBackgroundVideo(coolDown = true, cancelLearning = adLearningScanning)
            return false
        }
        if (stablePlaybackSince == null) stablePlaybackSince = SystemClock.elapsedRealtime()
        return canStartBackgroundVideo(headroom)
    }

    private fun interruptBackgroundVideo(coolDown: Boolean = false, cancelLearning: Boolean = true) {
        stopCacheFill()
        stablePlaybackSince = null
        if (coolDown && previewJob?.isActive == true) {
            val retryAt = SystemClock.elapsedRealtime() + 15_000
            previewNextAttempt = maxOf(previewNextAttempt, retryAt)
            openingAudioRetryAt = maxOf(openingAudioRetryAt, retryAt)
        }
        previewJob?.cancel()
        if (cancelLearning) adLearningJob?.cancel()
        NgVideoPreload.suspendBackground()
    }

    fun markAdBoundary(): String {
        if (url.isNullOrBlank()) return "请先打开要标记的视频"
        val duration = manager.duration
        if (!state.value.prepared || !manager.canSeek || manager.isLive || duration <= 0) return "仅可标记已加载的点播视频"
        val position = manager.currentPosition.coerceIn(0, duration)
        val start = state.value.adMarkStart
        if (start == null) {
            interruptBackgroundVideo()
            frameAdScanner.reset()
            mutableState.update { it.copy(adMarkStart = position) }
            return "已标记广告开始，拖动进度条后再标记结束"
        }
        if (position <= start) return "广告结束时间必须晚于开始时间"
        if (start == 0L && position == duration) return "请选择广告片段范围"
        val segments = mergeAdSegments(manualAds + AdSegment(start, position))
        manualAds = segments
        rebuildAdTimeline()
        mutableState.update { it.copy(adMarkStart = null, manualAdCount = segments.size) }
        return learnAdAudio(AdSegment(start, position))
    }

    fun cancelAdMark() {
        mutableState.update { it.copy(adMarkStart = null) }
    }

    fun removeManualAds() {
        manualAds = emptyList()
        rebuildAdTimeline()
        mutableState.update { it.copy(adMarkStart = null, manualAdCount = 0) }
    }

    private fun maybeSkipAd(): Boolean {
        val autoDetectOff = !state.value.detectAds
        if (autoDetectOff) setSuspectedAd(null)
        if (!state.value.prepared || !manager.canSeek || manager.isLive || manager.duration <= 0) {
            setSuspectedAd(null)
            return false
        }
        if (skipDecisionBlocked()) {
            setSuspectedAd(null)
            return false
        }
        val position = manager.currentPosition
        if (manager.isPlaying && state.value.adMarkStart == null) {
            val segment = adTimeline.peekSegmentAt(position)
            if (segment != null && (!autoDetectOff || manualAds.any { it == segment })) {
                skipAd(segment, position)
                return true
            }
        }
        if (autoDetectOff) return false
        val candidate = (copySuspicions + detectedAds.suspected + previewSuspicions + playbackSuspicions).firstOrNull {
            state.value.adMarkStart == null && position >= it.startMs && position < it.endMs && it !in skippedSuspicions
        }
        setSuspectedAd(candidate)
        return false
    }

    private fun setSuspectedAd(segment: AdSegment?) {
        if (segment == suspectedAd) return
        suspectedAd = segment
        mutableState.update { it.copy(canSkipSuspectedAd = segment != null) }
    }

    fun skipSuspectedAd() {
        val segment = suspectedAd ?: return
        val position = manager.currentPosition
        if (position < segment.startMs || position >= segment.endMs) return
        val copyStart = copySuspicions.firstOrNull { position in it.startMs until it.endMs }?.startMs
            ?: copySuspicions.firstOrNull { it.startMs == segment.startMs }?.startMs
        if (copyStart != null) {
            val strong = strongCopyEnd(copyStart)
            if (strong != null && strong > position + 1_000L) {
                skippedSuspicions += AdSegment(copyStart, strong)
                learnConfirmedAd(AdSegment(copyStart, strong))
                skipAd(AdSegment(copyStart, strong), position, remember = true, force = true)
                return
            }
            pendingCopySkip = true
            pendingCopyStart = copyStart
            mutableState.update { it.copy(adSkipPending = true) }
            refineCopyAdEnd(copyStart)
            armCopySkipWatchdog(copyStart)
            return
        }
        skippedSuspicions += segment
        learnConfirmedAd(segment)
        skipAd(segment, position, remember = true, force = true)
    }

    /**
     * 用户主动确认广告后的轻量学习：只用已采集的音频/预扫快照，不启动后台补采，
     * 也不依赖 previewAds 开关。学习成功即落盘到 AdAudioTemplates。
     */
    private fun learnConfirmedAd(segment: AdSegment) {
        val length = segment.endMs - segment.startMs
        if (length !in 5_000..ContentAdDetector.MAX_AD_MS) return
        val played = manager.adAudioSnapshot()?.second.orEmpty()
        val media = manager.adPreviewMedia()
        val scanned = if (media != null && previewIdentity == media.identity) previewAudio else emptyMap()
        val key = url?.let(::sourceKey)
        ContentAdDetector.learn(segment, scanned + played)?.let { template ->
            adTemplates.add(template, key)
            adPerformance?.detected("confirm-learn", 1)
        }
    }

    /**
     * URL hash 统一入口：音频指纹按片源复用要去掉 query，广告结束秒数按集缓存要保留 query。
     * 两者都去 fragment，避免同一资源的 #t= 片段参数分裂 key。
     */
    private fun videoHash(address: String, includeQuery: Boolean): String {
        val base = if (includeQuery) {
            address.substringBefore('#')
        } else {
            address.substringBefore('?').substringBefore('#')
        }
        return MD5Utils.md5Encode(base).take(16)
    }

    /** 片源标识：去掉 query，供同片源/同链接重播时复用音频指纹。 */
    private fun sourceKey(address: String): String = videoHash(address, includeQuery = false)

    private val currentSourceKey: String? get() = url?.let(::sourceKey)

    /** 跳过区间 key：保留 query 区分集数，避免把上一集终点套到下一集。 */
    private fun skipCacheKey(address: String): String = videoHash(address, includeQuery = true)

    private val currentSkipCacheKey: String? get() = url?.let(::skipCacheKey)

    /** 持久化跳过区间缓存。 */
    private fun persistSkipCache() {
        adPreferences.edit().putString(SKIP_CACHE_PREF_KEY, adSkipCache.serialize()).apply()
    }

    /** 当前片源就绪后，从缓存读出区间注入时间线，实现零检测直接跳过。 */
    private fun loadCachedAdSegments() {
        val key = currentSkipCacheKey
        cachedAdSegments = if (!state.value.detectAds || contentSkipUndone || key == null) {
            emptyList()
        } else {
            adSkipCache.segmentsFor(key, manager.duration, System.currentTimeMillis())
        }
        if (cachedAdSegments.isNotEmpty()) {
            adPerformance?.detected("skip-cache-hit", cachedAdSegments.size)
            rebuildAdTimeline()
        }
    }

    /**
     * 跳过后的决策冷却：seek 落地本身很快，单靠"位置到达目标"不足以覆盖随后陆续
     * 到达的检测结果（缓存 20s → OCR 50s → 音频 84s 会各触发一次跳）。这里按
     * 时间设冷却窗口，窗口内所有自动跳过来源都必须让路。
     */
    private fun skipDecisionBlocked(): Boolean {
        val target = skipSeekTarget ?: return false
        val elapsed = SystemClock.elapsedRealtime() - skipSeekAt
        if (elapsed >= SKIP_DECISION_COOLDOWN_MS ||
            manager.currentPosition >= target + SKIP_DECISION_COOLDOWN_MS
        ) {
            skipSeekTarget = null
            return false
        }
        return true
    }

    private fun skipAd(
        segment: AdSegment, position: Long, remember: Boolean = false, force: Boolean = false,
    ) {
        if (!state.value.detectAds && !force && !manualAds.any { it == segment }) return
        if (!force && skipDecisionBlocked()) return
        if (!force && adTimeline.isConsumed(segment)) return
        val covering = adTimeline.peekSegmentAt(position)
        val wanted = if (covering != null && covering.endMs > segment.endMs) covering.endMs else segment.endMs
        val target = wanted.coerceAtMost(manager.duration)
        if (target <= position) return
        val start = minOf(segment.startMs, covering?.startMs ?: segment.startMs)
        adTimeline.consume(start, target)
        copySkipWatchdog?.cancel()
        copySkipWatchdog = null
        clearPendingCopySkip()
        setSuspectedAd(null)
        seekTo(target, exact = true)
        skipSeekTarget = target
        skipSeekAt = SystemClock.elapsedRealtime()
        adSkipUndo = position
        mutableState.update { it.copy(canUndoAdSkip = true) }
        if (remember) rememberSkipInterval(AdSegment(start, target), position)
        adSkipNotice = scope.launch {
            delay(5_000)
            adSkipUndo = null
            mutableState.update { it.copy(canUndoAdSkip = false) }
        }
    }

    /**
     * 用户确认跳过后把区间写入本地缓存。startMs 取跳转前位置所在段的起点，
     * endMs 取实际跳转终点；下次同一集直接跳过这段，不再做 OCR/预扫。
     */
    private fun rememberSkipInterval(segment: AdSegment, position: Long) {
        val now = System.currentTimeMillis()
        if (copySignatureKeys.isNotEmpty() &&
            sharedAdCache.remember(copySignatureKeys, AdSegment(segment.startMs, segment.endMs), now)
        ) {
            persistSharedAdCache()
            lastSkippedSignature = copySignatureKeys
            adPerformance?.detected("shared-ad-save", 1)
        }
        val key = currentSkipCacheKey ?: return
        val start = segment.startMs.coerceAtMost(position)
        if (segment.endMs - start < AdSkipCache.MIN_AD_MS) return
        if (adSkipCache.remember(key, AdSegment(start, segment.endMs), now)) {
            persistSkipCache()
            adPerformance?.detected("skip-cache-save", 1)
        }
    }

    private fun persistSharedAdCache() {
        adPreferences.edit().putString(SHARED_AD_PREF_KEY, sharedAdCache.serialize()).apply()
    }

    fun undoAdSkip() {
        val position = adSkipUndo ?: return
        skipSeekTarget = null
        var changed = false
        if (lastSkippedSignature.isNotEmpty()) {
            sharedAdCache.forget(lastSkippedSignature)
            persistSharedAdCache()
            lastSkippedSignature = emptySet()
            changed = true
        }
        currentSkipCacheKey?.let { key ->
            val before = adSkipCache.segmentsFor(key, Long.MAX_VALUE, System.currentTimeMillis()).size
            adSkipCache.forget(key, position)
            if (adSkipCache.segmentsFor(key, Long.MAX_VALUE, System.currentTimeMillis()).size != before) {
                persistSkipCache()
                changed = true
            }
        }
        if (cachedAdSegments.any { position in it.startMs until it.endMs }) {
            cachedAdSegments = emptyList()
            changed = true
        }
        if ((previewMatches + playbackMatches).any { position in it.startMs until it.endMs }) {
            contentSkipUndone = true
            previewMatches = emptyList()
            playbackMatches = emptyList()
            changed = true
        }
        contentSkipUndone = true
        if (changed) rebuildAdTimeline()
        seekTo(position, exact = true)
    }

    private fun clearAdSkipNotice() {
        adSkipNotice?.cancel()
        adSkipNotice = null
        adSkipUndo = null
        mutableState.update { it.copy(canUndoAdSkip = false) }
    }

    fun speed(value: Float, temporary: Boolean = false) {
        if (!temporary) selectedSpeed = value
        manager.setSpeed(value, true)
        mutableState.update { it.copy(speed = value) }
    }
    fun restoreSpeed() = speed(selectedSpeed)
    fun next(offset: Int) = VideoPlay.upDurIndex(offset, this)
    fun retry() = VideoPlay.startPlay(this)

    override fun onAutoCompletion() {
        finishAdPerformance()
        mutableState.update { it.copy(playing = false, buffering = false, ended = true, position = it.duration) }
        VideoPlay.saveRead()
        if (!next(1)) {
            onVideoPause()
            completionEvents.tryEmit(Unit)
        }
    }
    override fun onCompletion() {
        finishAdPerformance()
        interruptBackgroundVideo()
        frameAdScanner.reset()
        playWhenReady = false
        ticker?.cancel()
        networkRetry?.cancel()
        manager.setListener(null)
    }
    override fun onBufferingUpdate(percent: Int) { mutableState.update { it.copy(buffered = percent) } }
    override fun onSeekComplete() { mutableState.update { it.copy(seekRevision = it.seekRevision + 1) } }
    override fun onError(what: Int, extra: Int) {
        val recoverable = what == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            what == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            what == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            what == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            what == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        if (recoverable && recoverPlayback("网络错误 $what")) return
        failPlayback("播放失败 ($what / $extra)，请重试或切换线路")
    }

    private fun saveRecoveryPosition() {
        seekOnStart = if (state.value.prepared) manager.currentPosition.coerceAtLeast(0) else state.value.position
        if (hasPlaybackPosition) VideoPlay.saveRead(seekOnStart.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
    }

    private fun recoverPlayback(reason: String): Boolean {
        val currentUrl = url ?: return false
        if (!playWhenReady) return false
        val attempt = recovery.nextAttempt() ?: return false
        NgVideoPreload.clear()
        saveRecoveryPosition()
        ticker?.cancel()
        networkRetry?.cancel()
        resetAdTimeline()
        manager.releaseMediaPlayer()
        val revision = state.value.mediaRevision
        mutableState.update { it.copy(preparing = true, prepared = false, playing = false, buffering = false,
            position = seekOnStart, buffered = 0, error = null) }
        AppLog.put("视频播放：$reason，保留进度自动重连 ($attempt/2)")
        networkRetry = scope.launch {
            delay((attempt * 750L).milliseconds)
            if (playWhenReady && url == currentUrl && state.value.mediaRevision == revision) {
                networkRetry = null
                startPlayLogic()
            }
        }
        return true
    }

    private fun failPlayback(message: String) {
        NgVideoPreload.clear()
        saveRecoveryPosition()
        ticker?.cancel()
        networkRetry?.cancel()
        resetAdTimeline()
        manager.releaseMediaPlayer()
        playWhenReady = false
        mutableState.update { it.copy(preparing = false, prepared = false, playing = false, buffering = false,
            position = seekOnStart, error = message) }
        AppLog.put("视频播放：$message")
    }
    override fun onLoadingChanged(isLoading: Boolean) {
        if (isLoading) {
            stopCacheFill()
            framePreview.stopPrefetch()
        }
    }

    override fun onInfo(what: Int, extra: Int) {
        when (what) {
            701 -> {
                stopCacheFill()
                framePreview.stopPrefetch()
                adPerformance?.buffering(true)
                mutableState.update { it.copy(buffering = true) }
                if (adLearningScanning && adLearningJob?.isActive == true) AppLog.put("视频缓冲，已停止广告声音学习", toast = true)
                interruptBackgroundVideo(coolDown = true, cancelLearning = adLearningScanning)
                frameAdScanner.reset()
            }
            702 -> {
                adPerformance?.buffering(false)
                mutableState.update { it.copy(buffering = false) }
            }
            10001 -> mutableState.update { it.copy(rotation = extra) }
        }
    }
    override fun onRenderedFirstFrame() {
        firstFrameRendered = true
        adPerformance?.firstFrame()
    }

    override fun onVideoSizeChanged(rotationDegrees: Int) {
        val (width, height, rotation) = manager.videoDimensions() ?: return
        if (width <= 0 || height <= 0) return
        mutableState.update { it.copy(width = width, height = height, rotation = rotation) }
        VideoPlay.isPortraitVideo = state.value.aspect < 1f / 1.2f
    }
    override fun onBackFullscreen() = Unit

    @Suppress("DEPRECATION")
    private fun isWifiConnected(): Boolean =
        connectivity.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI

    fun releasePlayer() {
        NgVideoPreload.clear()
        dimensionsForEnhancementRestart = null
        playWhenReady = false
        recovery.reset()
        ticker?.cancel()
        networkRetry?.cancel()
        dimensionFallback?.cancel()
        resetAdTimeline()
        manager.setListener(null)
        manager.setDisplay(null)
        manager.releaseMediaPlayer()
    }

    @Suppress("DEPRECATION")
    fun release(owner: Any) {
        if (!lease.release(owner)) return
        captureThumbnail = null
        captureAdFrame = null
        adFrameVisible = null
        framePreview.clear()
        if (hasPlaybackPosition) VideoPlay.saveRead(state.value.position.toInt())
        VideoPlay.stopLoading()
        ticker?.cancel()
        networkRetry?.cancel()
        audio.abandonAudioFocus(focus)
        manager.setDisplay(null)
        mutableOwner.value = null
        VideoPlay.releaseAllVideos()
        url = null
        selectedSpeed = 1f
        hasPlaybackPosition = false
        mutableState.value = VideoPlaybackState(detectAds = detectionEnabled, previewAds = previewEnabled)
    }
}
