package io.legado.app.ui.book.manga

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.legado.app.data.entities.Book
import io.legado.app.integration.manga.NgMangaReaderBridge
import io.legado.app.integration.manga.NgMangaTranslationDisplay
import io.legado.app.ui.book.manga.config.MangaFooterConfig
import io.legado.app.ui.book.manga.config.MangaFooterContent
import io.legado.app.ui.book.manga.config.MangaReadingStyle
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.features.api.manga.TranslationPageStatus
import org.junit.Assert.*
import org.junit.Test

class MangaReaderContractTest {
    @Test fun translationProgressDistinguishesActualWorkFromCachedImageDecoding() {
        assertEquals(MangaTranslationStatus.TRANSLATING, mangaTranslationStatus(
            visible = true, resolving = true, translating = true, image = null,
            showLoading = false, failed = false, result = null,
        ))
        for (showLoading in listOf(false, true)) {
            assertEquals(MangaTranslationStatus.LOADING.takeIf { showLoading }, mangaTranslationStatus(
                visible = true, resolving = false, translating = false, image = MangaTranslatedImageState.LOADING,
                showLoading = showLoading, failed = false, result = TranslationPageStatus.COMPLETE,
            ))
        }
    }

    @Test fun translationOnlyOffersSupplementAfterThePartialImageIsReady() {
        fun status(image: MangaTranslatedImageState, visible: Boolean = true, result: TranslationPageStatus = TranslationPageStatus.PARTIAL) =
            mangaTranslationStatus(visible, resolving = false, translating = false, image = image,
                showLoading = true, failed = false, result = result)

        assertEquals(MangaTranslationStatus.LOADING, status(MangaTranslatedImageState.LOADING))
        assertEquals(MangaTranslationStatus.PARTIAL, status(MangaTranslatedImageState.READY))
        assertEquals(MangaTranslationStatus.FAILED, status(MangaTranslatedImageState.FAILED))
        assertNull(status(MangaTranslatedImageState.READY, result = TranslationPageStatus.COMPLETE))
        assertNull(status(MangaTranslatedImageState.READY, result = TranslationPageStatus.NO_TEXT))
        assertNull(status(MangaTranslatedImageState.READY, visible = false))
        assertEquals(MangaTranslationStatus.FAILED, mangaTranslationStatus(
            visible = true, resolving = false, translating = false, image = null,
            showLoading = false, failed = true, result = null,
        ))
    }

    @Test fun translationBadgeStaysInsideTheVisiblePartOfALongPage() {
        assertEquals(1600, mangaTranslationChipBottomInset(itemOffset = 0, itemSize = 2400, viewportEnd = 800))
        assertEquals(700, mangaTranslationChipBottomInset(itemOffset = -900, itemSize = 2400, viewportEnd = 800))
        assertEquals(0, mangaTranslationChipBottomInset(itemOffset = -1800, itemSize = 2400, viewportEnd = 800))
        assertEquals(0, mangaTranslationChipBottomInset(itemOffset = 20, itemSize = 300, viewportEnd = 800))
    }

    @Test fun translationRetryOnlyForcesOneRequestPerExplicitTap() {
        val display = NgMangaTranslationDisplay()
        assertFalse(display.takeRetry(display.revision))
        repeat(2) {
            display.retry()
            assertTrue(display.takeRetry(display.revision))
            assertFalse(display.takeRetry(display.revision))
        }
    }

    @Test fun preloadRespectsNavigationDirectionAndBudget() {
        val pages = List(6) { i ->
            MangaPage(chapterIndex = i / 3, chapterSize = 2, mImageUrl = "image-$i", index = i % 3)
        }
        fun preload(forward: Boolean, count: Int) =
            NgMangaReaderBridge.prefetch(pages, visible = 3, forward = forward, count = count).network.map { it.resource }

        assertEquals(listOf("image-4", "image-5"), preload(forward = true, count = 10))
        assertEquals(listOf("image-2", "image-1"), preload(forward = false, count = 2))
        assertEquals(listOf("image-4"), preload(forward = true, count = 1))
        assertTrue(preload(forward = true, count = 0).isEmpty())
    }

    @Test fun directionChangesPhysicalCornersWithoutChangingMenuOrDisablingItsEntry() {
        assertEquals(MangaTap.NEXT, mangaTapAction(5f, 95f, 100f, 100f, true, true))
        assertEquals(MangaTap.PREVIOUS, mangaTapAction(95f, 95f, 100f, 100f, true, true))
        assertEquals(MangaTap.PREVIOUS, mangaTapAction(5f, 95f, 100f, 100f, true, false))
        assertEquals(MangaTap.NEXT, mangaTapAction(95f, 95f, 100f, 100f, true, false))
        assertEquals(MangaTap.MENU, mangaTapAction(50f, 50f, 100f, 100f, false, true))
        assertEquals(MangaTap.NONE, mangaTapAction(95f, 50f, 100f, 100f, true, true))
        assertEquals(MangaTap.NONE, mangaTapAction(95f, 95f, 100f, 100f, false, false))
    }
    @Test fun appendedChapterChangesTailIdentityWhileImageIdentityRemainsStable() {
        val page = MangaPage(chapterIndex = 0, chapterSize = 2, index = 0, imageCount = 1)
        val next = page.copy(chapterIndex = 1)
        assertNotEquals(mangaTailKey(listOf(page)), mangaTailKey(listOf(page, next)))
        assertEquals("0:0", mangaPageKey(page))
        assertEquals(mangaPageKey(next), mangaPageKey(next.copy(mImageUrl = "new-image")))
    }
    @Test fun emptyVolumeTailNeverSelectsAnImageFromThePreviousChapter() {
        val previous = MangaPage(chapterIndex = 0, chapterSize = 3, index = 2, imageCount = 3)
        val volume = io.legado.app.ui.book.manga.entities.ReaderLoading(chapterIndex = 1, index = -1, isVolume = true)
        assertSame(volume, mangaTailPage(listOf(previous, volume)))
        val next = previous.copy(chapterIndex = 2)
        val end = io.legado.app.ui.book.manga.entities.ReaderLoading(chapterIndex = 2, index = 3)
        assertSame(next, mangaTailPage(listOf(previous, volume, next, end)))
    }
    @Test fun singleBookStyleHasStableJsonAndPreservesManualBookType() {
        val gson = Gson()
        val style = MangaReadingStyle(mode = 0, layout = 0, rtl = true, effect = 3)
        val config = Book.ReadConfig(mangaReadingStyle = gson.toJson(style), customBookType = 8)
        val restored = gson.fromJson(gson.toJson(config), Book.ReadConfig::class.java)
        assertEquals(style, gson.fromJson(restored.mangaReadingStyle, MangaReadingStyle::class.java))
        assertEquals(8, restored.customBookType)
        assertNull(gson.fromJson("{\"reverseToc\":true}", Book.ReadConfig::class.java).mangaReadingStyle)
        assertEquals("mangaReadingStyle", Book.ReadConfig::class.java.getDeclaredField("mangaReadingStyle")
            .getAnnotation(SerializedName::class.java)?.value)
    }
    @Test fun existingFilterAndFooterVisibilityKeepTheirFieldNames() {
        val gson = Gson()
        val filter = gson.fromJson("{\"r\":12,\"g\":34,\"b\":56,\"a\":78,\"l\":90}",
            io.legado.app.ui.book.manga.config.MangaColorFilterConfig::class.java)
        assertEquals(12, filter.r)
        assertEquals(90, filter.l)
        val footer = gson.fromJson("{\"hideFooter\":true,\"hidePageNumberLabel\":true,\"footerOrientation\":1}", MangaFooterConfig::class.java)
        assertTrue(footer.hideFooter)
        assertEquals(MangaFooterContent.CHAPTER_NAME, footer.left)
        assertEquals(MangaFooterContent.IMAGE_NUMBER, footer.middle)
        assertEquals(MangaFooterContent.TIME, footer.right)
        assertTrue(gson.toJson(footer).contains("\"hideFooter\":true"))
    }
    @Test fun footerDistinguishesCurrentImageFromChapterAndKeepsNearEndCap() {
        val page = MangaPage(chapterIndex = 999, chapterSize = 1000, index = 9998, imageCount = 10000, mChapterName = "章节")
        assertEquals("99.9%", mangaFooterText(MangaFooterContent.PROGRESS, page, "", "", null))
        assertEquals("100.0%", mangaFooterText(MangaFooterContent.PROGRESS,
            page.copy(chapterIndex = 999, index = 9999), "", "", null))
        val short = MangaPage(chapterIndex = 1, chapterSize = 3, index = 2, imageCount = 4, mChapterName = "第二章")
        assertEquals("图片 3/4", mangaFooterText(MangaFooterContent.IMAGE_NUMBER, short, "", "", null))
        assertEquals("章节 2/3", mangaFooterText(MangaFooterContent.CHAPTER_NUMBER, short, "", "", null))
    }
}
