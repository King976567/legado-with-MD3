package io.legado.app.model.cache

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.webBook.ChapterContentResult
import io.legado.app.model.webBook.DEFAULT_CHAPTER_THEME_ATTEMPTS
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Semaphore
import kotlin.coroutines.CoroutineContext

class CacheDownloadRepository {

    fun getChapter(bookUrl: String, index: Int): BookChapter? {
        return appDb.bookChapterDao.getChapter(bookUrl, index)
    }

    fun hasImageContent(
        book: Book,
        chapter: BookChapter,
        explicitDownload: Boolean = false,
        themeFingerprint: String? = null,
    ): Boolean {
        return if (explicitDownload) {
            BookHelp.hasExplicitImageContent(book, chapter, themeFingerprint)
        } else {
            BookHelp.hasImageContent(book, chapter, themeFingerprint)
        }
    }

    fun hasContent(book: Book, chapter: BookChapter, themeFingerprint: String?): Boolean {
        return BookHelp.hasContent(book, chapter, themeFingerprint)
    }

    internal fun saveCachedImagesTask(
        scope: CoroutineScope,
        context: CoroutineContext,
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
        start: CoroutineStart = CoroutineStart.LAZY,
        onProgress: (suspend (completed: Int, total: Int) -> Unit)? = null,
        explicitDownload: Boolean = false,
        themeFingerprint: String? = null,
    ): Coroutine<ChapterContentResult> {
        return Coroutine.async(scope, context, start = start, executeContext = context) {
            saveCachedImagesAwait(bookSource, book, chapter, onProgress, explicitDownload, themeFingerprint)
        }
    }

    internal suspend fun saveCachedImagesAwait(
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
        onProgress: (suspend (completed: Int, total: Int) -> Unit)? = null,
        explicitDownload: Boolean = false,
        themeFingerprint: String? = null,
    ): ChapterContentResult {
        return BookHelp.pinChapterCache(book, chapter).use {
            val content = BookHelp.getContent(book, chapter, themeFingerprint)
                ?: throw NoStackTraceException("${book.name} ${chapter.title} 图片缓存未完成：缺少正文")
            var totalImages = 0
            val failures = BookHelp.saveImages(
                bookSource, book, chapter, content, concurrency = 1,
                explicitDownload = explicitDownload,
                onProgress = if (onProgress == null) null else { completed, total ->
                    totalImages = total
                    // 验证已落盘的整章及显式缓存索引之前，不报告 100%。
                    if (completed == 0 || completed < total) onProgress(completed, total)
                },
            )
            if (!BookHelp.isChapterImageCacheComplete(book, chapter, failures, explicitDownload, themeFingerprint)) {
                val detail = if (failures > 0) "${failures} 张图片下载或校验失败" else "缓存文件或保留索引缺失"
                throw NoStackTraceException("${book.name} ${chapter.title} 图片缓存未完成：$detail")
            }
            val result = ChapterContentResult(content, themeFingerprint)
            result.requireCurrentTheme(bookSource)
            if (totalImages > 0) onProgress?.invoke(totalImages, totalImages)
            result
        }
    }

    internal fun downloadContentTask(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
        context: CoroutineContext,
        start: CoroutineStart = CoroutineStart.LAZY,
        executeContext: CoroutineContext = context,
        semaphore: Semaphore? = null,
        maxThemeAttempts: Int = DEFAULT_CHAPTER_THEME_ATTEMPTS,
    ): Coroutine<ChapterContentResult> {
        return Coroutine.async(
            scope = scope,
            context = context,
            start = start,
            executeContext = executeContext,
            semaphore = semaphore,
        ) {
            WebBook.getChapterContentResult(bookSource, book, chapter, maxAttempts = maxThemeAttempts)
        }
    }

    internal suspend fun downloadContentAwait(
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
    ): ChapterContentResult {
        return WebBook.getChapterContentResult(bookSource, book, chapter)
    }
}
