package io.legado.features.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoFrameAdScannerOcrTest {
    @Test fun missingLineBoundsAreEstimatedWithinTheirBlockRow() {
        val block = OcrBounds(10, 20, 210, 120)
        assertEquals(OcrBounds(10, 20, 210, 70), fallbackLineBounds(block, 0, 2))
        assertEquals(OcrBounds(10, 70, 210, 120), fallbackLineBounds(block, 1, 2))
    }

    @Test fun invalidFallbackGeometryIsIgnored() {
        assertNull(fallbackLineBounds(OcrBounds(10, 20, 10, 120), 0, 2))
        assertNull(fallbackLineBounds(OcrBounds(10, 20, 210, 120), 2, 2))
        assertNull(fallbackLineBounds(OcrBounds(10, 20, 210, 120), 0, 0))
    }
}
