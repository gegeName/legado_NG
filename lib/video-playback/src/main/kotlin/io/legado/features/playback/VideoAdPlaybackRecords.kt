package io.legado.features.playback

import io.legado.features.adskip.AdJumpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class AdJumpStatus { REQUESTED, REACHED, UNCONFIRMED, INTERRUPTED }

enum class AdEndpointStatus(val label: String) {
    WAITING("没有可用终点，继续常规检测"),
    CONFLICT("检测到的终点不一致，未自动跳转"),
    PASSED("发现终点时，播放已过该位置，未自动跳转"),
    CONSUMED("本次播放已经处理过这个区间，未重复跳转"),
}

enum class AdEndpointStorage(val label: String) {
    MEDIA_VERSION("同一视频版本"), HLS_SPLICE("已验证的片头片单"), OPENING_AUDIO("片头头尾声音特征"),
}

internal data class AdEndpointCheck(val positionMs: Long, val status: AdEndpointStatus, val rulesVersion: Long)
internal data class AdLearnedEndpoint(val endMs: Long, val storage: AdEndpointStorage)

internal data class AdRuleCoverage(
    val name: String, val matchedTerms: List<String>, val totalTerms: Int, val confirmed: Boolean,
)

internal sealed interface AdPlaybackRecord {
    val id: Long

    data class RuleHit(
        override val id: Long, val positionMs: Long, val names: List<String>, val ruleCount: Int, val rulesVersion: Long,
        val enabledRuleCount: Int = ruleCount, val coverage: List<AdRuleCoverage> = emptyList(),
    ) : AdPlaybackRecord

    data class AdJump(
        override val id: Long, val fromMs: Long, val targetMs: Long,
        val status: AdJumpStatus = AdJumpStatus.REQUESTED,
        val reportedMs: Long? = null, val resumedAtMs: Long? = null,
        val source: AdJumpSource = AdJumpSource.LEGACY,
    ) : AdPlaybackRecord
}

internal data class AdPlaybackRecordState(
    val events: List<AdPlaybackRecord> = emptyList(),
    val checkedRulesVersion: Long? = null,
    val endpointCheck: AdEndpointCheck? = null,
    val learnedEndpoints: List<AdLearnedEndpoint> = emptyList(),
)

internal class VideoAdPlaybackRecords {
    private data class Pending(val requestedAtMs: Long, val record: AdPlaybackRecord.AdJump)

    private val mutableState = MutableStateFlow(AdPlaybackRecordState())
    val state = mutableState.asStateFlow()
    private var nextId = 0L
    private var pending: Pending? = null
    @Volatile private var recordingEnabled = true

    fun setRecordingEnabled(enabled: Boolean) {
        recordingEnabled = enabled
        if (!enabled) pending = null
    }

    fun newMedia() {
        pending = null
        mutableState.value = AdPlaybackRecordState()
    }

    fun rulesChecked(version: Long) {
        if (!recordingEnabled) return
        val current = state.value
        if (current.checkedRulesVersion != version) mutableState.value = current.copy(checkedRulesVersion = version)
    }

    fun ruleHit(
        positionMs: Long, names: List<String>, count: Int, version: Long,
        enabledRuleCount: Int = count, coverage: List<AdRuleCoverage> = emptyList(),
    ) {
        if (!recordingEnabled) return
        append(AdPlaybackRecord.RuleHit(nextId++, positionMs, names.toList(), count, version, enabledRuleCount, coverage))
    }

    fun endpointChecked(positionMs: Long, status: AdEndpointStatus, rulesVersion: Long) {
        if (!recordingEnabled) return
        val current = state.value
        if (current.endpointCheck?.let { it.status == status && it.rulesVersion == rulesVersion } == true) return
        mutableState.value = current.copy(endpointCheck = AdEndpointCheck(positionMs, status, rulesVersion))
    }

    fun endpointLearned(endMs: Long, storage: AdEndpointStorage) {
        if (!recordingEnabled) return
        val current = state.value
        val learned = AdLearnedEndpoint(endMs, storage)
        if (learned in current.learnedEndpoints) return
        mutableState.value = current.copy(learnedEndpoints = listOf(learned) + current.learnedEndpoints.take(2))
    }

    fun clearLearnedEndpoints() {
        val current = state.value
        if (current.learnedEndpoints.isNotEmpty()) mutableState.value = current.copy(learnedEndpoints = emptyList())
    }

    fun seekRequested(
        fromMs: Long, targetMs: Long, isAd: Boolean, nowMs: Long, source: AdJumpSource = AdJumpSource.LEGACY,
    ) {
        if (!recordingEnabled) return
        if (expire(nowMs)) finish(AdJumpStatus.INTERRUPTED)
        val current = state.value
        if (current.endpointCheck != null) mutableState.value = current.copy(endpointCheck = null)
        if (!isAd) return
        val record = AdPlaybackRecord.AdJump(nextId++, fromMs, targetMs, source = source)
        pending = Pending(nowMs, record)
        append(record)
    }

    fun seekReported(positionMs: Long, nowMs: Long): AdPlaybackRecord.AdJump? {
        if (!recordingEnabled) return null
        if (!expire(nowMs)) return null
        val current = pending ?: return null
        val updated = current.record.copy(reportedMs = positionMs)
        pending = current.copy(record = updated)
        replace(updated)
        return updated
    }

    fun observeProgress(positionMs: Long, playing: Boolean, nowMs: Long) {
        if (!recordingEnabled) return
        if (!expire(nowMs)) return
        val record = pending?.record ?: return
        val reported = record.reportedMs ?: return
        // A seek callback may report the requested position before playback resumes there.
        if (playing && reported >= record.targetMs && positionMs > record.targetMs) {
            finish(AdJumpStatus.REACHED, positionMs)
        }
    }

    private fun expire(nowMs: Long): Boolean {
        val current = pending ?: return false
        if (nowMs - current.requestedAtMs < CONFIRM_WINDOW_MS) return true
        finish(AdJumpStatus.UNCONFIRMED)
        return false
    }

    private fun finish(status: AdJumpStatus, resumedAtMs: Long? = null) {
        val record = pending?.record ?: return
        pending = null
        replace(record.copy(status = status, resumedAtMs = resumedAtMs))
    }

    private fun append(record: AdPlaybackRecord) {
        val current = state.value
        mutableState.value = current.copy(events = listOf(record) + current.events.take(MAX_RECORDS - 1))
    }

    private fun replace(record: AdPlaybackRecord.AdJump) {
        val current = state.value
        mutableState.value = current.copy(events = current.events.map { if (it.id == record.id) record else it })
    }

    companion object {
        const val MAX_RECORDS = 20
        private const val CONFIRM_WINDOW_MS = 8_000L
    }
}
