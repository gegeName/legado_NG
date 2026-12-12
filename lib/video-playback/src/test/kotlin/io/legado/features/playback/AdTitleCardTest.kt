package io.legado.features.playback

import io.legado.features.adskip.AdCopyDetector
import io.legado.features.adskip.AdCopyDetector.PositionedLine
import io.legado.features.adskip.AdDetectionParams
import io.legado.features.adskip.AdFrameTextDetector
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.AdSharedAdCache
import io.legado.features.adskip.CopyAdLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdTitleCardTest {
    // 同一张片头在播放采样和预扫中的实际识别框。弧形标题与网址部分重叠。
    private val title = PositionedLine("元棋牌娱乐城", .274f, .200f, .761f, .415f)
    private val domain = PositionedLine("233864.COM", .368f, .388f, .635f, .459f)
    private val small = PositionedLine("线上最刺激的PE游戏", .332f, .519f, .668f, .570f)
    private val banner = PositionedLine("棋牌 娱乐城 99442.com 返水", .02f, .08f, .98f, .13f)
    private val preview = title.copy(text = "开元棋牌娱乐城", left = .244f, top = .193f, bottom = .430f)
    private val keys = setOf("d:233864.com", "w:棋牌", "w:娱乐城")

    @Test fun overlappingTitleAndDomainSurviveSmallPrintOcrErrors() {
        val copy = AdCopyDetector()
        for (heading in listOf(title, preview)) {
            val lines = listOf(banner, small, heading, domain)
            assertEquals(keys, copy.inspectFrame(lines, 9)?.keys)
            assertEquals(keys, copy.inspectFrame(lines.reversed(), 3)?.keys)
        }
    }

    @Test fun confirmedOpeningInAnotherMovieKeepsItsAbsoluteEnd() {
        val saved = AdSharedAdCache().apply {
            remember(keys + "w:pg游戏", AdSegment(0, 26_400), 1, verified = true)
        }
        val cache = AdSharedAdCache().apply { load(saved.serialize()) }
        for (level in 0..2) {
            val detector = AdFrameTextDetector(AdDetectionParams.forLevel(level))
            val targets = mutableListOf<Long>()
            for (t in 18_000L..20_000L step 1_000L) {
                detector.inspect(t, 120_000, t, listOf(listOf(title, domain, small)), onCopyAd = { ad, signature ->
                    val shared = checkNotNull(cache.findMatch(signature, 2))
                    val locator = CopyAdLocator(ad.startMs, t, shared.durationMs, shared)
                    targets += checkNotNull(locator.reusableOpeningAt(t, 120_000, t)).endMs
                })
            }
            assertEquals(setOf(26_400L), targets.toSet())
        }
    }

    @Test fun knownOpeningConfirmsThroughOneMissedSample() {
        val cache = AdSharedAdCache().apply { remember(keys, AdSegment(0, 26_400), 1, verified = true) }
        val detector = AdFrameTextDetector(AdDetectionParams.STANDARD)
        val frame = listOf(title, domain, small)
        val targets = mutableListOf<Long>()
        for ((t, lines) in listOf(500L to frame, 1_000L to listOf(banner), 1_500L to frame)) {
            detector.inspect(t, 120_000, t, listOf(lines), onCopyAd = { ad, signature ->
                val shared = checkNotNull(cache.findMatch(signature, 2))
                targets += checkNotNull(CopyAdLocator(ad.startMs, t, shared.durationMs, shared)
                    .reusableOpeningAt(t, 120_000, t)).endMs
            }, isKnownOpening = { _, signature -> cache.findMatch(signature, 2)?.reusableOpening == true })
            assertEquals(if (t == 1_500L) listOf(26_400L) else emptyList(), targets)
        }
    }

    @Test fun confirmationCannotBridgeMultipleMissesOrMismatchedOpenings() {
        val frame = listOf(title, domain)
        val other = listOf(title, domain.copy(text = "other.com"))
        val cases = listOf(
            listOf(500L to frame, 1_000L to listOf(banner), 1_500L to listOf(banner), 2_000L to frame),
            listOf(500L to frame, 1_000L to listOf(banner), 1_500L to other),
            listOf(500L to frame, 1_000L to listOf(banner), 5_000L to frame),
        )
        val cache = AdSharedAdCache().apply {
            remember(keys, AdSegment(0, 26_400), 1, verified = true)
            remember(keys - "d:233864.com" + "d:other.com", AdSegment(0, 18_000), 1, verified = true)
        }
        for (frames in cases) {
            val detector = AdFrameTextDetector(AdDetectionParams.STANDARD)
            for ((t, lines) in frames) {
                detector.inspect(t, 120_000, t, listOf(lines), onCopyAd = { _, _ ->
                    throw AssertionError("Unexpected confirmation at $t")
                }, isKnownOpening = { _, signature -> cache.findMatch(signature, 2)?.reusableOpening == true })
            }
        }
    }

    @Test fun matchingWordsInAnOverlayCannotTriggerTheOpening() {
        val copy = AdCopyDetector()
        val frames = listOf(
            listOf(banner, domain),
            listOf(title.copy(top = .02f, bottom = .18f), domain),
            listOf(title.copy(top = .29f, bottom = .35f), domain),
            listOf(title, domain.copy(left = .72f, right = .99f)),
            listOf(title, domain.copy(top = .81f, bottom = .88f)),
            listOf(title, domain, domain.copy(text = "other.com")),
            listOf(title.copy(text = "棋牌棋牌"), domain),
        )
        for (frame in frames) assertNull(frame.toString(), copy.inspectFrame(frame, 2, false))
    }
}
