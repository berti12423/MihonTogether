package mihon.feature.weblibrary

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.drawable.toBitmap
import androidx.paging.PagingSource
import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.source.interactor.UpdateMangaFromRemote
import mihon.feature.social.SocialFeedItem
import mihon.feature.social.SocialIdentity
import mihon.feature.social.SocialRepository
import mihon.feature.social.reader.ReaderReadingIdentity
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.model.Pin
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.isLocal
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [WebLibraryBackend] over the app's own library: the same interactors, caches and loaders as the library screen and
 * the reader (ChapterLoader picks the downloaded folder/CBZ, the local source or the online source with the chapter
 * cache and the 503 retry).
 */
@Inject
class WebLibraryAppBackend(
    private val context: Context,
    private val getLibraryManga: GetLibraryManga,
    private val getCategories: GetCategories,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val updateChapter: UpdateChapter,
    private val upsertHistory: UpsertHistory,
    private val getIncognitoState: GetIncognitoState,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterCache: ChapterCache,
    private val coverCache: CoverCache,
    private val readerPreferences: ReaderPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackChapter: TrackChapter,
    private val socialRepository: SocialRepository,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val getEnabledSources: GetEnabledSources,
    private val sourcePreferences: SourcePreferences,
    private val extensionManager: ExtensionManager,
    private val getRemoteManga: GetRemoteManga,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val updateManga: UpdateManga,
    private val setMangaCategories: SetMangaCategories,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val libraryPreferences: LibraryPreferences,
    private val addTracks: AddTracks,
) : WebLibraryBackend {
    /** Last progress time per chapter, to add the reading time between the web's progress reports to history. */
    private val lastProgress = ConcurrentHashMap<Long, Long>()

    /** One source fetch or library change per title at a time (the web may ask twice for the same title). */
    private val titleLocks = ConcurrentHashMap<Long, Mutex>()

    override suspend fun librarySize(): Int = getLibraryManga.await().size

    override suspend fun library(): WebLibrary {
        val library = getLibraryManga.await()
        val categories = getCategories.await().map { category ->
            val name = if (category.isSystemCategory) {
                context.stringResource(
                    MR.strings.label_default,
                )
            } else {
                category.name
            }
            WebCategory(category.id, name, category.order)
        }
        val manga = library.map { item ->
            val manga = item.manga
            WebManga(
                id = manga.id,
                title = manga.title,
                author = manga.author,
                sourceId = manga.source,
                sourceName = sourceManager.getOrStub(manga.source).name,
                unread = item.unreadCount,
                downloaded = downloadManager.getDownloadCount(manga),
                categoryIds = item.categories,
                coverVersion = manga.coverLastModified?.toEpochMilliseconds() ?: 0,
                lastRead = item.lastRead?.toEpochMilliseconds()?.takeIf { it > 0 },
                dateAdded = manga.favoriteAt?.toEpochMilliseconds() ?: 0,
            )
        }
        return WebLibrary(categories, manga)
    }

    override suspend fun cover(mangaId: Long, maxWidth: Int): ByteArray? = withContext(Dispatchers.IO) {
        val manga = storedManga(mangaId) ?: return@withContext null
        coverFile(manga)?.let { file ->
            return@withContext resizeJpeg(maxWidth) { BitmapFactory.decodeFile(file.path, it) }
        }
        // A browsed title's thumbnail: through the source's client, kept out of the library's cover cache.
        if (manga.favorite) return@withContext null
        val bytes = downloadCover(manga) ?: return@withContext null
        resizeJpeg(maxWidth) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }
    }

    /**
     * The custom cover, the cached cover, or for a library title the cover downloaded through the source (and cached
     * like the app).
     */
    private suspend fun coverFile(manga: Manga): File? {
        coverCache.getCustomCoverFile(manga.id).takeIf { it.isFile }?.let { return it }
        val url = manga.thumbnailUrl ?: return null
        val cached = coverCache.getCoverFile(url) ?: return null
        if (cached.isFile && cached.length() > 0) return cached
        if (!manga.favorite) return null
        val source = sourceManager.get(manga.source) as? HttpSource ?: return null
        if (!url.startsWith("http")) return null
        return try {
            source.client.newCall(GET(url, source.headers)).awaitSuccess().use { response ->
                val temp = File(cached.path + ".web")
                cached.parentFile?.mkdirs()
                temp.outputStream().use { output -> response.body.byteStream().copyTo(output) }
                if (!temp.renameTo(cached)) temp.delete()
            }
            cached.takeIf { it.isFile }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Web library cover not loaded" }
            null
        }
    }

    private suspend fun downloadCover(manga: Manga): ByteArray? {
        val url = manga.thumbnailUrl?.takeIf { it.startsWith("http") } ?: return null
        val source = sourceManager.get(manga.source) as? HttpSource ?: return null
        return try {
            source.client.newCall(GET(url, source.headers)).awaitSuccess().use { response ->
                val length = response.body.contentLength()
                if (length > MAX_COVER_BYTES) return null
                response.body.byteStream().use { input -> readAtMost(input, MAX_COVER_BYTES) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Web library thumbnail not loaded" }
            null
        }
    }

    override suspend fun details(mangaId: Long): WebMangaDetails? {
        val stored = storedManga(mangaId) ?: return null
        val manga = fetchIfNeeded(stored)
        val source = sourceManager.getOrStub(manga.source)
        val url = (source as? HttpSource)?.let { http ->
            try {
                http.getMangaUrl(manga.toSManga())
            } catch (_: Exception) {
                null
            }
        }
        val chapters = getChaptersByMangaId.await(manga.id).sortedBy { it.sourceOrder }.map { chapter ->
            WebChapter(
                id = chapter.id,
                name = chapter.name,
                number = chapter.chapterNumber,
                scanlator = chapter.scanlator,
                read = chapter.read,
                bookmark = chapter.bookmark,
                lastPageRead = chapter.lastPageRead.toLong(),
                downloaded = downloadManager.isChapterDownloaded(
                    chapter.name,
                    chapter.scanlator,
                    chapter.url,
                    manga.title,
                    manga.source,
                ),
                dateUpload = chapter.dateUpload?.toEpochMilliseconds() ?: 0,
            )
        }
        return WebMangaDetails(
            id = manga.id,
            title = manga.title,
            author = manga.author,
            artist = manga.artist,
            description = manga.description,
            status = WebLibraryWire.status(manga.status),
            genres = manga.genre.orEmpty(),
            sourceName = source.name,
            url = url,
            readingMode = WebLibraryWire.readingMode(readingModeFlag(manga)),
            chapters = chapters,
            inLibrary = manga.favorite,
            categoryIds = getCategories.await(manga.id).map { it.id },
        )
    }

    /**
     * A browsed title whose details or chapters were never fetched is fetched from the source first, like opening it
     * in the app (source_error on failure). A source without chapters for it isn't a failure: the list stays empty.
     */
    private suspend fun fetchIfNeeded(manga: Manga): Manga = withTitleLock(manga.id) {
        val current = getManga.await(manga.id) ?: manga
        val plan = WebLibraryRules.detailsFetchPlan(
            inLibrary = current.favorite,
            initialized = current.initialized,
            chapterCount = getChaptersByMangaId.await(current.id).size,
        ) ?: return@withTitleLock current
        fetch(current, plan, failQuietly = false)
        getManga.await(current.id) ?: current
    }

    /** [UpdateMangaFromRemote] as the manga screen calls it on opening a title. */
    private suspend fun fetch(manga: Manga, plan: WebFetchPlan, failQuietly: Boolean) {
        val error = updateMangaFromRemote(
            source = sourceManager.getOrStub(manga.source),
            manga = manga,
            fetchDetails = plan.details,
            fetchChapters = plan.chapters,
            manualFetch = false,
        ).exceptionOrNull() ?: return
        if (error is CancellationException) throw error
        if (error is NoChaptersException) return
        if (failQuietly) {
            logcat(LogPriority.WARN, error) { "Web library title not fetched" }
            return
        }
        throw WebLibraryException(WebLibraryException.SOURCE_ERROR, error.message ?: error.javaClass.simpleName)
    }

    private suspend fun <T> withTitleLock(mangaId: Long, block: suspend () -> T): T =
        titleLocks.getOrPut(mangaId) { Mutex() }.withLock { block() }

    /** The title's reader mode, or the app default when it has none (as the reader resolves it). */
    private fun readingModeFlag(manga: Manga): Int {
        val mode = ReadingMode.fromPreference(manga.readingMode.toInt())
        return if (mode == ReadingMode.DEFAULT) readerPreferences.defaultReadingMode.get() else mode.flagValue
    }

    override suspend fun openChapter(chapterId: Long): WebOpenedChapter? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = storedManga(chapter.mangaId) ?: return null
        val source = sourceManager.getOrStub(manga.source)
        val readerChapter = ReaderChapter(chapter)
        val loader = ChapterLoader(
            context,
            downloadManager,
            downloadProvider,
            chapterCache,
            appScope,
            // The web asks for each page itself, so only the pages next to the one asked for load ahead.
            canLoadAhead = { false },
            manga = manga,
            source = source,
        )
        try {
            loader.loadChapter(readerChapter)
        } catch (error: CancellationException) {
            readerChapter.pageLoader?.recycle()
            throw error
        } catch (error: Exception) {
            readerChapter.pageLoader?.recycle()
            throw WebLibraryException(WebLibraryException.SOURCE_ERROR, error.message ?: error.javaClass.simpleName)
        }
        val pageLoader = checkNotNull(readerChapter.pageLoader)
        return OpenedChapter(pageLoader, readerChapter.pages.orEmpty())
    }

    private inner class OpenedChapter(
        private val loader: PageLoader,
        private val pages: List<ReaderPage>,
    ) : WebOpenedChapter {
        override val pageCount: Int = pages.size
        override val downloaded: Boolean = loader.isLocal

        override suspend fun image(index: Int): ByteArray = withContext(Dispatchers.IO) {
            val page = pages[index]
            if (!loader.isLocal) {
                // An online page that was evicted from the chapter cache, or failed earlier, loads again.
                val url = page.imageUrl
                if (page.status == Page.State.Ready && (url == null || !chapterCache.isImageInCache(url))) {
                    page.status = Page.State.Queue
                }
                if (page.status is Page.State.Error) page.status = Page.State.Queue
            }
            if (page.status != Page.State.Ready || page.stream == null) {
                coroutineScope {
                    // The reader's own path: the loader's queue, the source's client, the 503 retry, the cache.
                    val load = launch { loader.loadPage(page) }
                    val state = page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                    load.cancel()
                    if (state is Page.State.Error) {
                        throw WebLibraryException(
                            WebLibraryException.SOURCE_ERROR,
                            state.error.message ?: state.error.javaClass.simpleName,
                        )
                    }
                }
            }
            val stream = page.stream
                ?: throw WebLibraryException(WebLibraryException.SOURCE_ERROR, "Page $index has no image")
            stream().use { it.readBytes() }
        }

        override fun close() {
            loader.recycle()
        }
    }

    override suspend fun progressTarget(chapterId: Long): WebProgressTarget? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = storedManga(chapter.mangaId) ?: return null
        return WebProgressTarget(read = chapter.read, incognito = getIncognitoState.await(manga.source))
    }

    override suspend fun saveProgress(chapterId: Long, lastPageRead: Int, read: Boolean) {
        updateChapter.await(
            ChapterUpdate(chapterId) {
                this.read = read
                this.lastPageRead = lastPageRead
            },
        )
        val now = System.currentTimeMillis()
        // Reading time between two reports (the web sends one every few seconds while reading); long gaps don't count.
        val duration = lastProgress.put(chapterId, now)?.let { now - it }?.takeIf { it in 0..MAX_GAP_MS } ?: 0
        upsertHistory.await(HistoryUpdate(chapterId, Instant.fromEpochMilliseconds(now), duration))
    }

    override suspend fun chapterFinished(chapterId: Long, pageCount: Int?) {
        val chapter = getChapter.await(chapterId) ?: return
        val manga = storedManga(chapter.mangaId) ?: return
        if (getIncognitoState.await(manga.source)) return
        if (trackPreferences.autoUpdateTrack.get()) {
            bestEffort("tracking") { trackChapter.await(context, manga.id, chapter.chapterNumber) }
        }
        bestEffort("social") { recordSocial(manga, chapter, pageCount) }
    }

    /** As the reader's ReadingTogetherCoordinator.publishChapterRead: feed under consent, stats and XP. */
    private suspend fun recordSocial(manga: Manga, chapter: Chapter, pageCount: Int?) {
        val uid = socialRepository.currentUid ?: return
        val content = SocialIdentity.content(manga) ?: return
        val settings = withTimeout(SOCIAL_TIMEOUT) { socialRepository.getSelf().settings }
        if (settings.invisible || socialRepository.currentUid != uid) return
        val hidden = withTimeout(SOCIAL_TIMEOUT) { socialRepository.watchHidden(uid).first() }
        val chapterKey = ReaderReadingIdentity.chapterKey(content, chapter.url, chapter.scanlator)
        if (settings.feed == "friends" && chapterKey != null && content.contentKey !in hidden) {
            bestEffort("feed") {
                socialRepository.publishFeed(
                    settings.generation,
                    SocialFeedItem.KIND_CHAPTER_READ,
                    content,
                    chapter.name.take(100),
                )
            }
        }
        val pages = (pageCount ?: (chapter.lastPageRead.toInt() + 1)).coerceIn(1, 2000)
        socialRepository.recordChapter(settings.generation, pages, null)
    }

    /** Any title the app stored: the library, or browsed (source.browse, or the app's own Browse). */
    private suspend fun storedManga(mangaId: Long): Manga? = getManga.await(mangaId)

    override suspend fun sources(): List<WebSource> = getEnabledSources.subscribe().first()
        // The "last used" entry repeats a source; the local source isn't browsed from the web.
        .filterNot { it.isUsedLast || it.isLocal() }
        .map { WebSource(it.id, it.name, it.lang, it.supportsLatest, pinned = Pin.Actual in it.pin) }

    override suspend fun source(sourceId: Long): WebSource? {
        val source = catalogue(sourceId) ?: return null
        val pinned = source.id.toString() in sourcePreferences.pinnedSources.get()
        return WebSource(source.id, source.name, source.lang, source.supportsLatest, pinned)
    }

    /** An installed catalogue source other than the local one. */
    private suspend fun catalogue(sourceId: Long): CatalogueSource? =
        (sourceManager.get(sourceId) as? CatalogueSource)?.takeIf { !it.isLocal() }

    /** The extension's launcher icon, as Browse → Sources draws it (ExtensionIconFetcher). */
    override suspend fun sourceIcon(sourceId: Long): ByteArray? = withContext(Dispatchers.IO) {
        val pkgName = extensionManager.getExtensionPackage(sourceId) ?: return@withContext null
        val appInfo = ExtensionLoader.getExtensionPackageInfoFromPkgName(context, pkgName)?.applicationInfo
            ?: return@withContext null
        val drawable = appInfo.loadIcon(context.packageManager)
        val width = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(MAX_ICON_PX) ?: MAX_ICON_PX
        val height = drawable.intrinsicHeight.takeIf { it > 0 && drawable.intrinsicWidth > 0 }
            ?.let { (it * width.toFloat() / drawable.intrinsicWidth).roundToInt().coerceIn(1, MAX_ICON_PX * 4) }
            ?: width
        // Not recycled: toBitmap may hand back the drawable's own bitmap.
        val bitmap = drawable.toBitmap(width, height)
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    override suspend fun filterList(sourceId: Long): FilterList? = withContext(Dispatchers.IO) {
        catalogue(sourceId)?.getFilterList()
    }

    /** One page through the app's Browse paging source (GetRemoteManga), which stores titles via networkToLocalManga. */
    override suspend fun browse(
        sourceId: Long,
        mode: WebBrowseMode,
        query: String,
        page: Int,
        filters: FilterList?,
    ): WebBrowsePage = withContext(Dispatchers.IO) {
        val source = catalogue(sourceId)
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "No source $sourceId")
        val remoteQuery = when (mode) {
            WebBrowseMode.POPULAR -> GetRemoteManga.QUERY_POPULAR
            WebBrowseMode.LATEST -> GetRemoteManga.QUERY_LATEST
            WebBrowseMode.SEARCH -> query
        }
        val paging = getRemoteManga(sourceId, remoteQuery, filters ?: source.getFilterList())
        when (val result = paging.load(PagingSource.LoadParams.Refresh(page.toLong(), BROWSE_PAGE_SIZE, false))) {
            is PagingSource.LoadResult.Page -> WebBrowsePage(
                items = result.data.map { WebBrowseItem(it.id, it.title, it.thumbnailUrl, it.favorite) },
                hasNextPage = result.nextKey != null,
            )
            is PagingSource.LoadResult.Error -> {
                val error = result.throwable
                if (error is NoResultsException) {
                    WebBrowsePage(emptyList(), hasNextPage = false)
                } else {
                    throw WebLibraryException(
                        WebLibraryException.SOURCE_ERROR,
                        error.message ?: error.javaClass.simpleName,
                    )
                }
            }
            is PagingSource.LoadResult.Invalid -> throw WebLibraryException(
                WebLibraryException.SOURCE_ERROR,
                "The source's results changed, try again",
            )
        }
    }

    override suspend fun setInLibrary(
        mangaId: Long,
        inLibrary: Boolean,
        categoryIds: List<Long>?,
    ): WebLibraryMembership? =
        withContext(Dispatchers.IO) {
            withTitleLock(mangaId) {
                val manga = storedManga(mangaId) ?: return@withTitleLock null
                if (inLibrary) addToLibrary(manga, categoryIds) else removeFromLibrary(manga)
                val updated = storedManga(mangaId) ?: manga
                WebLibraryMembership(mangaId, updated.favorite, getCategories.await(mangaId).map { it.id })
            }
        }

    /**
     * The app's "Add to library" (MangaViewModel.toggleFavorite / BrowseSourceViewModel.addFavorite): default chapter
     * flags, date added now, the categories, enhanced trackers, and the chapter fetch when it never happened. For a
     * title already in the library ("Edit categories") given categories replace its own and nothing else changes.
     */
    private suspend fun addToLibrary(manga: Manga, requested: List<Long>?) {
        val userCategories = getCategories.await().filterNot { it.isSystemCategory }.mapTo(HashSet()) { it.id }
        // Decided (and categories checked) before anything changes, so an unknown category leaves the title as it was.
        val change = WebLibraryRules.addChange(
            inLibrary = manga.favorite,
            requested = requested,
            userCategories = userCategories,
            defaultCategory = libraryPreferences.defaultCategory.get(),
        )
        if (!change.addFavorite) {
            change.categories?.let { setMangaCategories.await(manga.id, it) }
            return
        }
        val categories = change.categories.orEmpty()
        setMangaDefaultChapterFlags.await(manga)
        if (!updateManga.awaitUpdateFavorite(manga.id, true)) {
            throw WebLibraryException(WebLibraryException.INTERNAL, "Couldn't add manga ${manga.id}")
        }
        setMangaCategories.await(manga.id, categories)
        appScope.launch {
            bestEffort("tracker binding") {
                addTracks.bindEnhancedTrackers(manga, sourceManager.getOrStub(manga.source))
            }
        }
        // After the answer (it waits for this lock), so a slow source doesn't time the request out.
        appScope.launch {
            withTitleLock(manga.id) {
                val added = storedManga(manga.id) ?: return@withTitleLock
                val chapterCount = getChaptersByMangaId.await(added.id).size
                WebLibraryRules.fetchPlan(added.initialized, chapterCount)?.let { plan ->
                    fetch(added, plan, failQuietly = true)
                }
            }
        }
    }

    /** The app's "Remove from library": not a favorite any more, covers removed, downloads left alone. */
    private suspend fun removeFromLibrary(manga: Manga) {
        if (!manga.favorite) return
        if (updateManga.awaitUpdateFavorite(manga.id, false) && manga.removeCovers(coverCache) != manga) {
            updateManga.awaitUpdateCoverLastModified(manga.id)
        }
    }

    private suspend fun bestEffort(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Web library $what not recorded" }
        }
    }

    private companion object {
        const val MAX_GAP_MS = 60_000L
        val SOCIAL_TIMEOUT = 15.seconds
        const val MAX_ICON_PX = 96
        const val BROWSE_PAGE_SIZE = 25

        /** A browsed title's thumbnail larger than this isn't loaded (it's only shown resized). */
        const val MAX_COVER_BYTES = 8L * 1024 * 1024

        /** The stream's bytes, or null when there are more than [limit]. */
        fun readAtMost(input: InputStream, limit: Long): ByteArray? {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return output.toByteArray()
                total += read
                if (total > limit) return null
                output.write(buffer, 0, read)
            }
        }

        /**
         * A JPEG no wider than [maxWidth] (downscaled by power-of-two sampling, then scaled exactly). [decode] reads
         * the image with the options it's given (bounds only, then sampled).
         */
        fun resizeJpeg(maxWidth: Int, decode: (BitmapFactory.Options) -> Bitmap?): ByteArray? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decode(bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
            val decoded = decode(BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scaled = if (decoded.width > maxWidth) {
                val height = (decoded.height * maxWidth.toFloat() / decoded.width).roundToInt().coerceIn(
                    1,
                    maxWidth * 4,
                )
                Bitmap.createScaledBitmap(decoded, maxWidth, height, true).also {
                    if (it !==
                        decoded
                    ) {
                        decoded.recycle()
                    }
                }
            } else {
                decoded
            }
            return try {
                ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
            } finally {
                scaled.recycle()
            }
        }
    }
}
