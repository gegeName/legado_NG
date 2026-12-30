package io.legado.app.integration.manga

import androidx.compose.runtime.*
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.integration.image.NgOriginalImageResources
import io.legado.features.api.host.ResourcePriority
import io.legado.features.api.manga.TranslationFileLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Stable
internal class NgMangaTranslationDisplay {
    var result by mutableStateOf<TranslationFileLease?>(null, referentialEqualityPolicy())
    var failed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var translating by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    private var startedRetryRevision = 0

    fun retry() { revision++ }

    fun takeRetry(revision: Int): Boolean {
        if (revision == startedRetryRevision) return false
        startedRetryRevision = revision
        return true
    }
}

/** Resolves the cached or newly rendered translation for the visible page. */
@Composable
internal fun rememberNgMangaTranslation(book: Book?, url: String, chapterId: String, index: Int,
    enabled: Boolean, active: Boolean, settingsRevision: Int): NgMangaTranslationDisplay {
    val state = remember(book?.bookUrl, book?.origin, url, chapterId, index) { NgMangaTranslationDisplay() }
    val generation = remember(state, settingsRevision) { book?.let { NgOriginalImageResources.generation(it.bookUrl) } ?: 0L }
    val currentActive by rememberUpdatedState(active)
    val retryRevision = state.revision
    LaunchedEffect(state, enabled, settingsRevision, retryRevision) {
        state.failed = false
        if (!enabled || book == null) {
            state.result = null
            state.busy = false
            return@LaunchedEffect
        }
        var lease: TranslationFileLease? = null
        try {
            // Once resolved, keep the lease for this composed page across chapter/active changes.
            // Disposing the page or changing settings still releases it in finally.
            snapshotFlow { currentActive }.first { it }
            state.busy = true
            lease = NgMangaTranslationBridge.translate(
                book.copy(), url, chapterId, index, ResourcePriority.VISIBLE,
                force = state.takeRetry(retryRevision),
                generation = generation,
                onNeedsTranslation = { withContext(Dispatchers.Main.immediate) { state.translating = true } },
            )
            state.result = lease
            state.busy = false
            state.translating = false
            awaitCancellation()
        } catch (e: Exception) {
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            AppLog.put("漫画前台翻译失败 页=${index + 1}", e)
            state.failed = true
        } finally {
            state.result = null
            state.busy = false
            state.translating = false
            lease?.close()
        }
    }
    return state
}
