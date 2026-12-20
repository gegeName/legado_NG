package io.legado.app.integration.video

import android.os.SystemClock
import io.legado.app.constant.AppLog
import io.legado.app.help.http.BackstageWebView
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.features.adapter.WebVideoFeatures
import io.legado.features.api.source.VideoResource
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/** Host ports for the reference resolver: keep rule JS, decryption, cookies and HTTP options in NG. */
internal object NgLegadoVideoResolver {
    private const val RESOLVE_TIMEOUT_MS = 35_000L
    private const val CANDIDATE_TIMEOUT_MS = 15_000L

    suspend fun resolve(analyze: AnalyzeUrl, input: String, baseUrl: String, html: String?,
        headers: Map<String, String>): VideoResource = withTimeoutOrNull(RESOLVE_TIMEOUT_MS.milliseconds) {
        resolveInternal(analyze, input, baseUrl, html, headers)
    } ?: throw IllegalStateException("视频解析超时（${RESOLVE_TIMEOUT_MS / 1000}秒）")

    private suspend fun resolveInternal(analyze: AnalyzeUrl, input: String, baseUrl: String, html: String?,
        headers: Map<String, String>): VideoResource {
        val source = analyze.getSource()
        WebVideoFeatures.pluginSource(input)?.let { return it }
        val candidates = WebVideoFeatures.candidates(input)
            .mapIndexed { index, value -> index to value }
            .sortedWith(compareByDescending<Pair<Int, String>> {
                WebVideoFeatures.isDirectVideo(WebVideoFeatures.legacySource(it.second).url)
            }.thenBy { it.first })
            .map { it.second }
        AppLog.put("视频播放：规则解析得到 ${candidates.size} 个播放候选")
        for ((index, candidate) in candidates.withIndex()) {
            val startedAt = SystemClock.elapsedRealtime()
            val legacy = WebVideoFeatures.legacySource(candidate)
            val request = if (legacy.url == analyze.url || legacy.url == analyze.videoRuleInput()) analyze
                else analyze.forVideoUrl(legacy.url, headers + legacy.headers)
            val requestHeaders = linkedMapOf<String, String>().apply {
                putAll(headers); putAll(request.getRequestHeaders()); putAll(legacy.headers)
            }
            request.headerMap.putAll(requestHeaders)
            val pageBase = request.url.takeIf(WebVideoFeatures::isNetwork) ?: baseUrl
            val document = html ?: WebVideoFeatures.inlineHtml(request.url)
            // Reuse rendered HTML from the sniff pass instead of loading the same page again.
            var sniffResult: String? = null
            var sniffCompleted = false
            suspend fun <T> timed(stage: String, block: suspend () -> T): T {
                val stageStartedAt = SystemClock.elapsedRealtime()
                return try {
                    block()
                } finally {
                    AppLog.putDebug("视频解析：候选 ${index + 1}/${candidates.size} $stage ${SystemClock.elapsedRealtime() - stageStartedAt}ms")
                }
            }
            val resolved = try {
                withTimeoutOrNull(CANDIDATE_TIMEOUT_MS.milliseconds) {
                    WebVideoFeatures.resolveLegado(html ?: request.url, requestHeaders,
                        probe = {
                            timed("HTTP探测") {
                                request.getResponseAwait().use { response ->
                                    val type = response.body.contentType()?.toString().orEmpty()
                                    val text = if (type.contains("text/", true) || type.contains("json", true) ||
                                        type.contains("xml", true) || type.contains("javascript", true))
                                        response.peekBody(64L * 1024).string().trim() else ""
                                    WebVideoFeatures.Probe(response.request.url.toString(), type, text,
                                        response.request.headers.toMap(), response.isSuccessful)
                                }
                            }
                        },
                        sniff = {
                            timed("WebView嗅探") {
                                if (!sniffCompleted) {
                                    sniffCompleted = true
                                    sniffResult = BackstageWebView(url = if (document == null) request.url else pageBase,
                                        html = document, tag = source?.getKey(), source = source, headerMap = HashMap(requestHeaders),
                                        sourceRegex = WebVideoFeatures.resourceRegex, overrideUrlRegex = WebVideoFeatures.resourceRegex,
                                        javaScript = request.videoWebScript() ?: "setTimeout(() => {}, 2000); document.documentElement.outerHTML;",
                                        delayTime = maxOf(request.videoWebDelay(), 2000L)).getStrResponse().body
                                }
                                sniffResult
                            }
                        },
                        htmlFallback = {
                            timed("HTML回退") {
                                sniffResult?.takeIf(String::isNotBlank) ?: if (document == null) request.getStrResponseAwait(useWebView = true).body
                                else BackstageWebView(url = pageBase, html = document, tag = source?.getKey(), source = source,
                                    headerMap = HashMap(requestHeaders), javaScript = request.videoWebScript(),
                                    delayTime = request.videoWebDelay()).getStrResponse().body
                            }
                        }, log = { AppLog.put("视频播放：候选 ${index + 1}/${candidates.size} $it") })
                }
            } finally {
                AppLog.putDebug("视频解析：候选 ${index + 1}/${candidates.size} 总耗时 ${SystemClock.elapsedRealtime() - startedAt}ms")
            }
            if (resolved != null) return resolved
            AppLog.putDebug("视频解析：候选 ${index + 1}/${candidates.size} 超时或未命中")
        }
        throw IllegalArgumentException("视频规则、后台嗅探及 HTML 回退均未解析出媒体地址")
    }
}
