package io.legado.features.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAdPlaybackRecordsTest {
    @Test fun ruleMatchAloneDoesNotCreateAJump() {
        val records = VideoAdPlaybackRecords()
        records.rulesChecked(3)
        records.ruleHit(1_200, listOf("推广词"), 1, version = 3)
        val hit = records.state.value.events.single() as AdPlaybackRecord.RuleHit
        assertEquals(listOf("推广词"), hit.names)
        assertEquals(3L, hit.rulesVersion)
        assertEquals(3L, records.state.value.checkedRulesVersion)
    }

    @Test fun aSeekCallbackAloneDoesNotConfirmASkip() {
        val records = VideoAdPlaybackRecords()
        records.seekRequested(5_000, 30_000, isAd = true, nowMs = 10)
        records.seekReported(30_000, nowMs = 100)
        records.observeProgress(30_000, playing = true, nowMs = 101)
        records.observeProgress(30_100, playing = false, nowMs = 201)
        assertEquals(AdJumpStatus.REQUESTED, records.jump().status)
        records.observeProgress(30_240, playing = true, nowMs = 401)
        assertEquals(AdJumpStatus.REACHED, records.jump().status)
        assertEquals(30_240L, records.jump().resumedAtMs)
    }

    @Test fun adjustedSeekShortOfTargetIsNotConfirmedAndCanExpire() {
        val records = VideoAdPlaybackRecords()
        records.seekRequested(5_000, 30_000, isAd = true, nowMs = 10)
        records.seekReported(30_000, nowMs = 20)
        records.seekReported(26_000, nowMs = 100)
        records.observeProgress(30_100, playing = true, nowMs = 5_000)
        assertEquals(AdJumpStatus.REQUESTED, records.jump().status)
        records.observeProgress(31_000, playing = true, nowMs = 8_010)
        assertEquals(AdJumpStatus.UNCONFIRMED, records.jump().status)
        assertEquals(26_000L, records.jump().reportedMs)
    }

    @Test fun ordinarySeeksDoNotAppearAndCancelPendingConfirmation() {
        val records = VideoAdPlaybackRecords()
        records.seekRequested(1_000, 2_000, isAd = false, nowMs = 1)
        assertTrue(records.state.value.events.isEmpty())
        records.seekRequested(5_000, 30_000, isAd = true, nowMs = 10)
        records.seekRequested(30_000, 12_000, isAd = false, nowMs = 100)
        records.seekReported(12_000, nowMs = 120)
        assertEquals(AdJumpStatus.INTERRUPTED, records.jump().status)
        assertEquals(1, records.state.value.events.size)
    }

    @Test fun historyIsBoundedAndDoesNotLeakBetweenMedia() {
        val records = VideoAdPlaybackRecords()
        records.rulesChecked(9)
        repeat(31) { records.ruleHit(it.toLong(), listOf("规则"), 1, version = 9) }
        assertEquals(VideoAdPlaybackRecords.MAX_RECORDS, records.state.value.events.size)
        assertEquals(30L, (records.state.value.events.first() as AdPlaybackRecord.RuleHit).positionMs)
        records.seekRequested(5_000, 30_000, isAd = true, nowMs = 10)
        records.newMedia()
        records.seekReported(30_000, nowMs = 200)
        assertEquals(AdPlaybackRecordState(), records.state.value)
    }

    @Test fun endpointReasonChangesWithoutCreatingAJumpOrUpdatingEveryTick() {
        val records = VideoAdPlaybackRecords()
        records.endpointChecked(1_200, AdEndpointStatus.WAITING, 3)
        records.endpointChecked(1_800, AdEndpointStatus.WAITING, 3)
        assertEquals(AdEndpointCheck(1_200, AdEndpointStatus.WAITING, 3), records.state.value.endpointCheck)
        records.endpointChecked(2_100, AdEndpointStatus.CONFLICT, 3)
        assertEquals(AdEndpointCheck(2_100, AdEndpointStatus.CONFLICT, 3), records.state.value.endpointCheck)
        assertTrue(records.state.value.events.isEmpty())
        records.seekRequested(2_100, 0, isAd = false, nowMs = 4)
        assertEquals(null, records.state.value.endpointCheck)
    }

    @Test fun savedEndpointDoesNotImplyAJumpAndIsScopedToCurrentPlayback() {
        val records = VideoAdPlaybackRecords()
        records.endpointLearned(22_500, AdEndpointStorage.OPENING_AUDIO)
        records.endpointLearned(22_500, AdEndpointStorage.OPENING_AUDIO)
        records.endpointLearned(22_500, AdEndpointStorage.MEDIA_VERSION)
        assertEquals(listOf(AdEndpointStorage.MEDIA_VERSION, AdEndpointStorage.OPENING_AUDIO),
            records.state.value.learnedEndpoints.map { it.storage })
        assertTrue(records.state.value.events.isEmpty())
        records.clearLearnedEndpoints()
        assertTrue(records.state.value.learnedEndpoints.isEmpty())
        records.endpointLearned(22_500, AdEndpointStorage.OPENING_AUDIO)
        records.newMedia()
        assertEquals(AdPlaybackRecordState(), records.state.value)
    }

    @Test fun disablingPlaybackRecordsDoesNotCreateRuleOrJumpHistory() {
        val records = VideoAdPlaybackRecords()
        records.rulesChecked(1)
        records.ruleHit(1_000, listOf("推广词"), 1, version = 1)
        records.setRecordingEnabled(false)
        records.rulesChecked(2)
        records.ruleHit(2_000, listOf("另一条"), 1, version = 2)
        records.seekRequested(2_000, 20_000, isAd = true, nowMs = 10)
        records.seekReported(20_000, nowMs = 20)
        assertEquals(listOf("推广词"), (records.state.value.events.single() as AdPlaybackRecord.RuleHit).names)
        assertEquals(1L, records.state.value.checkedRulesVersion)
    }

    private fun VideoAdPlaybackRecords.jump() = state.value.events.first() as AdPlaybackRecord.AdJump
}
