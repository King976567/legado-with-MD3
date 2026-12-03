package io.legado.app.data.repository.manga

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.gateway.NasUploadSource
import io.legado.app.domain.model.NasComicUploadException
import io.legado.app.domain.model.NasComicUploadFailure
import io.legado.app.domain.model.NasComicUploadStage
import io.legado.app.domain.model.NasHttpException
import io.legado.app.domain.model.NasWriteAccess
import io.legado.app.domain.usecase.isBookUploadEnabled
import io.legado.app.data.repository.NasUploadTaskRepository
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ChapterCacheTheme
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.toList
import org.koin.core.context.GlobalContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class NasComicUploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    private val repository: NasComicUploadRepository = GlobalContext.get().get()
    private val sourceKey = inputData.getString(NasComicUploadRepository.KEY_SOURCE_KEY).orEmpty()

    override suspend fun doWork(): Result {
        if (sourceKey.isBlank()) return Result.failure(failureData(NasComicUploadFailure.Unknown, "Missing source key"))
        val isolated = inputData.getBoolean(NasComicUploadRepository.KEY_ISOLATED_SNAPSHOT, false)
        val snapshotId = id.takeIf { isolated }
        var scratch: File? = null
        return try {
            val directory = repository.taskDirectory(sourceKey, snapshotId).apply { mkdirs() }
            val attemptDirectory = Files.createTempDirectory(directory.toPath(), "attempt-").toFile()
            scratch = attemptDirectory
            execute(snapshotId, attemptDirectory)
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            if (runAttemptCount < MAX_RETRIES) Result.retry()
            else Result.failure(failureData(NasComicUploadFailure.Network, timeout.message))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NasComicUploadException) {
            if (error.retryable && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                Result.failure(failureData(error.reason, error.message))
            }
        } catch (error: NasHttpException) {
            val reason = if (error.isUnauthorized || error.isForbidden) {
                NasComicUploadFailure.Unauthorized
            } else NasComicUploadFailure.Network
            if ((error.statusCode == 408 || error.statusCode == 429 || error.statusCode in 500..599) &&
                runAttemptCount < MAX_RETRIES
            ) Result.retry() else Result.failure(failureData(reason, error.message))
        } catch (error: IOException) {
            if (runAttemptCount < MAX_RETRIES) Result.retry()
            else Result.failure(failureData(NasComicUploadFailure.Network, error.message))
        } catch (error: Exception) {
            Result.failure(failureData(NasComicUploadFailure.Unknown, error.message))
        } finally {
            scratch?.deleteRecursively()
        }
    }

    private suspend fun execute(snapshotId: UUID?, attemptDirectory: File): Result {
        val snapshot = repository.loadSnapshot(sourceKey, snapshotId)
            ?: throw NasComicUploadException(NasComicUploadFailure.RefreshFailed)
        val settings = repository.currentSettings()
        val fingerprint = repository.configurationFingerprint(settings)
        val replaceBookId = inputData.getString(NasComicUploadRepository.KEY_REPLACE_BOOK_ID)
            ?.takeIf(String::isNotBlank)
        if (snapshot.bookUrl != inputData.getString(NasComicUploadRepository.KEY_BOOK_URL) ||
            snapshot.configurationFingerprint != inputData.getString(NasComicUploadRepository.KEY_CONFIG_FINGERPRINT) ||
            snapshot.configurationFingerprint != fingerprint || snapshot.replaceBookId != replaceBookId
        ) {
            throw NasComicUploadException(NasComicUploadFailure.ConfigurationChanged)
        }
        val workContext = currentCoroutineContext()
        fun ensureDestinationUnchanged() {
            workContext.ensureActive()
            val current = repository.currentSettings()
            if (fingerprint != repository.configurationFingerprint(current) || !current.isBookUploadEnabled()) {
                throw NasComicUploadException(NasComicUploadFailure.ConfigurationChanged)
            }
        }
        if (!settings.isBookUploadEnabled()) throw NasComicUploadException(NasComicUploadFailure.NotConfigured)
        update(NasComicUploadStage.Checking, chapterCount = snapshot.chapters.size)
        val connection = try {
            repository.gateway().checkConnection(settings)
        } catch (error: NasHttpException) {
            if (error.isUnauthorized || error.isForbidden) {
                throw NasComicUploadException(NasComicUploadFailure.Unauthorized, cause = error)
            }
            throw NasComicUploadException(NasComicUploadFailure.Network, error.message, true, error)
        }
        if (connection.writeAccess == NasWriteAccess.DENIED) {
            throw NasComicUploadException(NasComicUploadFailure.ReadOnly)
        }
        if (!connection.capabilities.supportsComicCbzUpload) {
            throw NasComicUploadException(NasComicUploadFailure.UnsupportedBackend)
        }
        suspend fun verifyRemoteVersion() {
            ensureDestinationUnchanged()
            val remote = repository.gateway().findByClientSourceKey(sourceKey, settings)
            if (!matchesComicReplacement(replaceBookId, snapshot.expectedRemoteHash, remote)) {
                throw NasComicUploadException(NasComicUploadFailure.RemoteChanged)
            }
            ensureDestinationUnchanged()
        }
        verifyRemoteVersion()
        val source = repository.database().bookSourceDao.getBookSource(snapshot.book.origin)
            ?: throw NasComicUploadException(NasComicUploadFailure.SourceMissing)
        // Refreshing metadata may change the title and therefore Book.getFolderName().
        // Keep all cache reads/writes anchored to the persisted book identity.
        val cacheBook = snapshot.cacheBook ?: snapshot.book
        val theme = ChapterCacheTheme.current(source)
        fun requireSameTheme() {
            if (theme != null && !theme.isCurrent()) {
                throw NasComicUploadException(NasComicUploadFailure.RefreshFailed, "阅读配色已变化，重新准备漫画", true)
            }
        }
        val persistedChapters = repository.database().bookChapterDao
            .getChapterList(snapshot.bookUrl)
        val persistedByUrl = persistedChapters.associateBy { it.url }
        var totalPages = 0
        var completedPages = 0
        var cacheReused = 0
        var downloaded = 0
        val imageLeases = NasComicImageLeases()
        val archive = try {
            val chapterPlans = snapshot.chapters.mapIndexed { chapterIndex, chapter ->
                currentCoroutineContext().ensureActive()
                update(
                    NasComicUploadStage.Refreshing,
                    chapterIndex + 1,
                    snapshot.chapters.size,
                )
                val nextUrl = snapshot.chapters.getOrNull(chapterIndex + 1)?.url
                // Keep the local chapter title/index so existing .nb and image cache
                // paths remain stable even when the source changes its chapter title.
                val cacheChapter = persistedByUrl[chapter.url]?.let { persisted ->
                    chapter.copy(
                        bookUrl = snapshot.bookUrl,
                        title = persisted.title,
                        index = persisted.index,
                    )
                } ?: chapter.copy(bookUrl = snapshot.bookUrl)
                imageLeases.pinChapter(cacheBook, cacheChapter)
                requireSameTheme()
                val content = BookHelp.getContent(cacheBook, cacheChapter, theme?.fingerprint) ?: run {
                    // A detached bookUrl prevents title-rule parsing from updating
                    // the persisted chapter row during an upload-only refresh.
                    val fetchChapter = cacheChapter.copy(bookUrl = "${snapshot.bookUrl}#nas-upload")
                    val fetched = WebBook.getChapterContentResult(
                        source, cacheBook, fetchChapter, nextUrl, needSave = false,
                    )
                    requireSameTheme()
                    if (fetched.themeFingerprint != theme?.fingerprint) {
                        throw NasComicUploadException(NasComicUploadFailure.RefreshFailed, "章节配色已变化，重新准备漫画", true)
                    }
                    if (theme == null) BookHelp.saveText(cacheBook, cacheChapter, fetched.content)
                    else BookHelp.saveFetchedText(cacheBook, cacheChapter, fetched.content, theme)
                    fetched.content
                }
                val urls = BookHelp.flowImages(cacheChapter, content).distinctUntilChanged().toList()
                if (urls.isEmpty()) throw NasComicUploadException(NasComicUploadFailure.EmptyChapter)
                ComicChapterPlan(cacheChapter, urls)
            }
            totalPages = chapterPlans.sumOf { it.urls.size }
            val archiveChapters = chapterPlans.mapIndexed { chapterIndex, plan ->
                currentCoroutineContext().ensureActive()
                val pages = plan.urls.mapIndexed { pageIndex, url ->
                    val pageImage = try {
                        requireSameTheme()
                        acquireNasComicPageImage(source, cacheBook, plan.chapter, url, imageLeases, theme, attemptDirectory)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: NasComicUploadException) {
                        throw error
                    } catch (error: Throwable) {
                        throw NasComicUploadException(
                            NasComicUploadFailure.ImageFailed,
                            error.message,
                            true,
                            error,
                        )
                    }
                    if (pageImage.downloaded) downloaded += 1 else cacheReused += 1
                    update(
                        NasComicUploadStage.Downloading,
                        chapterIndex + 1,
                        chapterPlans.size,
                        pageIndex + 1,
                        plan.urls.size,
                        cacheReused,
                        downloaded,
                        completedPages + pageIndex + 1,
                        totalPages,
                    )
                    pageImage.file
                }
                completedPages += plan.urls.size
                NasComicArchiveChapter(plan.chapter.title, pages)
            }
            update(
                NasComicUploadStage.Packaging,
                chapterCount = snapshot.chapters.size,
                overallCurrent = totalPages,
                overallTotal = totalPages,
            )
            requireSameTheme()
            val fileName = sanitizeCbzPathSegment(snapshot.book.name, "comic") + ".cbz"
            try {
                NasComicCbzBuilder.build(
                    output = File(attemptDirectory, fileName),
                    title = snapshot.book.name,
                    author = snapshot.book.author,
                    summary = snapshot.book.getDisplayIntro().orEmpty(),
                    chapters = archiveChapters,
                    maxBytes = listOf(snapshot.maxUploadBytes, connection.capabilities.maxUploadBytes)
                        .filter { it > 0 }.minOrNull() ?: 0,
                ) { chapter, chapterCount, page, pageCount ->
                    setProgressAsync(
                        progressData(
                            NasComicUploadStage.Packaging,
                            chapter,
                            chapterCount,
                            page,
                            pageCount,
                            overallCurrent = totalPages,
                            overallTotal = totalPages,
                        ),
                    )
                }
            } catch (error: NasComicArchiveException) {
                throw NasComicUploadException(
                    if (error.reason == NasComicArchiveError.StorageFull) NasComicUploadFailure.StorageFull
                    else NasComicUploadFailure.TooLarge,
                )
            }
        } finally {
            imageLeases.close()
        }
        update(
            NasComicUploadStage.Uploading,
            chapterCount = snapshot.chapters.size,
            overallCurrent = totalPages,
            overallTotal = totalPages,
        )
        // Packaging may take minutes. Revalidate after it, immediately before sending an overwrite.
        // This is a preflight, not an atomic server-side version condition.
        if (replaceBookId != null) verifyRemoteVersion() else ensureDestinationUnchanged()
        val upload = try {
            repository.gateway().uploadBook(
                source = NasUploadSource { sink ->
                    archive.file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            workContext.ensureActive()
                            if (isStopped) throw CancellationException("NAS comic upload cancelled")
                            val count = input.read(buffer)
                            if (count < 0) break
                            sink.write(buffer, 0, count)
                        }
                    }
                },
                fileName = archive.file.name,
                contentLength = archive.size,
                duplicatePolicy = if (replaceBookId == null) "skip" else "overwrite",
                title = snapshot.book.name,
                author = snapshot.book.author,
                intro = snapshot.book.getDisplayIntro().orEmpty(),
                directoryPath = connection.capabilities.defaultUploadDirectory.trim('/'),
                settings = settings,
                clientSourceKey = sourceKey,
                chapterCount = snapshot.chapters.size,
                replaceBookId = replaceBookId,
            )
        } catch (error: Exception) {
            workContext.ensureActive()
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            if (error is NasHttpException && (error.isUnauthorized || error.isForbidden)) throw error
            if (error is NasComicUploadException) throw error
            // Without an idempotency receipt, a lost response is not proof that NAS rejected it.
            throw NasComicUploadException(
                NasComicUploadFailure.Network,
                applicationContext.getString(R.string.cache_nas_upload_result_unknown),
                cause = error,
            )
        }
        if (upload.failed.isNotEmpty()) {
            throw NasComicUploadException(NasComicUploadFailure.Unknown, upload.failed.joinToString())
        }
        val uploaded = upload.primaryBook ?: upload.duplicates.firstOrNull()
            ?: throw NasComicUploadException(NasComicUploadFailure.Unknown)
        var warning: String? = null
        // A duplicate/skipped result did not write this manga; never modify that item's cover.
        if (connection.capabilities.supports("coverUpload") &&
            upload.wroteBook(uploaded.id)
        ) {
            try {
                ensureDestinationUnchanged()
                update(
                    NasComicUploadStage.UploadingCover,
                    chapterCount = snapshot.chapters.size,
                    overallCurrent = totalPages,
                    overallTotal = totalPages,
                )
                val coverFile = repository.prepareCoverFile(snapshot.book, attemptDirectory)
                if (coverFile != null) {
                    ensureDestinationUnchanged()
                    repository.gateway().uploadCover(
                        id = uploaded.id,
                        source = NasUploadSource { sink ->
                            coverFile.inputStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    workContext.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    sink.write(buffer, 0, count)
                                }
                            }
                        },
                        fileName = "cover.jpg",
                        contentLength = coverFile.length(),
                        settings = settings,
                    )
                }
            } catch (error: Exception) {
                workContext.ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                warning = applicationContext.getString(R.string.cache_nas_upload_cover_failed)
            }
        }
        val path = uploaded.relativePath.ifBlank { uploaded.fileName }
        return Result.success(
            Data.Builder()
                .putAll(
                    progressData(
                        NasComicUploadStage.Complete,
                        chapterCount = snapshot.chapters.size,
                        overallCurrent = totalPages,
                        overallTotal = totalPages,
                    ),
                )
                .putString(NasComicUploadRepository.KEY_REMOTE_PATH, path)
                .putString(NasComicUploadRepository.KEY_WARNING, warning)
                .putString(NasUploadTaskRepository.KEY_MESSAGE, when {
                    !upload.wroteBook(uploaded.id) -> applicationContext.getString(R.string.cache_nas_upload_existing)
                    warning != null -> applicationContext.getString(R.string.cache_nas_upload_cover_failed)
                    else -> null
                })
                .build(),
        )
    }

    private suspend fun update(
        stage: NasComicUploadStage,
        chapter: Int = 0,
        chapterCount: Int = 0,
        page: Int = 0,
        pageCount: Int = 0,
        cacheReused: Int = 0,
        downloaded: Int = 0,
        overallCurrent: Int = 0,
        overallTotal: Int = 0,
    ) {
        val data = progressData(
            stage,
            chapter,
            chapterCount,
            page,
            pageCount,
            cacheReused,
            downloaded,
            overallCurrent,
            overallTotal,
        )
        setProgress(data)
        setForeground(
            createForegroundInfo(
                stage,
                chapter,
                chapterCount,
                page,
                pageCount,
                cacheReused,
                downloaded,
                overallCurrent,
                overallTotal,
            ),
        )
    }

    private fun createForegroundInfo(
        stage: NasComicUploadStage,
        chapter: Int,
        chapterCount: Int,
        page: Int,
        pageCount: Int,
        cacheReused: Int,
        downloaded: Int,
        overallCurrent: Int,
        overallTotal: Int,
    ): ForegroundInfo {
        val text = buildString {
            append(stageText(stage))
            if (chapterCount > 0) append("  $chapter/$chapterCount")
            if (pageCount > 0) append("  $page/$pageCount")
            if (cacheReused > 0 || downloaded > 0) {
                append("  ")
                append(applicationContext.getString(
                    R.string.feature_book_info_nas_comic_cache_stats,
                    cacheReused,
                    downloaded,
                ))
            }
        }
        val cancel = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notification: Notification = NotificationCompat.Builder(applicationContext, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_export)
            .setContentTitle(applicationContext.getString(R.string.feature_book_info_nas_comic_notification))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(
                overallTotal.coerceAtLeast(0),
                overallCurrent.coerceAtLeast(0),
                overallTotal <= 0,
            )
            .addAction(R.drawable.ic_stop_black_24dp, applicationContext.getString(R.string.cancel), cancel)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId(),
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(notificationId(), notification)
        }
    }

    private fun stageText(stage: NasComicUploadStage): String = applicationContext.getString(
        when (stage) {
            NasComicUploadStage.Refreshing -> R.string.feature_book_info_nas_comic_stage_refreshing
            NasComicUploadStage.Downloading -> R.string.feature_book_info_nas_comic_stage_downloading
            NasComicUploadStage.Packaging -> R.string.feature_book_info_nas_comic_stage_packaging
            NasComicUploadStage.Checking -> R.string.feature_book_info_nas_comic_stage_checking
            NasComicUploadStage.Uploading -> R.string.feature_book_info_nas_comic_stage_uploading
            NasComicUploadStage.UploadingCover -> R.string.feature_book_info_nas_comic_stage_cover
            NasComicUploadStage.Complete -> R.string.feature_book_info_nas_comic_stage_complete
        },
    )

    private fun notificationId(): Int = 0x4e410000 or (sourceKey.hashCode() and 0xffff)

    private fun failureData(reason: NasComicUploadFailure, message: String?): Data {
        val detail = when (reason) {
            NasComicUploadFailure.ConfigurationChanged ->
                applicationContext.getString(R.string.cache_nas_upload_destination_changed)
            NasComicUploadFailure.RemoteChanged -> applicationContext.getString(R.string.cache_nas_upload_remote_changed)
            else -> message ?: reason.name
        }
        return Data.Builder()
            .putString(NasComicUploadRepository.KEY_FAILURE, reason.name)
            .putString(NasUploadTaskRepository.KEY_MESSAGE, detail.take(1_000))
            .putString(NasUploadTaskRepository.KEY_TITLE, inputData.getString(NasUploadTaskRepository.KEY_TITLE).orEmpty().take(180))
            .putString(NasUploadTaskRepository.KEY_KIND, "comic")
            .build()
    }

    private fun progressData(
        stage: NasComicUploadStage,
        chapter: Int = 0,
        chapterCount: Int = 0,
        page: Int = 0,
        pageCount: Int = 0,
        cacheReused: Int = 0,
        downloaded: Int = 0,
        overallCurrent: Int = 0,
        overallTotal: Int = 0,
    ): Data = Data.Builder()
        .putString(NasComicUploadRepository.KEY_STAGE, stage.name)
        .putInt(NasComicUploadRepository.KEY_CHAPTER, chapter)
        .putInt(NasComicUploadRepository.KEY_CHAPTER_COUNT, chapterCount)
        .putInt(NasComicUploadRepository.KEY_PAGE, page)
        .putInt(NasComicUploadRepository.KEY_PAGE_COUNT, pageCount)
        .putInt(NasUploadTaskRepository.KEY_CURRENT, if (overallTotal > 0) overallCurrent else if (page > 0) page else chapter)
        .putInt(NasUploadTaskRepository.KEY_TOTAL, if (overallTotal > 0) overallTotal else if (pageCount > 0) pageCount else chapterCount)
        .putInt(NasUploadTaskRepository.KEY_OVERALL_CURRENT, overallCurrent)
        .putInt(NasUploadTaskRepository.KEY_OVERALL_TOTAL, overallTotal)
        .putInt(NasUploadTaskRepository.KEY_CACHE_REUSED, cacheReused)
        .putInt(NasUploadTaskRepository.KEY_DOWNLOADED, downloaded)
        .putString(NasUploadTaskRepository.KEY_TITLE, inputData.getString(NasUploadTaskRepository.KEY_TITLE).orEmpty())
        .putString(NasUploadTaskRepository.KEY_KIND, "comic")
        .build()

    private companion object {
        const val MAX_RETRIES = 3
    }

    private data class ComicChapterPlan(
        val chapter: BookChapter,
        val urls: List<String>,
    )
}

internal data class NasComicPageImage(
    val file: File,
    val downloaded: Boolean,
)

/** Holds chapter planning and image leases until the CBZ builder finishes reading them. */
internal class NasComicImageLeases : Closeable {
    private val leases = mutableListOf<Closeable>()
    private var closed = false

    fun pin(file: File) {
        check(!closed) { "Image leases already closed" }
        leases += BookHelp.pinImageFile(file)
    }

    fun pinChapter(book: Book, chapter: BookChapter) {
        check(!closed) { "Image leases already closed" }
        leases += BookHelp.pinChapterCache(book, chapter)
    }

    override fun close() {
        if (closed) return
        closed = true
        leases.asReversed().forEach { lease -> runCatching { lease.close() } }
        leases.clear()
    }
}

/** Uses BookHelp's chapter-scoped cache path and validator, including its legacy book-cache fallback. */
internal suspend fun acquireNasComicPageImage(
    source: BookSource,
    book: Book,
    chapter: BookChapter,
    url: String,
    leases: NasComicImageLeases,
    theme: ChapterCacheTheme? = null,
    attemptDirectory: File? = null,
): NasComicPageImage {
    val image = BookHelp.getImage(book, chapter, url)
    leases.pin(image)
    var downloaded = false
    if (theme != null && ChapterCacheTheme.isHttpImage(url)) {
        // A lease protects a cache path from deletion, not a later palette's replacement.
        // Copy the verified bytes under its file lock; the attempt directory owns the copy.
        val page = BookHelp.readThemedImage(source = source, book = book, src = url, theme = theme,
            chapter = chapter, onDownload = { downloaded = true },
        ) { verified ->
            val snapshot = File.createTempFile("page-", ".${verified.extension}", requireNotNull(attemptDirectory))
            verified.copyTo(snapshot, overwrite = true)
        } ?: throw NasComicUploadException(NasComicUploadFailure.ImageFailed)
        return NasComicPageImage(page, downloaded)
    }
    val saved = BookHelp.saveImage(
        source,
        book,
        url,
        chapter,
        onDownload = { downloaded = true },
    )
    if (!saved || !image.isFile) throw NasComicUploadException(NasComicUploadFailure.ImageFailed)
    return NasComicPageImage(image, downloaded)
}
