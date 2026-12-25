package mihon.feature.weblibrary

import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger

/*
 * "My library on the website", phone side: the data channel protocol from docs/WEB_LIBRARY_PROTOCOL.md (section 2
 * and 3). Pure: everything the phone owns goes through [WebLibraryBackend], and frames leave through [WebLibrarySink],
 * so the request rules are unit-tested with fakes. All IDs are strings on the wire.
 */

/** Wire constants and the binary chunk framing. */
object WebLibraryWire {
    const val PROTOCOL = 1
    const val MAX_CONCURRENT = 4

    /** Bytes 0-3 request id, 4-7 chunk index (both uint32, big-endian). */
    const val HEADER_BYTES = 8
    const val MAX_PAYLOAD = 16_376

    const val DEFAULT_COVER_WIDTH = 300
    const val MIN_COVER_WIDTH = 100
    const val MAX_COVER_WIDTH = 600

    fun chunkCount(size: Int): Int = (size + MAX_PAYLOAD - 1) / MAX_PAYLOAD

    /** Binary frame [index] of the response to request [id]: header plus at most [MAX_PAYLOAD] bytes of [bytes]. */
    fun frame(id: Long, index: Int, bytes: ByteArray): ByteArray {
        val offset = index * MAX_PAYLOAD
        require(index >= 0 && offset < bytes.size) { "No chunk $index" }
        val length = minOf(MAX_PAYLOAD, bytes.size - offset)
        val frame = ByteArray(HEADER_BYTES + length)
        putUInt32(frame, 0, id)
        putUInt32(frame, 4, index.toLong())
        System.arraycopy(bytes, offset, frame, HEADER_BYTES, length)
        return frame
    }

    private fun putUInt32(target: ByteArray, at: Int, value: Long) {
        target[at] = (value ushr 24 and 0xFF).toInt().toByte()
        target[at + 1] = (value ushr 16 and 0xFF).toInt().toByte()
        target[at + 2] = (value ushr 8 and 0xFF).toInt().toByte()
        target[at + 3] = (value and 0xFF).toInt().toByte()
    }

    /** The image type from its first bytes; JPEG when unknown (covers are always re-encoded as JPEG). */
    fun sniff(bytes: ByteArray): String {
        fun at(index: Int) = bytes.getOrNull(index)?.toInt()?.and(0xFF) ?: -1
        fun ascii(from: Int, text: String) = text.indices.all { at(from + it) == text[it].code }
        return when {
            at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> "image/jpeg"
            at(0) == 0x89 && ascii(1, "PNG") -> "image/png"
            ascii(0, "GIF8") -> "image/gif"
            ascii(0, "RIFF") && ascii(8, "WEBP") -> "image/webp"
            ascii(4, "ftypavif") || ascii(4, "ftypavis") -> "image/avif"
            else -> "image/jpeg"
        }
    }

    /** Mihon's SManga status codes as the protocol's names. */
    fun status(code: Long): String = when (code) {
        1L -> "ongoing"
        2L -> "completed"
        3L -> "licensed"
        4L -> "publishing_finished"
        5L -> "cancelled"
        6L -> "on_hiatus"
        else -> "unknown"
    }

    /**
     * A resolved reader mode flag (never DEFAULT) as the protocol's name: paged left/right, paged vertical, or the
     * long strip (webtoon and continuous vertical).
     */
    fun readingMode(flag: Int): String = when (flag) {
        2 -> "rtl"
        3 -> "vertical"
        4, 5 -> "webtoon"
        else -> "ltr"
    }

    /**
     * The order of Browse → Sources: pinned sources first (by name), then by language with sources without one
     * last, then by name.
     */
    fun sortSources(sources: List<WebSource>): List<WebSource> = sources.sortedWith(
        compareBy<WebSource> { !it.pinned }
            .thenBy { if (it.pinned) "" else it.lang.ifEmpty { NO_LANGUAGE_LAST } }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
    )

    private const val NO_LANGUAGE_LAST = "\uFFFF"
}

data class WebCategory(val id: Long, val name: String, val order: Long)

data class WebManga(
    val id: Long,
    val title: String,
    val author: String?,
    val sourceId: Long,
    val sourceName: String,
    val unread: Long,
    val downloaded: Int,
    /** As stored: the default category is 0 (the protocol leaves it out). */
    val categoryIds: List<Long>,
    val coverVersion: Long,
    val lastRead: Long?,
    val dateAdded: Long,
)

data class WebLibrary(val categories: List<WebCategory>, val manga: List<WebManga>)

data class WebChapter(
    val id: Long,
    val name: String,
    val number: Double,
    val scanlator: String?,
    val read: Boolean,
    val bookmark: Boolean,
    val lastPageRead: Long,
    val downloaded: Boolean,
    val dateUpload: Long,
)

data class WebMangaDetails(
    val id: Long,
    val title: String,
    val author: String?,
    val artist: String?,
    val description: String?,
    val status: String,
    val genres: List<String>,
    val sourceName: String,
    val url: String?,
    val readingMode: String,
    /** Newest first (the source's order). */
    val chapters: List<WebChapter>,
    val inLibrary: Boolean,
    /** As stored: the default category is 0 (the protocol leaves it out). */
    val categoryIds: List<Long>,
)

/** A catalogue source as Browse → Sources shows it. */
data class WebSource(
    val id: Long,
    val name: String,
    val lang: String,
    val supportsLatest: Boolean,
    val pinned: Boolean,
)

enum class WebBrowseMode(val wire: String) {
    POPULAR("popular"),
    LATEST("latest"),
    SEARCH("search"),
}

data class WebBrowseItem(val id: Long, val title: String, val thumbnailUrl: String?, val inLibrary: Boolean)

data class WebBrowsePage(val items: List<WebBrowseItem>, val hasNextPage: Boolean)

/** A title's library membership after `manga.library`; the default category is 0 (the protocol leaves it out). */
data class WebLibraryMembership(val mangaId: Long, val inLibrary: Boolean, val categoryIds: List<Long>)

/** What to fetch from the source before showing a title (as the app's manga screen decides on opening it). */
data class WebFetchPlan(val details: Boolean, val chapters: Boolean)

/** [categories] null = leave the title's categories as they are. */
data class WebAddChange(val addFavorite: Boolean, val categories: List<Long>?)

/** The app's own decisions for browsed titles, kept pure so they are unit-tested. */
object WebLibraryRules {
    /**
     * The categories "Add to library" puts a title in: [requested] when given (empty or "0" = the default category,
     * unknown ids are not_found), else the app's default category setting; "always ask" (-1), "Default" (0) and a
     * deleted category all mean the default category. [userCategories] leaves the system category out.
     */
    fun categoriesForAdd(requested: List<Long>?, userCategories: Set<Long>, defaultCategory: Int): List<Long> {
        if (requested == null) return listOfNotNull(defaultCategory.toLong().takeIf { it in userCategories })
        val ids = requested.filter { it != 0L }.distinct()
        ids.firstOrNull { it !in userCategories }?.let { unknown ->
            throw WebLibraryException(WebLibraryException.NOT_FOUND, "No category $unknown")
        }
        return ids
    }

    /**
     * What `manga.library` with `inLibrary: true` does to a title. Newly added: favorite now, [categoriesForAdd].
     * Already in the library ("Edit categories"): favorite and date added stay; given categories replace the title's
     * (`[]` = the default category), null leaves them as they are.
     */
    fun addChange(
        inLibrary: Boolean,
        requested: List<Long>?,
        userCategories: Set<Long>,
        defaultCategory: Int,
    ): WebAddChange = if (inLibrary) {
        WebAddChange(addFavorite = false, categories = requested?.let { categoriesForAdd(it, userCategories, 0) })
    } else {
        WebAddChange(addFavorite = true, categories = categoriesForAdd(requested, userCategories, defaultCategory))
    }

    /** Details when never fetched, chapters when there are none; null when nothing is missing. */
    fun fetchPlan(initialized: Boolean, chapterCount: Int): WebFetchPlan? =
        WebFetchPlan(details = !initialized, chapters = chapterCount == 0).takeIf { it.details || it.chapters }

    /** `manga.details` fetches browsed titles only; library titles are refreshed by the app's own updates. */
    fun detailsFetchPlan(inLibrary: Boolean, initialized: Boolean, chapterCount: Int): WebFetchPlan? =
        if (inLibrary) null else fetchPlan(initialized, chapterCount)
}

/** A chapter opened for this connection: from disk when downloaded, otherwise its page list from the source. */
interface WebOpenedChapter {
    val pageCount: Int
    val downloaded: Boolean

    /** Page [index] (already checked to be in range). Throws [WebLibraryException] on a source error. */
    suspend fun image(index: Int): ByteArray

    fun close()
}

/** What `chapter.progress` needs to know first. */
data class WebProgressTarget(val read: Boolean, val incognito: Boolean)

class WebLibraryException(val code: String, message: String) : Exception(message) {
    companion object {
        const val BAD_REQUEST = "bad_request"
        const val NOT_FOUND = "not_found"
        const val SOURCE_ERROR = "source_error"
        const val BUSY = "busy"
        const val UNSUPPORTED_PROTOCOL = "unsupported_protocol"
        const val INTERNAL = "internal"
    }
}

/**
 * The phone's library and sources, as the protocol reads and updates them. Titles are any the app has stored (the
 * library or browsed through `source.browse`); `library()` and `librarySize()` are the library only.
 */
interface WebLibraryBackend {
    suspend fun librarySize(): Int
    suspend fun library(): WebLibrary

    /** JPEG no wider than [maxWidth], or null when there's no cover (or no such title). */
    suspend fun cover(mangaId: Long, maxWidth: Int): ByteArray?

    /** Null when there's no such title. A browsed title is fetched from the source first when needed. */
    suspend fun details(mangaId: Long): WebMangaDetails?

    /** Null when there's no such chapter. */
    suspend fun openChapter(chapterId: Long): WebOpenedChapter?
    suspend fun progressTarget(chapterId: Long): WebProgressTarget?

    /** Saves the last page and read state, and the history (read now), like the reader. */
    suspend fun saveProgress(chapterId: Long, lastPageRead: Int, read: Boolean)

    /** The chapter was just finished: count it like the reader does (stats, XP, the activity feed). */
    suspend fun chapterFinished(chapterId: Long, pageCount: Int?)

    /** The sources Browse → Sources lists (no local source, no hidden ones), in any order; the protocol sorts. */
    suspend fun sources(): List<WebSource>

    /** An installed catalogue source other than the local one, or null. */
    suspend fun source(sourceId: Long): WebSource?

    /** PNG of the source's extension icon, at most 96 px wide, or null. */
    suspend fun sourceIcon(sourceId: Long): ByteArray?

    /** A fresh `getFilterList()` of the source, or null when there's no such source. */
    suspend fun filterList(sourceId: Long): FilterList?

    /**
     * Page [page] (from 1) of the source, each title stored like the app's Browse does. [query] is empty unless
     * [mode] is search; [filters] null means the source's defaults. Throws source_error.
     */
    suspend fun browse(
        sourceId: Long,
        mode: WebBrowseMode,
        query: String,
        page: Int,
        filters: FilterList?,
    ): WebBrowsePage

    /** Adds or removes the title like the app's "Add to library"; null when there's no such title. */
    suspend fun setInLibrary(mangaId: Long, inLibrary: Boolean, categoryIds: List<Long>?): WebLibraryMembership?
}

/** Outgoing frames. Implementations apply flow control (suspend while the channel's buffer is full). */
interface WebLibrarySink {
    suspend fun sendText(text: String)
    suspend fun sendBinary(frame: ByteArray)
}

data class WebLibraryHostInfo(val deviceName: String, val appBuild: Int)

/**
 * One browser connection. [receive] runs on the data channel's thread: it checks the request synchronously (hello,
 * the 4-request limit) and handles it in [scope].
 */
class WebLibrarySession(
    private val backend: WebLibraryBackend,
    private val info: WebLibraryHostInfo,
    private val sink: WebLibrarySink,
    private val scope: CoroutineScope,
    private val onRequest: () -> Unit = {},
) {
    @Volatile private var greeted = false
    private val active = AtomicInteger(0)
    private val chapterLock = Mutex()
    private val chapters = LinkedHashMap<Long, CompletableDeferred<WebOpenedChapter?>>()

    @Volatile private var closed = false

    fun receive(text: String) {
        if (closed) return
        val request = parse(text) ?: return
        onRequest()
        val (id, method, params) = request
        if (method == null) return reply(id, error(WebLibraryException.BAD_REQUEST, "Missing method"))
        if (method == "hello") {
            val protocol = params["protocol"]?.jsonInt()
            if (protocol != WebLibraryWire.PROTOCOL) {
                return reply(
                    id,
                    error(
                        WebLibraryException.UNSUPPORTED_PROTOCOL,
                        "The phone speaks protocol ${WebLibraryWire.PROTOCOL}",
                    ),
                )
            }
            greeted = true
        } else if (!greeted) {
            return reply(id, error(WebLibraryException.BAD_REQUEST, "Send hello first"))
        }
        if (active.incrementAndGet() > WebLibraryWire.MAX_CONCURRENT) {
            active.decrementAndGet()
            return reply(id, error(WebLibraryException.BUSY, "At most ${WebLibraryWire.MAX_CONCURRENT} requests"))
        }
        scope.launch {
            try {
                handle(id, method, params)
            } finally {
                active.decrementAndGet()
            }
        }
    }

    /** Closes the chapters opened for this connection (archive files, page lists). */
    fun close() {
        closed = true
        scope.launch {
            chapterLock.withLock {
                chapters.values.forEach { deferred -> closeQuietly(deferred) }
                chapters.clear()
            }
        }
    }

    private fun reply(id: Long, message: JsonObject) {
        scope.launch { send(id, message) }
    }

    private suspend fun send(id: Long, message: JsonObject) {
        sink.sendText(JsonObject(mapOf("id" to JsonPrimitive(id)) + message).toString())
    }

    private suspend fun handle(id: Long, method: String, params: JsonObject) {
        try {
            when (method) {
                "hello" -> send(id, result(hello()))
                "library.list" -> send(id, result(libraryList()))
                "manga.cover" -> cover(id, params)
                "manga.details" -> send(id, result(details(params)))
                "chapter.pages" -> send(id, result(chapterPages(params)))
                "page.image" -> pageImage(id, params)
                "chapter.progress" -> send(id, result(progress(params)))
                "sources.list" -> send(id, result(sourcesList()))
                "source.icon" -> sourceIcon(id, params)
                "source.filters" -> send(id, result(sourceFilters(params)))
                "source.browse" -> send(id, result(browse(params)))
                "manga.library" -> send(id, result(setInLibrary(params)))
                else -> throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Unknown method $method")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: WebLibraryException) {
            send(id, error(error.code, error.message.orEmpty()))
        } catch (error: Exception) {
            send(id, error(WebLibraryException.INTERNAL, error.message ?: error.javaClass.simpleName))
        }
    }

    private suspend fun hello() = buildJsonObject {
        put("protocol", WebLibraryWire.PROTOCOL)
        put("deviceName", info.deviceName)
        put("appBuild", info.appBuild)
        put("librarySize", backend.librarySize())
        put("features", strings(listOf(FEATURE_BROWSE)))
    }

    private suspend fun libraryList(): JsonObject {
        val library = backend.library()
        val uncategorized = library.manga.any { manga -> manga.categoryIds.none { it != 0L } }
        val categories = library.categories
            .filter { it.id != 0L || uncategorized }
            .sortedBy { it.order }
        return buildJsonObject {
            put(
                "categories",
                buildJsonArray {
                    categories.forEach { category ->
                        add(
                            buildJsonObject {
                                put("categoryId", category.id.toString())
                                put("name", category.name)
                                put("order", category.order)
                            },
                        )
                    }
                },
            )
            put(
                "manga",
                buildJsonArray {
                    library.manga.forEach { manga ->
                        add(
                            buildJsonObject {
                                put("mangaId", manga.id.toString())
                                put("title", manga.title)
                                put("author", manga.author)
                                put("sourceId", manga.sourceId.toString())
                                put("sourceName", manga.sourceName)
                                put("unread", manga.unread)
                                put("downloaded", manga.downloaded)
                                put("categoryIds", categoryIds(manga.categoryIds))
                                put("coverVersion", manga.coverVersion.toString())
                                put("lastRead", manga.lastRead)
                                put("dateAdded", manga.dateAdded)
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun cover(id: Long, params: JsonObject) {
        val mangaId = params.id("mangaId")
        val maxWidth = (params["maxWidth"]?.jsonInt() ?: WebLibraryWire.DEFAULT_COVER_WIDTH)
            .coerceIn(WebLibraryWire.MIN_COVER_WIDTH, WebLibraryWire.MAX_COVER_WIDTH)
        val bytes = backend.cover(mangaId, maxWidth)
            ?.takeIf { it.isNotEmpty() }
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "No cover for $mangaId")
        sendBinary(id, bytes)
    }

    private suspend fun details(params: JsonObject): JsonObject {
        val mangaId = params.id("mangaId")
        val details = backend.details(mangaId)
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "No manga $mangaId")
        return buildJsonObject {
            put("mangaId", details.id.toString())
            put("title", details.title)
            put("author", details.author)
            put("artist", details.artist)
            put("description", details.description)
            put("status", details.status)
            put("genres", strings(details.genres))
            put("sourceName", details.sourceName)
            put("url", details.url)
            put("readingMode", details.readingMode)
            put("inLibrary", details.inLibrary)
            put("categoryIds", categoryIds(details.categoryIds))
            put(
                "chapters",
                buildJsonArray {
                    details.chapters.forEach { chapter ->
                        add(
                            buildJsonObject {
                                put("chapterId", chapter.id.toString())
                                put("name", chapter.name)
                                put("number", if (chapter.number >= 0) chapter.number else -1.0)
                                put("scanlator", chapter.scanlator)
                                put("read", chapter.read)
                                put("bookmark", chapter.bookmark)
                                put("lastPageRead", chapter.lastPageRead)
                                put("downloaded", chapter.downloaded)
                                put("dateUpload", chapter.dateUpload.coerceAtLeast(0))
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun chapterPages(params: JsonObject): JsonObject {
        val chapterId = params.id("chapterId")
        val chapter = opened(chapterId)
        return buildJsonObject {
            put("chapterId", chapterId.toString())
            put("pageCount", chapter.pageCount)
            put("downloaded", chapter.downloaded)
        }
    }

    private suspend fun pageImage(id: Long, params: JsonObject) {
        val chapterId = params.id("chapterId")
        val index = params["index"]?.jsonInt()
            ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Missing index")
        val chapter = opened(chapterId)
        if (index !in 0..<chapter.pageCount) {
            throw WebLibraryException(WebLibraryException.NOT_FOUND, "Page $index isn't in chapter $chapterId")
        }
        sendBinary(id, chapter.image(index))
    }

    private suspend fun progress(params: JsonObject): JsonObject {
        val chapterId = params.id("chapterId")
        val lastPageRead = params["lastPageRead"]?.jsonInt()?.takeIf { it >= 0 }
            ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Missing lastPageRead")
        val read = (params["read"] as? JsonPrimitive)?.booleanOrNull ?: false
        val target = backend.progressTarget(chapterId)
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "Chapter $chapterId isn't in the library")
        // Incognito (the app's or the title's source): nothing is recorded, like the reader.
        if (!target.incognito) {
            backend.saveProgress(chapterId, lastPageRead, read = target.read || read)
            if (read && !target.read) backend.chapterFinished(chapterId, openedPageCount(chapterId))
        }
        return buildJsonObject { put("ok", true) }
    }

    private suspend fun sourcesList(): JsonObject = buildJsonObject {
        put(
            "sources",
            buildJsonArray {
                WebLibraryWire.sortSources(backend.sources()).forEach { source ->
                    add(
                        buildJsonObject {
                            put("sourceId", source.id.toString())
                            put("name", source.name)
                            put("lang", source.lang)
                            put("supportsLatest", source.supportsLatest)
                            put("pinned", source.pinned)
                        },
                    )
                }
            },
        )
    }

    private suspend fun sourceIcon(id: Long, params: JsonObject) {
        val sourceId = params.id("sourceId")
        val bytes = backend.sourceIcon(sourceId)
            ?.takeIf { it.isNotEmpty() }
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "No icon for $sourceId")
        sendBinary(id, bytes)
    }

    private suspend fun sourceFilters(params: JsonObject): JsonObject {
        val sourceId = params.id("sourceId")
        val filters = backend.filterList(sourceId) ?: throw noSource(sourceId)
        return buildJsonObject { put("filters", WebLibraryFilters.toJson(filters)) }
    }

    private suspend fun browse(params: JsonObject): JsonObject {
        val sourceId = params.id("sourceId")
        val modeName = (params["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val mode = WebBrowseMode.entries.firstOrNull { it.wire == modeName }
            ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Unknown mode $modeName")
        val page = when (val value = params["page"]) {
            null, JsonNull -> 1
            else -> value.jsonInt()?.takeIf { it >= 1 }
                ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Pages start at 1")
        }
        val query = when (val value = params["query"]) {
            null, JsonNull -> ""
            else -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "The query must be text")
        }
        val filterStates = when (val value = params["filters"]) {
            null, JsonNull -> null
            is JsonArray -> value
            else -> throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Filters must be a list or null")
        }
        val source = backend.source(sourceId) ?: throw noSource(sourceId)
        if (mode == WebBrowseMode.LATEST && !source.supportsLatest) {
            throw WebLibraryException(WebLibraryException.BAD_REQUEST, "${source.name} has no latest list")
        }
        val search = mode == WebBrowseMode.SEARCH
        val filters = if (search && filterStates != null) {
            val fresh = backend.filterList(sourceId) ?: throw noSource(sourceId)
            WebLibraryFilters.apply(fresh, filterStates)
            fresh
        } else {
            null
        }
        val result = backend.browse(sourceId, mode, if (search) query else "", page, filters)
        return buildJsonObject {
            put(
                "items",
                buildJsonArray {
                    result.items.forEach { item ->
                        add(
                            buildJsonObject {
                                put("mangaId", item.id.toString())
                                put("title", item.title)
                                put("thumbnailUrl", item.thumbnailUrl)
                                put("inLibrary", item.inLibrary)
                            },
                        )
                    }
                },
            )
            put("hasNextPage", result.hasNextPage)
        }
    }

    private suspend fun setInLibrary(params: JsonObject): JsonObject {
        val mangaId = params.id("mangaId")
        val inLibrary = (params["inLibrary"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }
            ?.booleanOrNull
            ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Missing inLibrary")
        val requested = when (val value = params["categoryIds"]) {
            null, JsonNull -> null
            is JsonArray -> value.map { element ->
                (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.toLongOrNull()
                    ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Category ids are strings")
            }
            else -> throw WebLibraryException(WebLibraryException.BAD_REQUEST, "categoryIds must be a list or null")
        }
        val state = backend.setInLibrary(mangaId, inLibrary, requested)
            ?: throw WebLibraryException(WebLibraryException.NOT_FOUND, "No manga $mangaId")
        return buildJsonObject {
            put("mangaId", state.mangaId.toString())
            put("inLibrary", state.inLibrary)
            put("categoryIds", categoryIds(state.categoryIds))
        }
    }

    private suspend fun sendBinary(id: Long, bytes: ByteArray) {
        if (bytes.isEmpty()) throw WebLibraryException(WebLibraryException.NOT_FOUND, "Empty image")
        val chunks = WebLibraryWire.chunkCount(bytes.size)
        send(
            id,
            result(
                buildJsonObject {
                    put("contentType", WebLibraryWire.sniff(bytes))
                    put("size", bytes.size)
                    put("chunks", chunks)
                },
            ),
        )
        for (index in 0..<chunks) sink.sendBinary(WebLibraryWire.frame(id, index, bytes))
    }

    /** The chapter, opened once per connection and shared by its requests; the oldest of [MAX_OPEN] is closed. */
    private suspend fun opened(chapterId: Long): WebOpenedChapter {
        var owner = false
        val deferred = chapterLock.withLock {
            chapters.remove(chapterId)?.also { chapters[chapterId] = it }
                ?: CompletableDeferred<WebOpenedChapter?>().also { created ->
                    owner = true
                    chapters[chapterId] = created
                    while (chapters.size > MAX_OPEN) {
                        val oldest = chapters.keys.first()
                        chapters.remove(oldest)?.let(::closeQuietly)
                    }
                }
        }
        if (owner) {
            try {
                deferred.complete(backend.openChapter(chapterId))
            } catch (error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }
        val chapter = try {
            deferred.await()
        } catch (error: CancellationException) {
            // The request that was opening it went away; this one is still running.
            currentCoroutineContext().ensureActive()
            forget(chapterId, deferred)
            throw WebLibraryException(WebLibraryException.SOURCE_ERROR, "Loading the chapter was interrupted")
        } catch (error: Exception) {
            forget(chapterId, deferred)
            if (error is WebLibraryException) throw error
            throw WebLibraryException(WebLibraryException.SOURCE_ERROR, error.message ?: error.javaClass.simpleName)
        }
        if (chapter == null) {
            forget(chapterId, deferred)
            throw WebLibraryException(WebLibraryException.NOT_FOUND, "Chapter $chapterId isn't in the library")
        }
        return chapter
    }

    private suspend fun openedPageCount(chapterId: Long): Int? = chapterLock.withLock {
        chapters[chapterId]?.takeIf { it.isCompleted && !it.isCancelled }?.let { deferred ->
            runCatching { deferred.getCompleted()?.pageCount }.getOrNull()
        }
    }

    private suspend fun forget(chapterId: Long, deferred: Deferred<WebOpenedChapter?>) {
        chapterLock.withLock { if (chapters[chapterId] === deferred) chapters.remove(chapterId) }
    }

    private fun closeQuietly(deferred: Deferred<WebOpenedChapter?>) {
        if (deferred.isCompleted && !deferred.isCancelled) {
            runCatching { deferred.getCompleted()?.close() }
        } else {
            deferred.invokeOnCompletion { cause ->
                if (cause == null) runCatching { deferred.getCompleted()?.close() }
            }
        }
    }

    private fun parse(text: String): Triple<Long, String?, JsonObject>? {
        val message = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val id = (message["id"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?.takeIf { it in 1..MAX_ID } ?: return null
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        return Triple(id, method, params)
    }

    private companion object {
        const val MAX_OPEN = 3
        const val MAX_ID = 0xFFFF_FFFFL
        const val FEATURE_BROWSE = "browse"

        fun result(value: JsonObject) = JsonObject(mapOf("result" to value))

        fun noSource(sourceId: Long) = WebLibraryException(WebLibraryException.NOT_FOUND, "No source $sourceId")

        /** Stored category ids on the wire: strings, without the default category 0. */
        fun categoryIds(ids: List<Long>) = strings(ids.filter { it != 0L }.map(Long::toString))

        fun error(code: String, message: String) = JsonObject(
            mapOf(
                "error" to buildJsonObject {
                    put("code", code)
                    put("message", message)
                },
            ),
        )

        fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

        fun JsonElement.jsonInt(): Int? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { primitive ->
            primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
        }

        /** A string ID (numbers are accepted too); bad_request otherwise. */
        fun JsonObject.id(name: String): Long =
            (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.toLongOrNull()
                ?: throw WebLibraryException(WebLibraryException.BAD_REQUEST, "Missing $name")
    }
}
