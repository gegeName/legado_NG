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
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.exoplayer.videoDiskCache
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.VideoPlay
import io.legado.app.utils.MD5Utils
import io.legado.app.integration.listresult.ListResultVideo
import io.legado.app.integration.video.NgVideoBridge
import io.legado.app.integration.video.NgVideoPreload
import io.legado.features.adapter.VideoFeatures
import io.legado.features.adskip.AdDetectionParams
import io.legado.features.adskip.AdJumpBlock
import io.legado.features.adskip.AdJumpDecision
import io.legado.features.adskip.AdJumpEvidence
import io.legado.features.adskip.AdJumpSource
import io.legado.features.adskip.LocalRuleAdEndpointCache
import io.legado.features.adskip.AdOpeningAudioProfiles
import io.legado.features.adskip.AdPlaybackDecision
import io.legado.features.adskip.AdSharedAdCache
import io.legado.features.adskip.AdSkipCache
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.AdSkipTimeline
import io.legado.features.adskip.ContentAdDetector
import io.legado.features.adskip.SourceAdSkipNormalizer
import io.legado.features.adskip.CopyAdLocator
import io.legado.features.adskip.HlsAdBreaks
import io.legado.features.adskip.HlsOpeningSplice
import io.legado.features.adskip.mergeAdSegments
import io.legado.features.preload.AdPreviewPolicy
import io.legado.features.preload.PlaybackLoadingGate
import io.legado.features.playback.AdAudioTemplates
import io.legado.features.playback.AdEndpointStatus
import io.legado.features.playback.AdEndpointStorage
import io.legado.features.playback.HlsAdDetection
import io.legado.features.playback.ScrubPreviewPlayer
import io.legado.features.playback.VideoAdDiagnostics
import io.legado.features.playback.VideoAdPerformance
import io.legado.features.playback.VideoAdPreview
import io.legado.features.playback.VideoDiskCache
import io.legado.features.playback.VideoFrameAdScanner
import io.legado.features.playback.VideoFramePreview
import io.legado.features.playback.VideoOutputLease
import io.legado.features.playback.VideoPlaybackTarget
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
        (if (rotation % 180 == 0) width.toFloat() / height else height.toFloat() / width)
            .takeIf { it.isFinite() && it > 0f }?.coerceIn(0.2f, 5f) ?: 16f / 9f
    } else 16f / 9f
}

/** A single media session shared by the activity and the overlay, independent of composition. */
object VideoPlaybackBridge : VideoPlaybackTarget, VideoPlaybackListener {
    /** 跳过后的决策冷却：给各检测源留出收敛时间，避免同一广告被多次跳转。 */
    private const val SKIP_DECISION_COOLDOWN_MS = 2_000L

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
            state.map { (it.preparing || it.buffering) && it.error == null }
                .distinctUntilChanged().collectLatest { waiting ->
                    loadingGate.reset()
                    if (!waiting) {
                        mutableState.update { it.copy(showLoading = false) }
                        return@collectLatest
                    }
                    mutableState.update { current ->
                        if (current.showLoading || current.resolvingEpisode) current
                        else current.copy(showLoading = loadingGate.update(true, SystemClock.elapsedRealtime()))
                    }
                    delay(500.milliseconds)
                    mutableState.update { current ->
                        if (current.error == null && (current.preparing || current.buffering || current.resolvingEpisode)) {
                            current.copy(showLoading = true)
                        } else {
                            current.copy(showLoading = false)
                        }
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
    private val framePreview = VideoFramePreview(scope, videoDiskCache) { okHttpClient }
    internal val framePreviewState = framePreview.state
    private val scrubPlayer = ScrubPreviewPlayer(appCtx) { AppLog.put(it) }
    internal const val SCRUB_FRAME_TOLERANCE_MS = ScrubPreviewPlayer.FRAME_TOLERANCE_MS
    private var scrubRevision: Int? = null
    private val mutableScrubAvailable = MutableStateFlow(false)
    val scrubPreviewAvailable = mutableScrubAvailable.asStateFlow()
    private val mutableScrubFramePosition = MutableStateFlow<Long?>(null)
    internal val scrubFramePosition = mutableScrubFramePosition.asStateFlow()
    init {
        scrubPlayer.onAvailableChanged = { available -> mutableScrubAvailable.value = available }
        scrubPlayer.onRendered = { position -> mutableScrubFramePosition.value = position }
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
    private val adPreview = VideoAdPreview(appCtx) { adPerformance }
    private val adTemplates by lazy { AdAudioTemplates(adPreferences) }
    /** 用户确认跳过的广告区间缓存：按完整 URL（含集数参数）命中，下次直接跳、不再检测。 */
    private const val SKIP_CACHE_PREF_KEY = "ad_skip_intervals_v2"
    private val adSkipCache by lazy {
        AdSkipCache().also { it.load(adPreferences.getString(SKIP_CACHE_PREF_KEY, null).orEmpty()) }
    }
    /** 跨片源按主体文案匹配，片头结束时间不随首次识别位置后移。 */
    private const val SHARED_AD_PREF_KEY = "ad_shared_ads_v1"
    private const val LOCAL_RULE_ENDPOINT_PREF_KEY = "local_rule_ad_endpoints_v1"
    private val sharedAdCache by lazy {
        AdSharedAdCache().also { it.load(adPreferences.getString(SHARED_AD_PREF_KEY, null).orEmpty()) }
    }
    private val localRuleEndpointCache by lazy {
        LocalRuleAdEndpointCache().also { it.load(adPreferences.getString(LOCAL_RULE_ENDPOINT_PREF_KEY, null).orEmpty()) }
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
    private var sourceSkipSegments = emptyList<AdSegment>()
    private var confirmedHlsOpening: HlsOpeningSplice? = null
    private var observedHlsOpening: HlsOpeningSplice? = null
    private var lastSkippedHlsOpeningKey: String? = null
    private val skippedSuspicions = mutableSetOf<AdSegment>()
    private var suspectedAd: AdSegment? = null
    private var frameAds = emptyList<AdSegment>()
    private var copySuspicions = emptyList<AdSegment>()
    private var copyBoundaryJob: Job? = null
    private var copyLastTextMs = 0L
    private var copyLowerBound: Long? = null
    private var copySkipWatchdog: Job? = null
    private var copyRequest: CopyAdLocator? = null
    private var copyRuleConfirmed = false
    private var copyEndConfirmed = false
    private var copyRuleStartMs: Long? = null
    private var copyRuleMisses = 0
    private var localRuleEndpointKey: String? = null
    private var lastSkippedLocalRuleEndpointKey: String? = null
    private data class ConfirmedCopy(val segment: AdSegment, val keys: Set<String>, val tail: List<Int>)
    private var confirmedCopy: ConfirmedCopy? = null
    private var sharedAttempted = false
    private var copyGuard: CopyAdLocator? = null
    private var reusableOpening: AdSegment? = null
    private var manualSignature = emptySet<String>()
    private var lastCopyEvidence: Pair<AdSegment, Set<String>>? = null
    private val pendingCopySkip get() = copyRequest != null
    /** 刚执行过跳过的目标点；seek 完成前禁止再做跳过决策，避免同一次广告被跳两次。 */
    private var skipSeekTarget: Long? = null
    private var skipSeekAt = 0L
    private var verifiedAudioOpening: AdOpeningAudioProfiles.Profile? = null
    private var lastSkippedAudioOpening: AdOpeningAudioProfiles.Profile? = null
    private var openingTailAttempted = false
    private var openingCheckAt = 0L
    private var openingLearningChecked = false
    private val adDiagnostics = VideoAdDiagnostics.create(appCtx)
    private val frameAdScanner = VideoFrameAdScanner().also {
        it.diagnostics = adDiagnostics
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
        resetCopyAd()
        frameAdScanner.reset()
        val target = position.coerceIn(0, current.duration - 1)
        framePreview.begin(revision, target)
        manager.scrubConfig()?.let { config ->
            scrubPlayer.configure(revision, config.key, config.item, config.factory)
            scrubRevision = revision
            scrubPlayer.seekTo(target)
            mutableScrubAvailable.value = scrubPlayer.available
        }
    }

    internal fun updateFramePreview(revision: Int, position: Long) {
        val current = state.value
        if (current.mediaRevision != revision || current.duration <= 0) return
        val target = position.coerceIn(0, current.duration - 1)
        if (scrubRevision == revision) scrubPlayer.seekTo(target)
        framePreview.move(revision, target)
    }

    internal fun attachScrubSurface(surface: Surface, revision: Int) {
        if (revision != scrubRevision || revision != state.value.mediaRevision || !framePreview.state.value.visible) return
        scrubPlayer.setSurface(surface)
    }

    internal fun detachScrubSurface(surface: Surface) = scrubPlayer.detachSurface(surface)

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
        if (scrubRevision == revision) {
            scrubPlayer.detachSurface()
            mutableScrubAvailable.value = false
        }
    }

    internal fun cancelFramePreview(revision: Int? = null) {
        framePreview.cancel(revision)
        if (revision == null || scrubRevision == revision) {
            scrubPlayer.release()
            scrubRevision = null
        }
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
            duration = 0, buffering = false, error = null, networkConfirmation = false, showLoading = true) }
    }

    fun onEpisodeResolving() {
        interruptBackgroundVideo()
        cancelFramePreview()
        // 解析阶段需要立即给出反馈，避免短解析在 loading 门控窗口内完全没有提示。
        mutableState.update { it.copy(resolvingEpisode = true, showLoading = true) }
    }

    fun cancelEpisodeResolution() {
        if (!state.value.resolvingEpisode) return
        // 先取消解析任务，再使 Guarded 会话失效，防止迟到回调再次 setUp/startPlay。
        VideoPlay.stopLoading(byUser = true)
        NgVideoBridge.invalidate()
        loadError("已取消解析")
    }

    override fun loadError(message: String) {
        finishAdPerformance()
        stopCacheFill()
        cancelFramePreview()
        ticker?.cancel()
        networkRetry?.cancel()
        dimensionsForEnhancementRestart = null
        mutableState.update { it.copy(preparing = false, resolvingEpisode = false, buffering = false,
            showLoading = false, error = message) }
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
        val previous = state.value
        val autoPrepare = VideoPlay.autoPlay
        // 解析完成后立即进入播放器准备阶段，保持同一个 loading，避免 setUp -> startPlayLogic
        // 之间出现一次假的“加载结束”。
        val keepLoading = autoPrepare && (previous.showLoading || previous.resolvingEpisode)
        mutableState.value = VideoPlaybackState(title = title.orEmpty(), preparing = autoPrepare,
            showLoading = keepLoading, position = seekOnStart, width = dimensions?.first ?: 0, height = dimensions?.second ?: 0,
            rotation = dimensions?.third ?: 0, mediaRevision = previous.mediaRevision + 1, detectAds = detectionEnabled, previewAds = previewEnabled)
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
                scrubRevision = revision
            }
        }
        onVideoSizeChanged(state.value.rotation)
        mutableState.update { it.copy(preparing = false, resolvingEpisode = false, prepared = true, playing = playWhenReady, ended = false,
            showLoading = false, duration = manager.duration.coerceAtLeast(0), error = null) }
        updateSourceAdSkips()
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
                val canPreload = canPreloadNext()
                val canStartBackground = updateBackgroundVideo(canPreload)
                validateAdPreviewIdentity()
                adDiagnostics.observeSeekProgress(manager.currentPosition, manager.isPlaying && !state.value.buffering)
                observeAdDiagnostics(adDiagnostics)
                learnOpeningAfterText()
                if (!maybeSkipAd()) {
                    inspectAdFrame()
                    inspectPlaybackSamples()
                    inspectVerifiedOpening()
                    if (canStartBackground && adDiagnostics.hasFreshRuleCandidate(manager.currentPosition) &&
                        canObserveAdFrame() && state.value.previewAds && !adScanBusy &&
                        !NgVideoPreload.hasBackgroundWork) {
                        inspectOpeningAudio()
                    }
                    if (!adScanBusy && !NgVideoPreload.hasBackgroundWork) {
                        if (canPreload && cacheFillJob?.isCompleted != false) {
                            NgVideoPreload.update()
                        }
                        if (canStartBackground && !NgVideoPreload.hasBackgroundWork && !updateCacheFill()) {
                            inspectUpcomingAds()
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
                        !adScanBusy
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
        clearPendingCopySkip()
        frameAdScanner.reset()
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

    private fun seekTo(
        position: Long, exact: Boolean, legacyAd: Boolean = false, adSource: AdJumpSource = AdJumpSource.LEGACY,
    ) {
        verifiedAudioOpening = null
        openingLearningChecked = false
        framePreview.stopPrefetch()
        interruptBackgroundVideo(cancelLearning = adLearningScanning)
        frameAdScanner.reset()
        resetCopyAd()
        playbackPictures = emptyList()
        clearAdSkipNotice()
        setSuspectedAd(null)
        recovery.restarted()
        val target = if (state.value.duration > 0) position.coerceIn(0, state.value.duration) else position.coerceAtLeast(0)
        adDiagnostics.seekRequested(manager.currentPosition, target, legacyAd, adSource)
        if (state.value.prepared) manager.seekTo(target, exact) else seekOnStart = target
        mutableState.update { it.copy(position = target, ended = false, seekRevision = it.seekRevision + 1) }
    }

    private fun startAdPerformance(alreadyLoaded: Boolean = false) {
        if (!AppConfig.recordLog) return
        val engine = manager
        adPerformance = VideoAdPerformance(state.value.previewAds, { engine.playbackNetworkBytes },
            if (alreadyLoaded) engine.playbackNetworkBytes else 0L) { AppLog.putDebug(it) }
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
        val transfer = videoDiskCache.FillTransfer(okHttpClient, mapHeadData.orEmpty().toMap())
        val startIndex = cacheFillHlsIndex
        cacheFillTransfer = transfer
        cacheFillJob = scope.launch {
            try {
                val (index, written) = withContext(cacheFillWorker) {
                    var index = startIndex
                    val range = if (progressive != null) videoDiskCache.nextRange(progressive, false) else {
                        val resources = checkNotNull(specs)
                        var missing: DataSpec? = null
                        while (index < resources.size && missing == null) {
                            ensureActive()
                            missing = videoDiskCache.nextRange(resources[index], true)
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
        adDiagnostics.newMedia()
        verifiedAudioOpening = null
        openingTailAttempted = false
        openingCheckAt = 0L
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
        lastSkippedSignature = emptySet()
        lastSkippedLocalRuleEndpointKey = null
        manualSignature = emptySet()
        lastCopyEvidence = null
        manualAds = emptyList()
        frameAds = emptyList()
        cachedAdSegments = emptyList()
        hlsAdJob?.cancel()
        hlsAdPlaylist = null
        hlsAdSession = null
        hlsAdResults.clear()
        detectedAds = HlsAdBreaks()
        sourceSkipSegments = emptyList()
        confirmedHlsOpening = null
        observedHlsOpening = null
        skippedSuspicions.clear()
        suspectedAd = null
        rebuildAdTimeline()
        adTimeline.reset()
        mutableState.update { it.copy(manualAdCount = 0, adMarkStart = null, canSkipSuspectedAd = false) }
    }

    private fun rebuildAdTimeline() {
        val automatic = if (state.value.detectAds) {
            detectedAds.confirmed + sourceSkipSegments + frameAds + previewMatches + playbackMatches + cachedAdSegments
        } else emptyList()
        adTimeline.replace(manualAds + automatic)
    }

    /**
     * Source-provided skip ranges are optional metadata. They are only accepted for the
     * currently resolved request and are bounded by the real player duration before they
     * enter the normal evidence/seek path. Legacy playback and sources without skips stay
     * unchanged.
     */
    private fun updateSourceAdSkips() {
        val request = NgVideoBridge.currentRequest()
        val address = url
        val normalized = if (request != null && address != null && request.url == address) {
            SourceAdSkipNormalizer.normalize(request.skips.orEmpty(), manager.duration)
        } else emptyList()
        if (normalized == sourceSkipSegments) return
        sourceSkipSegments = normalized
        if (normalized.isNotEmpty()) adPerformance?.detected("source-skips", normalized.size)
        rebuildAdTimeline()
        setSuspectedAd(null)
    }

    private fun observeAdDiagnostics(diagnostics: VideoAdDiagnostics) {
        diagnostics.observePlayback(
            positionMs = manager.currentPosition, durationMs = manager.duration,
            automatic = state.value.detectAds, frameObservable = canObserveAdFrame(),
            hlsSnapshotAvailable = hlsAdPlaylist != null,
            previewSamplesAvailable = previewAudio.isNotEmpty() || previewPictures.isNotEmpty(),
            hls = detectedAds, confirmedOpening = if (adDiagnostics.fastReuseEnabled) (verifiedOpeningSplice() ?: observedHlsOpening)?.segment
            else confirmedHlsOpening?.segment,
            countdowns = frameAds, copy = copySuspicions.takeIf { copyLowerBound == null }.orEmpty(),
            previewMatches = previewMatches, previewSuspicions = previewSuspicions,
            playbackMatches = playbackMatches, playbackSuspicions = playbackSuspicions,
            manual = manualAds, cache = cachedAdSegments,
        )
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
        resetCopyAd()
        frameAdScanner.reset()
        if (session !== hlsAdSession) {
            hlsAdSession = session
            hlsAdResults.clear()
        }
        hlsAdPlaylist = snapshot
        clearPlaybackSamples()
        updateSourceAdSkips()
        rebuildAdTimeline()
        val cached = snapshot?.let(hlsAdResults::get)
        updateHlsAds(cached ?: HlsAdBreaks())
        if (snapshot != null && cached == null) {
            hlsAdJob = scope.launch {
                val result: HlsAdBreaks = withContext(Dispatchers.Default) { HlsAdDetection.detect(snapshot) }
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
        observedHlsOpening = null
        confirmedHlsOpening = result.openingSplice?.takeIf { splice ->
            splice.segment in adSkipCache.segmentsFor(splice.cacheKey, manager.duration, System.currentTimeMillis())
        }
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
            verifiedAudioOpening = null
            clearPendingCopySkip()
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
        resetCopyAd()
        frameAdScanner.configure(AdDetectionParams.forLevel(normalized))
        mutableState.update { it.copy(adSensitivity = normalized) }
    }

    fun clearLearnedAds() {
        adLearningJob?.cancel()
        adTemplates.clear()
        adSkipCache.clear()
        adDiagnostics.clearLearnedEndpoints()
        confirmedHlsOpening = null
        observedHlsOpening = null
        verifiedAudioOpening = null
        persistSkipCache()
        sharedAdCache.clear()
        localRuleEndpointCache.clear()
        adPreferences.edit().putString(LOCAL_RULE_ENDPOINT_PREF_KEY, localRuleEndpointCache.serialize()).apply()
        lastCopyEvidence = null
        manualSignature = emptySet()
        persistSharedAdCache()
        cachedAdSegments = emptyList()
        resetCopyAd()
        frameAdScanner.reset()
        clearPlaybackSamples()
        clearAdPreview()
        rebuildAdTimeline()
    }

    private fun clearAdPreview(resetOpening: Boolean = true) {
        previewJob?.cancel()
        previewIdentity = null
        if (resetOpening) {
            openingLearningChecked = false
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
        verifiedAudioOpening = null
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
        playbackMatchAt = now + if (copyRuleConfirmed) 750L else 2_000L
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
            val audio = samples.filterKeys { it in position - ContentAdDetector.MAX_AD_MS - 2_000..position + 2_000 }
            val (matches, candidates) = withContext(Dispatchers.Default) {
                val oldest = position - ContentAdDetector.MAX_AD_MS - 2_000
                val recentPictures = pictures.filter { it.positionMs in oldest..position }.sortedBy { it.positionMs }
                ContentAdDetector.match(templates, audio, mergeMatches = false) to
                    ContentAdDetector.suggest(recentPictures, audio)
            }
            if (manager.adSession !== session || hlsAdPlaylist !== playlist ||
                !state.value.previewAds || !state.value.detectAds) return@launch
            if (candidates.isNotEmpty()) {
                playbackSuspicions = mergeAdSegments(playbackSuspicions + candidates).takeLast(32)
            }
            if (!contentSkipUndone && matches.isNotEmpty()) {
                val previousMatches = playbackMatches
                playbackMatches = collectAudioMatches(previousMatches + matches)
                if (playbackMatches != previousMatches) adPerformance?.detected("pcm", matches.size)
                rememberVerifiedAudioMatches(matches, audio)
                rebuildAdTimeline()
                if (canInspectAdFrame()) maybeSkipAd()
            }
        }
    }

    private fun matchingOpeningSplice(segment: AdSegment) = detectedAds.openingSplice?.takeIf {
        it.segment == segment && it.segment.endMs < manager.duration
    }

    private fun verifiedSpliceKey(key: String) = "verified:$key"

    private fun verifiedOpeningSplice(now: Long = System.currentTimeMillis()): HlsOpeningSplice? =
        detectedAds.openingSplice?.takeIf {
            it.segment in adSkipCache.segmentsFor(verifiedSpliceKey(it.cacheKey), manager.duration, now)
        }

    private fun rememberSplice(splice: HlsOpeningSplice, now: Long) {
        if (adSkipCache.rememberExact(verifiedSpliceKey(splice.cacheKey), splice.segment, now)) {
            persistSkipCache()
            adDiagnostics.endpointLearned(splice.segment.endMs, AdEndpointStorage.HLS_SPLICE)
        }
    }

    private fun rememberVersionedSegments(segments: List<AdSegment>) {
        if (contentSkipUndone || segments.isEmpty()) return
        val key = versionedSkipCacheKey() ?: return
        val now = System.currentTimeMillis()
        val saved = segments.filter { adSkipCache.rememberExact(key, it, now) }
        if (saved.isEmpty()) return
        persistSkipCache()
        saved.forEach { adDiagnostics.endpointLearned(it.endMs, AdEndpointStorage.MEDIA_VERSION) }
    }

    private fun rememberVerifiedAudioMatches(matches: List<AdSegment>, audio: Map<Long, Int>) {
        if (contentSkipUndone) return
        rememberVersionedSegments(matches.filter { it.endMs < manager.duration })
        rememberOpeningFromAudio(matches, audio)
    }

    private fun rememberOpeningFromAudio(matches: List<AdSegment>, audio: Map<Long, Int>) {
        val openingMatches = (previewMatches + playbackMatches + matches).filter {
            it.startMs <= ContentAdDetector.AUDIO_STEP_MS && it.endMs < manager.duration
        }
        val openingEnd = openingMatches.map(AdSegment::endMs).distinct().singleOrNull() ?: return
        val splice = detectedAds.openingSplice?.takeIf { it.segment.endMs < manager.duration }
        val now = System.currentTimeMillis()
        if (sharedAdCache.openingAudio.rememberDetectedOpening(openingMatches, audio, now,
                adDiagnostics.sawTextAtOpening(), splice)) {
            persistSharedAdCache()
            adDiagnostics.endpointLearned(splice?.segment?.endMs ?: openingEnd, AdEndpointStorage.OPENING_AUDIO)
            adPerformance?.detected("opening-profile-save", 1)
        }
        if (splice != null && kotlin.math.abs(openingEnd - splice.segment.endMs) <= ContentAdDetector.AUDIO_STEP_MS &&
            verifiedOpeningSplice(now) != splice) rememberSplice(splice, now)
    }

    private fun learnOpeningAfterText() {
        if (openingLearningChecked || contentSkipUndone || !state.value.previewAds || !state.value.detectAds ||
            !adDiagnostics.sawTextAtOpening()) return
        val scanned = if (previewIdentity != null && previewIdentity == manager.adPreviewMedia()?.identity) {
            previewAudio
        } else emptyMap()
        if (scanned.isEmpty() && playbackMatches.isEmpty()) return
        if ((previewMatches + playbackMatches).none { it.startMs <= ContentAdDetector.AUDIO_STEP_MS }) return
        openingLearningChecked = true
        rememberOpeningFromAudio(emptyList(), scanned + manager.adAudioSnapshot()?.second.orEmpty())
    }

    private fun collectAudioMatches(matches: List<AdSegment>): List<AdSegment> = matches.distinct().takeLast(32)

    private fun inspectVerifiedOpening() {
        if (!adDiagnostics.fastReuseEnabled || !state.value.previewAds || contentSkipUndone ||
            !canObserveAdFrame() || verifiedAudioOpening != null) return
        val position = manager.currentPosition
        if (position >= ContentAdDetector.MAX_AD_MS || !adDiagnostics.hasFreshRuleCandidate(position)) return
        val now = SystemClock.elapsedRealtime()
        if (now < openingCheckAt) return
        openingCheckAt = now + 500L
        val profiles = sharedAdCache.openingAudio
        if (profiles.isEmpty) return
        val media = manager.adPreviewMedia()
        val scanned = if (media?.identity != null && media.identity == previewIdentity) previewAudio else emptyMap()
        val samples = scanned + manager.adAudioSnapshot()?.second.orEmpty()
        val candidates = profiles.candidates(samples, System.currentTimeMillis(), manager.duration, position)
        val first = candidates.firstOrNull() ?: return
        if (candidates.any { it.endMs != first.endMs } || !matchesKnownOpeningEnd(first)) return
        verifiedAudioOpening = profiles.confirmed(candidates, samples) ?: first
        adPerformance?.detected("opening-profile-rule-reuse", 1)
        maybeSkipAd()
    }

    private fun matchesKnownOpeningEnd(profile: AdOpeningAudioProfiles.Profile): Boolean =
        detectedAds.openingSplice?.let { it.segment.endMs == profile.endMs } != false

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
                ContentAdDetector.match(templates, combinedAudio, mergeMatches = false) to
                    ContentAdDetector.suggest(combinedPictures, combinedAudio)
            }
            if (manager.adSession !== session || manager.adPreviewMedia()?.identity != media.identity) return@launch
            previewNextAttempt = SystemClock.elapsedRealtime() + 5_000
            previewCoveredUntil = window.endMs
            adPerformance?.detected("forward", matches.size)
            previewAudio = audio
            previewPictures = pictures
            previewMatches = if (contentSkipUndone) emptyList() else collectAudioMatches(
                previewMatches.filter { it.endMs >= oldest } + matches,
            )
            previewSuspicions = candidates.filter { candidate -> previewMatches.none {
                it.startMs < candidate.endMs && candidate.startMs < it.endMs
            } }
            if (!contentSkipUndone) rememberVerifiedAudioMatches(matches, audio + playedAudio)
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
                adPreview.scanOpeningAudio(media, window, templates, cacheOnly = cacheOnly,
                    mergeMatches = false)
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
            previewMatches = collectAudioMatches(previewMatches + samples.matches)
            rememberVerifiedAudioMatches(samples.matches, previewAudio + manager.adAudioSnapshot()?.second.orEmpty())
            rebuildAdTimeline()
            adPerformance?.detected("opening", samples.matches.size)
            if (samples.matches.isNotEmpty()) maybeSkipAd()
        }
        return true
    }

    private fun learnAdAudio(segment: AdSegment, keys: Set<String>, markedAt: Long): String {
        val marked = "已标记广告位置，之后播放将跳过"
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
        fun learn(samples: Map<Long, Int>): List<Int>? {
            if (sharedAdCache.openingAudio.remember(
                    segment, samples, System.currentTimeMillis(), matchingOpeningSplice(segment)?.cacheKey,
                )) persistSharedAdCache()
            if (keys.isNotEmpty() && sharedAdCache.attachManualTail(keys, markedAt,
                    ContentAdDetector.learnTail(segment, samples))) {
                persistSharedAdCache()
            }
            return ContentAdDetector.learn(segment, samples)
        }
        val cached = learn(scanned + played)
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
                    learn(audio)?.let { return@withTimeout it }
                    val cacheOnly = media.cachedWindow(window, window.endMs - window.startMs) != null
                    adLearningScanning = true
                    try {
                        adPreview.learnAudio(media, window, cacheOnly = cacheOnly)
                            ?.let { learn(it.audio) }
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
        val collectPictures = state.value.previewAds || pendingCopySkip || copySuspicions.any { position in it.startMs until it.endMs }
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
                val splice = detectedAds.openingSplice
                if (splice != null && observedHlsOpening == null && !contentSkipUndone &&
                    segment.startMs == 0L && position < splice.segment.endMs &&
                    manager.currentPosition in 0L until splice.segment.endMs) {
                    observedHlsOpening = splice
                    if (!adDiagnostics.fastReuseEnabled) {
                        confirmedHlsOpening = splice
                        if (adSkipCache.remember(splice.cacheKey, splice.segment, System.currentTimeMillis())) {
                            persistSkipCache()
                        }
                    }
                }
                val previous = copySuspicions.firstOrNull()
                val sameAd = previous != null && position in previous.startMs until previous.endMs
                val lookupKeys = if (sameAd) (copySignatureKeys + keys).take(32).toSet() else keys
                val shared = sharedAdCache.findMatch(lookupKeys, System.currentTimeMillis())
                val start = shared?.anchor(segment.startMs) ?: segment.startMs
                val candidate = AdSegment(start, segment.endMs)
                val clicked = state.value.adSkipPending
                val refine = pendingCopySkip && copyRequest?.needsUpdate(shared) == true
                if (previous?.startMs != start) resetCopyAd() else if (refine) clearPendingCopySkip()
                copySignatureKeys = lookupKeys
                reusableOpening = if (start == 0L && shared?.reusableOpening == true) {
                    val locator = copyRequest ?: CopyAdLocator(start, SystemClock.elapsedRealtime(), shared.durationMs, shared)
                    locator.reusableOpeningAt(manager.currentPosition, manager.duration, position)
                } else null
                copyLastTextMs = position
                copyLowerBound = null
                copySuspicions = listOf(candidate)
                lastCopyEvidence = candidate to lookupKeys
                if (maybeSkipAd() || pendingCopySkip || skipDecisionBlocked() || adTimeline.isConsumed(candidate)) return@onCopyAd
                if (clicked && previous != null && start <= previous.startMs) {
                    locateCopyEnd(start)
                } else if ((!sharedAttempted || refine) && !contentSkipUndone) {
                    sharedAttempted = true
                    if (shared != null && shared.canVerify && (shared.strongIdentity || shared.tail.isNotEmpty())) {
                        adPerformance?.detected("shared-verify", 1)
                        locateCopyEnd(start, shared)
                    } else {
                        locateCopyEnd(start, confirmedCopy = true)
                    }
                }
            },
            onCopyAdEnd = { end ->
                reusableOpening = null
                copyLowerBound = end
                maybeSkipAd()
            },
            onCopyAdCancel = { resetCopyAd() },
            canReportDiagnostics = ::canObserveAdFrame,
            onRuleEvidence = { at, matches, _ ->
                val confirmedRuleVisible = matches.isNotEmpty()
                val request = copyRequest
                if (request != null && copyRuleConfirmed) {
                    val ruleStillActive = if (confirmedRuleVisible) {
                        copyRuleMisses = 0
                        copyLastTextMs = maxOf(copyLastTextMs, at)
                        true
                    } else {
                        copyRuleMisses++
                        copyRuleMisses <= 2
                    }
                    request.observe(mapOf(at to ruleStillActive))
                } else if (confirmedRuleVisible && request == null && state.value.previewAds && !contentSkipUndone &&
                    canCaptureAdFrame() && adFrameVisible?.invoke() == true) {
                    val start = matches.minOf { it.startMs }
                    val keys = matches.map { "user-rule:${it.snapshotVersion}:${it.ruleId}" }.toSet()
                    val endpointKey = LocalRuleAdEndpointCache.signature(matches)
                    copyRuleConfirmed = true
                    copyRuleStartMs = start
                    localRuleEndpointKey = endpointKey
                    copyRuleMisses = 0
                    copySignatureKeys = keys
                    copyLastTextMs = at
                    copySuspicions = listOf(AdSegment(start, maxOf(start + 1L, at + 1L)))
                    lastCopyEvidence = copySuspicions.first() to keys
                    val openingSplice = detectedAds.openingSplice?.takeIf {
                        it.segment.startMs == 0L && at in 0L until it.segment.endMs &&
                            it.segment.endMs <= manager.duration &&
                            manager.currentPosition in 0L until it.segment.endMs
                    }
                    if (openingSplice != null) {
                        observedHlsOpening = openingSplice
                        if (!adDiagnostics.fastReuseEnabled) confirmedHlsOpening = openingSplice
                    }
                    val configuredDurationSeconds = matches.asSequence()
                        .filter { it.startMs == start }
                        .mapNotNull { it.adDurationSeconds }
                        .firstOrNull()
                    if (configuredDurationSeconds != null) {
                        val target = start + configuredDurationSeconds * 1_000L
                        if (target > manager.currentPosition && target <= manager.duration && manager.isPlaying &&
                            state.value.detectAds && state.value.adMarkStart == null && !skipDecisionBlocked()) {
                            val segment = AdSegment(start, target)
                            skippedSuspicions += segment
                            adPerformance?.detected("local-rule-configured-duration", 1)
                            skipAd(segment, manager.currentPosition, remember = true, signature = keys,
                                source = AdJumpSource.LOCAL_RULE)
                        }
                    } else if (!maybeSkipAd()) {
                        val learned = if (adDiagnostics.fastReuseEnabled) endpointKey?.let {
                            localRuleEndpointCache.find(it, System.currentTimeMillis())
                        } else null
                        val target = learned?.let { start + it.offsetMs }
                        if (target != null && target > manager.currentPosition && target <= manager.duration &&
                            manager.isPlaying && state.value.detectAds && state.value.adMarkStart == null &&
                            !skipDecisionBlocked()) {
                            val segment = AdSegment(start, target)
                            val endpointDecision = AdPlaybackDecision.evaluate(
                                manager.currentPosition, manager.duration, reusableAdEvidence(manager.currentPosition),
                                liveAdEvidence() + AdJumpEvidence(segment, AdJumpSource.LOCAL_RULE_REUSE),
                            )
                            if ((endpointDecision as? AdJumpDecision.Ready)?.evidence?.segment == segment) {
                                skippedSuspicions += segment
                                adPerformance?.detected("local-rule-endpoint-reuse", 1)
                                skipAd(segment, manager.currentPosition, remember = true, signature = keys,
                                    source = AdJumpSource.LOCAL_RULE_REUSE, localRuleKey = endpointKey, localRuleAnchor = start)
                            } else {
                                locateCopyEnd(start, ruleConfirmed = true)
                            }
                        } else {
                            locateCopyEnd(start, ruleConfirmed = true)
                        }
                    }
                    copyRequest?.observe(mapOf(at to true))
                }
            },
            onCopySample = { at, matched ->
                copyRequest?.observe(mapOf(at to matched))
            },
            isKnownOpening = { at, keys ->
                val shared = sharedAdCache.findMatch(keys, System.currentTimeMillis())
                shared?.reusableOpening == true && shared.durationMs - at > 1_500L
            },
        )
    }

    private fun locateCopyEnd(
        startMs: Long, automaticMatch: AdSharedAdCache.LengthMatch? = null, ruleConfirmed: Boolean = false,
        confirmedCopy: Boolean = false,
    ) {
        if (!state.value.previewAds && !confirmedCopy && !ruleConfirmed) return
        val nowMs = SystemClock.elapsedRealtime()
        val shared = automaticMatch ?: sharedAdCache.findMatch(copySignatureKeys, System.currentTimeMillis())
        val locatorMatch = if (confirmedCopy && (shared == null || !shared.canVerify || !shared.strongIdentity && shared.tail.isEmpty())) null else shared
        val request = copyRequest ?: CopyAdLocator(startMs, nowMs, locatorMatch?.durationMs, locatorMatch)
        copyEndConfirmed = confirmedCopy || ruleConfirmed
        if (automaticMatch == null && !confirmedCopy && !ruleConfirmed) {
            val position = manager.currentPosition
            val opening = request.reusableOpeningAt(position, manager.duration, copyLastTextMs)
                .takeUnless { adDiagnostics.fastReuseEnabled }
            if (opening != null && copyLowerBound == null) {
                adPerformance?.detected("shared-click", 1)
                skipAd(opening, position, remember = true, force = true,
                    signature = copySignatureKeys, reused = true)
                return
            }
            if (pendingCopySkip) {
                mutableState.update { it.copy(adSkipPending = true) }
                return
            }
        }
        copyGuard = request
        val session = manager.adSession
        val identity = manager.adPreviewMedia()?.identity ?: url ?: return
        copyRequest = request
        mutableState.update { it.copy(adSkipPending = automaticMatch == null && !ruleConfirmed && !confirmedCopy) }
        if (!ruleConfirmed && !confirmedCopy) {
            stopCacheFill()
            previewJob?.cancel()
            NgVideoPreload.suspendBackground()
        }
        copySkipWatchdog = scope.launch {
            try {
                while (isActive && copyRequest === request && manager.adSession === session &&
                    (manager.adPreviewMedia()?.identity ?: url) == identity && canInspectAdFrame()) {
                    val now = SystemClock.elapsedRealtime()
                    val lowerBound = copyLowerBound
                    val lastTextMs = copyLastTextMs
                    val position = manager.currentPosition
                    if (request.expired(now) || !request.canStillSkip(position) ||
                        lowerBound != null && position >= lowerBound + 8_000L) break
                    val usePreview = previewIdentity == identity
                    val pictures = playbackPictures + if (usePreview) previewPictures else emptyList()
                    val audio = (if (usePreview) previewAudio else emptyMap()) + manager.adAudioSnapshot()?.second.orEmpty()
                    val revision = request.revision
                    val automatic = !state.value.adSkipPending
                    val ruleConfirmed = copyRuleConfirmed || confirmedCopy
                    val end = withContext(Dispatchers.Default) {
                        request.locateEvidence(pictures, audio, lastTextMs, lowerBound, automatic, ruleConfirmed)
                    }
                    if (request !== copyRequest || manager.adSession !== session || (manager.adPreviewMedia()?.identity ?: url) != identity) break
                    if (lowerBound != copyLowerBound || revision != request.revision || automatic != !state.value.adSkipPending) continue
                    val current = manager.currentPosition
                    if (end?.audioVerified == true && end.positionMs < manager.duration && !contentSkipUndone) {
                        rememberVerifiedAudioMatches(listOf(AdSegment(request.startMs, end.positionMs)), audio)
                    }
                    val target = request.confirmedTarget(SystemClock.elapsedRealtime(), current, end?.positionMs, copyLastTextMs)
                    if (target != null && target <= manager.duration && manager.isPlaying) {
                        val segment = AdSegment(request.startMs, target)
                        if (automatic && (contentSkipUndone || skipDecisionBlocked() || adTimeline.isConsumed(segment))) break
                        val tail = ContentAdDetector.learnTail(segment, audio)
                        if (automatic && adDiagnostics.fastReuseEnabled) {
                            this@VideoPlaybackBridge.confirmedCopy = ConfirmedCopy(segment, copySignatureKeys, tail)
                            clearPendingCopySkip()
                            maybeSkipAd()
                            return@launch
                        }
                        skippedSuspicions += segment
                        adPerformance?.detected(if (automatic) "shared-verified" else "copy-end", 1)
                        skipAd(segment, current, remember = true, force = !automatic, signature = copySignatureKeys, tail = tail,
                            source = if (copyRuleConfirmed) AdJumpSource.LOCAL_RULE else AdJumpSource.COPY_VERIFIED,
                            localRuleKey = localRuleEndpointKey, localRuleAnchor = copyRuleStartMs)
                        return@launch
                    }
                    if (automatic && end != null && end.positionMs > copyLastTextMs && current >= end.positionMs &&
                        current - end.positionMs <= 5_000L && !contentSkipUndone) {
                        val segment = AdSegment(request.startMs, end.positionMs)
                        val tail = ContentAdDetector.learnTail(segment, audio)
                        rememberSkipInterval(segment, current, copySignatureKeys, tail, localRuleEndpointKey, copyRuleStartMs)
                        adPerformance?.detected("shared-endpoint-learned", 1)
                        return@launch
                    }
                    scanCopyWindow(request)
                    delay(500)
                }
            } finally {
                if (copyRequest === request) {
                    adPerformance?.detected("copy-no-target", 1)
                    if (state.value.adSkipPending) {
                        sharedAttempted = true
                        AppLog.put("未能确认广告结尾，已停止本次跳过", toast = true)
                    }
                    clearPendingCopySkip()
                }
            }
        }
    }

    private fun scanCopyWindow(request: CopyAdLocator) {
        if ((!state.value.previewAds && !copyEndConfirmed) || adScanBusy || !canStartBackgroundVideo() ||
            cacheFillJob?.isCompleted == false || NgVideoPreload.hasBackgroundWork || adFrameVisible?.invoke() != true) return
        val media = manager.adPreviewMedia() ?: return
        val now = SystemClock.elapsedRealtime()
        val window = request.nextWindow(now, manager.currentPosition, manager.bufferedPosition, manager.duration) ?: return
        val cacheOnly = media.cachedWindow(window, window.endMs - window.startMs) != null
        if (!cacheOnly && media.hasSegmentCache && (!isWifiConnected() || connectivity.isActiveNetworkMetered)) return
        val session = manager.adSession
        copyBoundaryJob = scope.launch {
            val samples = adPreview.scanForward(media, window, picture = true, cacheOnly = cacheOnly, inspectCopy = true)
            if (!isActive || copyRequest !== request || manager.adSession !== session ||
                manager.adPreviewMedia()?.identity != media.identity || (!state.value.previewAds && !copyEndConfirmed)) return@launch
            if (samples == null) {
                request.failed(SystemClock.elapsedRealtime())
                return@launch
            }
            if (previewIdentity != media.identity) clearAdPreview()
            previewIdentity = media.identity
            val oldest = request.startMs - 2_000L
            previewAudio = previewAudio.filterKeys { it >= oldest } + samples.audio
            previewPictures = (previewPictures + samples.pictures).filter { it.positionMs >= oldest }
                .distinctBy { it.positionMs / 240 }.sortedBy { it.positionMs }
            request.observe(samples.copyReadings)
            request.scanned(window)
        }
    }

    private fun resetCopyAd() {
        clearPendingCopySkip()
        copyLowerBound = null
        copyLastTextMs = 0L
        copyRuleConfirmed = false
        copyEndConfirmed = false
        copyRuleStartMs = null
        copyRuleMisses = 0
        sharedAttempted = false
        copyGuard = null
        confirmedCopy = null
        reusableOpening = null
        copySuspicions = emptyList()
        copySignatureKeys = emptySet()
        setSuspectedAd(null)
    }

    private fun clearPendingCopySkip() {
        copyRequest = null
        copyEndConfirmed = false
        copySkipWatchdog?.cancel()
        copySkipWatchdog = null
        copyBoundaryJob?.cancel()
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

    private fun canObserveAdFrame(): Boolean =
        canCaptureAdFrame() && !state.value.buffering && manager.isPlaying &&
            captureAdFrame != null && adFrameVisible?.invoke() == true && skipSeekTarget == null

    private val adScanBusy: Boolean
        get() = previewJob?.isCompleted == false || adLearningJob?.isCompleted == false || copyBoundaryJob?.isCompleted == false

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

    private fun canPreloadNext(): Boolean {
        val current = state.value
        return firstFrameRendered && current.prepared && !current.ended && current.error == null &&
            !framePreview.state.value.visible && current.adMarkStart == null &&
            NgVideoPreload.eligible(manager, current.preparing || current.resolvingEpisode || current.buffering)
    }

    private fun updateBackgroundVideo(canPreload: Boolean): Boolean {
        val headroom = bufferAheadMs()
        if (backgroundVideoBlocked(headroom)) {
            interruptBackgroundVideo(coolDown = true, cancelLearning = adLearningScanning, keepPreload = canPreload)
            return false
        }
        if (stablePlaybackSince == null) stablePlaybackSince = SystemClock.elapsedRealtime()
        return canStartBackgroundVideo(headroom)
    }

    private fun interruptBackgroundVideo(coolDown: Boolean = false, cancelLearning: Boolean = true,
                                         keepPreload: Boolean = false) {
        stopCacheFill()
        stablePlaybackSince = null
        if (coolDown && previewJob?.isActive == true) {
            val retryAt = SystemClock.elapsedRealtime() + 15_000
            previewNextAttempt = maxOf(previewNextAttempt, retryAt)
            openingAudioRetryAt = maxOf(openingAudioRetryAt, retryAt)
        }
        previewJob?.cancel()
        copyBoundaryJob?.cancel()
        if (cancelLearning) adLearningJob?.cancel()
        if (!keepPreload) NgVideoPreload.suspendBackground()
    }

    fun markAdBoundary(): String {
        if (url.isNullOrBlank()) return "请先打开要标记的视频"
        val duration = manager.duration
        if (!state.value.prepared || !manager.canSeek || manager.isLive || duration <= 0) return "仅可标记已加载的点播视频"
        val position = manager.currentPosition.coerceIn(0, duration)
        val start = state.value.adMarkStart
        if (start == null) {
            manualSignature = lastCopyEvidence?.takeIf { (ad, _) -> position in ad.startMs until ad.endMs }
                ?.second.orEmpty()
            interruptBackgroundVideo()
            resetCopyAd()
            frameAdScanner.reset()
            mutableState.update { it.copy(adMarkStart = position) }
            return "已标记广告开始，拖动进度条后再标记结束"
        }
        if (position <= start) return "广告结束时间必须晚于开始时间"
        if (start == 0L && position == duration) return "请选择广告片段范围"
        val segment = AdSegment(start, position)
        val segments = mergeAdSegments(manualAds.filterNot { it.startMs == start } + segment)
        val now = System.currentTimeMillis()
        val markedKeys = manualSignature
        manualSignature = emptySet()
        if (adDiagnostics.fastReuseEnabled) {
            matchingOpeningSplice(segment)?.let { rememberSplice(it, now) }
            rememberVersionedSegments(listOf(segment))
        }
        if (markedKeys.isNotEmpty() && sharedAdCache.remember(markedKeys, segment, now,
                ContentAdDetector.learnTail(segment, manager.adAudioSnapshot()?.second.orEmpty()), manual = true)) {
            persistSharedAdCache()
        }
        currentSkipCacheKey?.let { key ->
            val stale = cachedAdSegments.filter { it.startMs < position && it.endMs > start }
            if (stale.isNotEmpty()) {
                stale.forEach { adSkipCache.forget(key, it.startMs) }
                cachedAdSegments = cachedAdSegments - stale.toSet()
                persistSkipCache()
            }
        }
        // 手动标记本身就是用户确认过的完整广告区间，结束标记后立即保存。
        // 之前这里只保存了声音/文案特征，重开同一视频时只能等实时检测到广告后段，
        // 所以“已标记广告”的跳过入口会出现得太晚。
        currentSkipCacheKey?.let { key ->
            if (adSkipCache.remember(key, segment, now)) persistSkipCache()
        }
        manualAds = segments
        rebuildAdTimeline()
        mutableState.update { it.copy(adMarkStart = null, manualAdCount = segments.size) }
        return learnAdAudio(segment, markedKeys, now)
    }

    fun cancelAdMark() {
        manualSignature = emptySet()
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
            val manual = manualAds.firstOrNull { position in it.startMs until it.endMs && !adTimeline.isConsumed(it) }
            if (manual != null) {
                skipAd(manual, position, source = AdJumpSource.MANUAL)
                return true
            }
            if (!autoDetectOff) {
                if (adDiagnostics.fastReuseEnabled) {
                    if (tryVerifiedAdJump(position)) return true
                } else if (tryLegacyAdJump(position)) return true
            }
        }
        if (autoDetectOff) return false
        val reusable = reusableOpening?.endMs?.let { it in (position + 1_501L)..manager.duration } == true
        // 主体文案消失后只允许已发起的定位继续核验，不在正片上延长跳过按钮。
        val copyCandidates = if (copyLowerBound == null && state.value.previewAds && copySuspicions.isNotEmpty() &&
            (reusable || manager.adPreviewMedia() != null)) copySuspicions else emptyList()
        val candidate = (copyCandidates + detectedAds.suspected + previewSuspicions + playbackSuspicions).firstOrNull {
            state.value.adMarkStart == null && position >= it.startMs && position < it.endMs && it !in skippedSuspicions &&
                (if (it in copyCandidates) copyGuard?.canStillSkip(position) != false else allowsCopyJump(it))
        }
        setSuspectedAd(candidate)
        return false
    }

    private fun matchesLocalRuleAudio(position: Long, segment: AdSegment): Boolean {
        val ruleStart = copyRuleStartMs ?: return false
        return copyRequest != null && copyRuleConfirmed && copyRuleMisses <= 2 &&
            AdPlaybackDecision.localRuleMatchesAudio(position, ruleStart, copyLastTextMs, segment)
    }
    private fun liveAdEvidence(): List<AdJumpEvidence> = buildList {
        detectedAds.confirmed.forEach { add(AdJumpEvidence(it, AdJumpSource.HLS)) }
        sourceSkipSegments.forEach { add(AdJumpEvidence(it, AdJumpSource.SOURCE_SKIP)) }
        if (!contentSkipUndone) {
            observedHlsOpening?.segment?.let {
                add(AdJumpEvidence(it, if (copyRuleConfirmed) AdJumpSource.LOCAL_RULE_HLS else AdJumpSource.HLS_COPY))
            }
            (previewMatches + playbackMatches).forEach { segment ->
                add(AdJumpEvidence(segment, if (matchesLocalRuleAudio(manager.currentPosition, segment))
                    AdJumpSource.LOCAL_RULE_AUDIO else AdJumpSource.AUDIO))
            }
            confirmedCopy?.let {
                add(AdJumpEvidence(it.segment, if (it.keys.any { key -> key.startsWith("user-rule:") }) AdJumpSource.LOCAL_RULE else AdJumpSource.COPY_VERIFIED))
            }
        }
        frameAds.forEach { if (allowsCopyJump(it)) add(AdJumpEvidence(it, AdJumpSource.COUNTDOWN)) }
    }

    private fun reusableAdEvidence(position: Long): List<AdJumpEvidence> = buildList {
        if (contentSkipUndone) return@buildList
        verifiedOpeningSplice()?.segment?.let { add(AdJumpEvidence(it, AdJumpSource.HLS_REUSE)) }
        versionedSkipCacheKey()?.let { version ->
            adSkipCache.segmentsFor(version, manager.duration, System.currentTimeMillis()).forEach {
                add(AdJumpEvidence(it, AdJumpSource.SAME_VIDEO))
            }
        }
        verifiedAudioOpening?.takeIf {
            state.value.previewAds && canObserveAdFrame() && adDiagnostics.hasFreshRuleCandidate(position) &&
                matchesKnownOpeningEnd(it) && position < it.endMs
        }?.let { add(AdJumpEvidence(it.segment, AdJumpSource.AUDIO_REUSE)) }
        val copy = copySuspicions.firstOrNull { position in it.startMs until it.endMs }
        val sharedLength = copy?.let {
            sharedAdCache.findMatch(copySignatureKeys, System.currentTimeMillis())
                ?.takeIf { match -> match.canVerify && (match.strongIdentity || match.tail.isNotEmpty()) &&
                    (match.manual || match.verified) }
                ?.let { match ->
                    val start = match.anchor(it.startMs)
                    val end = start + match.durationMs
                    AdSegment(start, end).takeIf { segment ->
                        segment.startMs >= 0L && segment.endMs <= manager.duration && position in segment.startMs until segment.endMs
                    }
                }
        }
        (sharedLength ?: reusableOpening?.takeIf { opening ->
            copy != null && position in opening.startMs until opening.endMs
        })?.let { add(AdJumpEvidence(it, AdJumpSource.COPY_REUSE)) }
    }

    private fun tryVerifiedAdJump(position: Long): Boolean {
        val decision = AdPlaybackDecision.evaluate(position, manager.duration,
            reusableAdEvidence(position).filterNot { adTimeline.isConsumed(it.segment) },
            liveAdEvidence(),
        )
        val chosen = when (decision) {
            is AdJumpDecision.Ready -> decision.evidence
            is AdJumpDecision.Blocked -> {
                adDiagnostics.endpointChecked(position, when (decision.reason) {
                    AdJumpBlock.NO_ENDPOINT -> AdEndpointStatus.WAITING
                    AdJumpBlock.CONFLICTING_ENDPOINTS -> AdEndpointStatus.CONFLICT
                    AdJumpBlock.ENDPOINT_PASSED -> AdEndpointStatus.PASSED
                })
                return false
            }
        }
        val copy = confirmedCopy
        if (adTimeline.isConsumed(chosen.segment)) {
            adDiagnostics.endpointChecked(position, AdEndpointStatus.CONSUMED)
            return false
        }
        val spliceUsed = when (chosen.source) {
            AdJumpSource.HLS_REUSE -> verifiedOpeningSplice()
            AdJumpSource.HLS_COPY, AdJumpSource.LOCAL_RULE_HLS -> observedHlsOpening
            AdJumpSource.HLS -> matchingOpeningSplice(chosen.segment)?.also { rememberSplice(it, System.currentTimeMillis()) }
            AdJumpSource.AUDIO -> verifiedOpeningSplice()?.takeIf { it.segment == chosen.segment }
            else -> null
        }
        if (chosen.source == AdJumpSource.HLS || chosen.source == AdJumpSource.HLS_COPY ||
            chosen.source == AdJumpSource.LOCAL_RULE_HLS) {
            rememberVersionedSegments(listOf(chosen.segment))
        }
        if (chosen.source == AdJumpSource.COPY_REUSE) {
            skippedSuspicions += chosen.segment
            adPerformance?.detected("shared-reuse", 1)
            skipAd(chosen.segment, position, remember = true, signature = copySignatureKeys, reused = true, source = chosen.source)
        } else if (chosen.source == AdJumpSource.HLS_COPY) {
            skipAd(chosen.segment, position, remember = true, signature = copySignatureKeys, source = chosen.source)
        } else if (chosen.source == AdJumpSource.LOCAL_RULE_HLS) {
            skipAd(chosen.segment, position, remember = true, localRuleKey = localRuleEndpointKey,
                localRuleAnchor = copyRuleStartMs, source = chosen.source)
        } else if ((chosen.source == AdJumpSource.COPY_VERIFIED || chosen.source == AdJumpSource.LOCAL_RULE) && copy != null) {
            skippedSuspicions += chosen.segment
            adPerformance?.detected(if (chosen.source == AdJumpSource.LOCAL_RULE) "local-rule-verified" else "shared-verified", 1)
            skipAd(chosen.segment, position, remember = true, signature = copy.keys, tail = copy.tail, source = chosen.source, localRuleKey = localRuleEndpointKey, localRuleAnchor = copyRuleStartMs)
        } else if (chosen.source == AdJumpSource.LOCAL_RULE_AUDIO) {
            skippedSuspicions += chosen.segment
            adPerformance?.detected("local-rule-audio-endpoint", 1)
            // Learn only for this media version; a generic user rule may match ads of different lengths.
            skipAd(chosen.segment, position, remember = true, source = chosen.source,
                localRuleKey = localRuleEndpointKey, localRuleAnchor = copyRuleStartMs)
        } else {
            skipAd(chosen.segment, position, source = chosen.source)
        }
        if (spliceUsed != null) {
            if (chosen.source == AdJumpSource.HLS_COPY || chosen.source == AdJumpSource.LOCAL_RULE_HLS) {
                rememberSplice(spliceUsed, System.currentTimeMillis())
            }
            lastSkippedHlsOpeningKey = spliceUsed.cacheKey
        }
        return true
    }

    private fun tryLegacyAdJump(position: Long): Boolean {
        val hlsOpening = confirmedHlsOpening
        val hlsSegment = hlsOpening?.segment
        if (!contentSkipUndone && hlsSegment != null && position in hlsSegment.startMs until hlsSegment.endMs &&
            !adTimeline.isConsumed(hlsSegment) && hlsSegment.endMs <= manager.duration) {
            adPerformance?.detected("hls-opening", 1)
            val live = observedHlsOpening == hlsOpening
            if (live) rememberVersionedSegments(listOf(hlsSegment))
            skipAd(hlsSegment, position, remember = live, signature = if (live) copySignatureKeys else emptySet(),
                reused = !live, source = if (!live) AdJumpSource.HLS_REUSE
                    else if (copyRuleConfirmed) AdJumpSource.LOCAL_RULE_HLS else AdJumpSource.HLS_COPY,
                localRuleKey = localRuleEndpointKey, localRuleAnchor = copyRuleStartMs)
            lastSkippedHlsOpeningKey = hlsOpening.cacheKey
            return true
        }
        val ruleAudio = (previewMatches + playbackMatches).firstOrNull { matchesLocalRuleAudio(position, it) }
        if (ruleAudio != null) {
            adPerformance?.detected("local-rule-audio-endpoint", 1)
            skipAd(ruleAudio, position, remember = true, source = AdJumpSource.LOCAL_RULE_AUDIO)
            return true
        }
        val opening = adTimeline.automaticOpening(reusableOpening, position, true, contentSkipUndone)
        if (opening != null && opening.endMs <= manager.duration &&
            canCaptureAdFrame() && adFrameVisible?.invoke() == true &&
            copySuspicions.any { position in it.startMs until it.endMs }) {
            adPerformance?.detected("shared-auto", 1)
            skipAd(opening, position, remember = true, signature = copySignatureKeys, reused = true)
            return true
        }
        val sourceSkip = sourceSkipSegments.firstOrNull {
            position in it.startMs until it.endMs && it.endMs <= manager.duration &&
                !adTimeline.isConsumed(it)
        }
        if (sourceSkip != null) {
            skipAd(sourceSkip, position, source = AdJumpSource.SOURCE_SKIP)
            return true
        }
        val segment = adTimeline.peekSegmentAt(position)?.takeIf(::allowsCopyJump) ?: return false
        skipAd(segment, position)
        return true
    }

    private fun allowsCopyJump(segment: AdSegment): Boolean = copyGuard?.allowsTimelineJump(segment) != false

    private fun setSuspectedAd(segment: AdSegment?) {
        if (segment == suspectedAd) return
        suspectedAd = segment
        adDiagnostics.legacyHint(manager.currentPosition, segment != null)
        mutableState.update { it.copy(canSkipSuspectedAd = segment != null) }
    }

    fun skipSuspectedAd() {
        val segment = suspectedAd ?: return
        val position = manager.currentPosition
        if (position < segment.startMs || position >= segment.endMs) return
        if (segment in copySuspicions) {
            if (state.value.previewAds) locateCopyEnd(segment.startMs)
            return
        }
        if (!allowsCopyJump(segment)) return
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

    private fun versionedSkipCacheKey(): String? {
        val source = currentSkipCacheKey ?: return null
        val tag = manager.adPreviewMedia()?.strongVersionTag ?: return null
        return "versioned:$source:${MD5Utils.md5Encode(tag)}"
    }

    /** 持久化跳过区间缓存。 */
    private fun persistSkipCache() {
        adPreferences.edit().putString(SKIP_CACHE_PREF_KEY, adSkipCache.serialize()).apply()
    }

    /** 当前片源就绪后，从缓存读出区间注入时间线，实现零检测直接跳过。
     * 手动标记的区间也在结束标记时写入这里，因此重开同一视频无需等待广告检测。
     */
    private fun loadCachedAdSegments() {
        if (sharedAdCache.discardShiftedOpenings(adSkipCache, System.currentTimeMillis())) {
            adPreferences.edit().putString(SKIP_CACHE_PREF_KEY, adSkipCache.serialize())
                .putString(SHARED_AD_PREF_KEY, sharedAdCache.serialize()).apply()
        }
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
        signature: Set<String> = emptySet(), tail: List<Int> = emptyList(), reused: Boolean = false,
        source: AdJumpSource = AdJumpSource.LEGACY, localRuleKey: String? = null, localRuleAnchor: Long? = null,
    ) {
        if (!state.value.detectAds && !force && !manualAds.any { it == segment }) return
        if (!force && skipDecisionBlocked()) return
        if (!force && adTimeline.isConsumed(segment)) return
        val target = segment.endMs.coerceAtMost(manager.duration)
        if (target <= position) return
        val start = segment.startMs
        val usedProfile = if (source == AdJumpSource.AUDIO_REUSE) verifiedAudioOpening
        else if (start <= ContentAdDetector.AUDIO_STEP_MS && !sharedAdCache.openingAudio.isEmpty) {
            val scanned = previewAudio.takeIf { previewIdentity != null && previewIdentity == manager.adPreviewMedia()?.identity }.orEmpty()
            sharedAdCache.openingAudio.usedAt(segment, scanned + manager.adAudioSnapshot()?.second.orEmpty())
        } else null
        observeAdDiagnostics(adDiagnostics)
        adTimeline.consume(start, target)
        lastSkippedSignature = emptySet()
        lastSkippedLocalRuleEndpointKey = null
        seekTo(target, exact = true, legacyAd = true, adSource = source)
        lastSkippedAudioOpening = usedProfile
        skipSeekTarget = target
        skipSeekAt = SystemClock.elapsedRealtime()
        adSkipUndo = position
        mutableState.update { it.copy(canUndoAdSkip = true) }
        if (remember) {
            if (reused) lastSkippedSignature = signature
            rememberSkipInterval(AdSegment(start, target), position, if (reused) emptySet() else signature, tail, localRuleKey, localRuleAnchor)
        }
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
    private fun rememberSkipInterval(segment: AdSegment, position: Long, signature: Set<String>, tail: List<Int>, localRuleKey: String? = null, localRuleAnchor: Long? = null) {
        val now = System.currentTimeMillis()
        if (signature.isNotEmpty() &&
            sharedAdCache.remember(signature, segment, now, tail, verified = true)
        ) {
            persistSharedAdCache()
            lastSkippedSignature = signature
            adPerformance?.detected("shared-ad-save", 1)
        }
        if (adDiagnostics.fastReuseEnabled && localRuleKey != null && localRuleAnchor != null) {
            val offset = segment.endMs - localRuleAnchor
            if (localRuleEndpointCache.remember(localRuleKey, offset, now)) {
                adPreferences.edit().putString(LOCAL_RULE_ENDPOINT_PREF_KEY, localRuleEndpointCache.serialize()).apply()
                lastSkippedLocalRuleEndpointKey = localRuleKey
            }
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
        adDiagnostics.clearLearnedEndpoints()
        skipSeekTarget = null
        var changed = false
        lastSkippedHlsOpeningKey?.let { key ->
            adSkipCache.forget(key, position)
            adSkipCache.forget(verifiedSpliceKey(key), position)
            confirmedHlsOpening = null
            observedHlsOpening = null
            if (sharedAdCache.openingAudio.forgetSplice(key)) persistSharedAdCache()
            persistSkipCache()
        }
        lastSkippedAudioOpening?.let { profile ->
            if (sharedAdCache.openingAudio.forget(profile)) persistSharedAdCache()
        }
        verifiedAudioOpening = null
        lastSkippedLocalRuleEndpointKey?.let { key ->
            localRuleEndpointCache.forget(key)
            adPreferences.edit().putString(LOCAL_RULE_ENDPOINT_PREF_KEY, localRuleEndpointCache.serialize()).apply()
            lastSkippedLocalRuleEndpointKey = null
        }
        if (lastSkippedSignature.isNotEmpty()) {
            sharedAdCache.forget(lastSkippedSignature)
            persistSharedAdCache()
            lastSkippedSignature = emptySet()
            changed = true
        }
        versionedSkipCacheKey()?.let { key ->
            adSkipCache.forget(key, position)
            persistSkipCache()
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
        lastSkippedHlsOpeningKey = null
        lastSkippedAudioOpening = null
        mutableState.update { it.copy(canUndoAdSkip = false) }
    }

    fun speed(value: Float, temporary: Boolean = false) {
        if (!temporary) selectedSpeed = value
        manager.setSpeed(value, true)
        mutableState.update { it.copy(speed = value) }
    }
    fun restoreSpeed() = speed(selectedSpeed)
    fun next(offset: Int) = VideoPlay.upDurIndex(offset, this)
    fun retry() = VideoPlay.startPlay(this, refreshAddress = ListResultVideo.isDirectSession(VideoPlay.book))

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
    override fun onSeekPositionReported(positionMs: Long, adjusted: Boolean) {
        adDiagnostics.seekPositionReported(positionMs, adjusted)
    }
    override fun onSeekComplete() { mutableState.update { it.copy(seekRevision = it.seekRevision + 1) } }
    override fun onError(what: Int, extra: Int) {
        if (ListResultVideo.isDirectSession(VideoPlay.book) &&
            (extra == 401 || extra == 403 || extra == 404 || extra == 410)
        ) {
            if (playWhenReady && ListResultVideo.canRetryAddress()) {
                saveRecoveryPosition()
                AppLog.put("列表直达：播放地址不可用（HTTP $extra），重新解析一次")
                VideoPlay.startPlay(this, refreshAddress = true)
                return
            }
            failPlayback("播放地址不可用（HTTP $extra），请重试或切换线路")
            return
        }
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
                adDiagnostics.invalidateFrames()
                verifiedAudioOpening = null
                stopCacheFill()
                framePreview.stopPrefetch()
                adPerformance?.buffering(true)
                mutableState.update { it.copy(buffering = true) }
                if (adLearningScanning && adLearningJob?.isActive == true) AppLog.put("视频缓冲，已停止广告声音学习", toast = true)
                interruptBackgroundVideo(coolDown = true, cancelLearning = adLearningScanning)
                // 缓冲不会更换画面来源。保留 OCR 确认进度，冻结帧仍受播放位置间隔限制。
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
