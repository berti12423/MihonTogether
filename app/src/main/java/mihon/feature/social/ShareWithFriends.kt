package mihon.feature.social

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.extension.ExtensionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * "Share with friends" on a title page: the title as a chat recommendation (`socialMessage` `send` with `content`),
 * one message per picked friend. See docs/SHARE_WITH_FRIENDS.md.
 */
object TitleShare {
    const val MAX_NOTE = 500

    /** More friends than this get a search box. */
    const val SEARCH_FROM = 8

    /** Chat text rule: one line, trimmed, at most [MAX_NOTE] characters; blank is no text. */
    fun note(text: String): String? = text.replace('\n', ' ').trim().take(MAX_NOTE).ifEmpty { null }

    /** The extension source as shared content carries it; local and stub sources (ID ≤ 0) share nothing. */
    fun source(sourceId: Long, name: String, lang: String, pkg: String?, mangaUrl: String): SocialSource? {
        if (sourceId <= 0L) return null
        return SocialSource(sourceId, name.take(80), lang.take(12), pkg, SocialSource.validUrl(mangaUrl))
    }

    /**
     * A recommended title, for the chat's 📖 picker and this sheet alike: the explicit projection, the public cover
     * link only when "Share covers" is on (never local files or custom covers), and [source] when known.
     */
    fun content(
        base: SocialContent,
        thumbnailUrl: String?,
        shareCovers: Boolean,
        source: SocialSource?,
    ): SocialContent =
        base.copy(coverUrl = if (shareCovers) SocialIdentity.publicCover(thumbnailUrl) else null, source = source)

    fun content(manga: Manga, shareCovers: Boolean, source: SocialSource?): SocialContent? =
        SocialIdentity.content(manga)?.let { content(it, manga.thumbnailUrl, shareCovers, source) }

    /** Friends A–Z by name; [query] matches the name or the handle. */
    fun friends(friends: List<SocialProfile>, query: String): List<SocialProfile> {
        val needle = query.trim().removePrefix("@")
        return friends
            .filter {
                needle.isEmpty() || it.displayName.contains(needle, ignoreCase = true) ||
                    it.handle.contains(needle, ignoreCase = true)
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, SocialProfile::displayName).thenBy { it.uid })
    }

    fun summary(sent: List<SocialProfile>, failed: List<SocialProfile>): ShareSummary = when {
        failed.isEmpty() -> ShareSummary.All(sent.size)
        sent.isEmpty() -> ShareSummary.None(failed)
        else -> ShareSummary.Partial(sent.size, sent.size + failed.size, failed)
    }
}

/** How a share went: everyone got it, some did, or nobody did ([failed] stay picked to try again). */
sealed interface ShareSummary {
    data class All(val count: Int) : ShareSummary
    data class Partial(val sent: Int, val total: Int, val failed: List<SocialProfile>) : ShareSummary
    data class None(val failed: List<SocialProfile>) : ShareSummary

    /** Who stays picked after sending: the friends it didn't reach. */
    fun stillPicked(): List<String> = when (this) {
        is All -> emptyList()
        is Partial -> failed.map { it.uid }
        is None -> failed.map { it.uid }
    }
}

@Immutable
data class ShareWithFriendsState(
    /** Signed in, and the title can be shared (an online source with a public path). */
    val available: Boolean = false,
    val open: Boolean = false,
    val title: String = "",
    /** The source is in incognito: sharing is explicit, but the sheet says friends will see the source. */
    val incognito: Boolean = false,
    /** Accepted friends, only while the sheet is open. */
    val friends: List<SocialProfile> = emptyList(),
    val loaded: Boolean = false,
    val picked: Set<String> = emptySet(),
    val sending: Boolean = false,
    /** The last send's outcome, until the screen showed it. */
    val result: ShareSummary? = null,
    val unavailable: Boolean = false,
)

@AssistedInject
class ShareWithFriendsViewModel(
    @Assisted private val mangaId: Long,
    private val repository: SocialRepository,
    private val getManga: GetManga,
    private val sourceManager: SourceManager,
    private val extensionManager: ExtensionManager,
    private val incognito: GetIncognitoState,
    private val preferences: PreferenceStore,
) : ViewModel() {
    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(mangaId: Long): ShareWithFriendsViewModel
    }

    private val mutableState = MutableStateFlow(ShareWithFriendsState())
    val state: StateFlow<ShareWithFriendsState> = mutableState.asStateFlow()

    private var friendsJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                repository.authChanges().map { it?.uid }.distinctUntilChanged(),
                getManga.subscribe(mangaId).distinctUntilChanged { a, b ->
                    a.title == b.title && a.source == b.source && a.url == b.url
                },
                ::Pair,
            ).collect { (uid, manga) ->
                val shareable = uid != null && SocialIdentity.content(manga) != null
                if (!shareable) close()
                mutableState.update {
                    it.copy(available = shareable, title = manga.title, incognito = incognito.await(manga.source))
                }
            }
        }
    }

    /** Opens the sheet and listens to my accepted friends while it is open (an unfriend drops them at once). */
    fun open() {
        if (!mutableState.value.available || mutableState.value.open) return
        mutableState.update { it.copy(open = true, loaded = false, picked = emptySet(), result = null) }
        friendsJob = viewModelScope.launch {
            repository.watchFriends()
                .catch { error ->
                    logcat(LogPriority.WARN, error) { "Friends for sharing not loaded" }
                    emit(emptyList())
                }
                .collect { friends ->
                    val uids = friends.mapTo(HashSet()) { it.uid }
                    mutableState.update { s ->
                        s.copy(friends = friends, loaded = true, picked = s.picked.intersect(uids))
                    }
                }
        }
    }

    fun close() {
        friendsJob?.cancel()
        friendsJob = null
        mutableState.update { it.copy(open = false, friends = emptyList(), loaded = false, picked = emptySet()) }
    }

    fun toggle(uid: String) = mutableState.update {
        if (it.sending) it else it.copy(picked = if (uid in it.picked) it.picked - uid else it.picked + uid)
    }

    fun consumeResult() = mutableState.update { it.copy(result = null, unavailable = false) }

    /** One message per picked friend, one after another; closes on full success, keeps the missed ones picked. */
    fun send(note: String) {
        val start = mutableState.value
        if (start.sending || start.picked.isEmpty()) return
        val picked = start.friends.filter { it.uid in start.picked }
        viewModelScope.launch {
            mutableState.update { it.copy(sending = true) }
            try {
                val content = buildContent()
                if (content == null) {
                    mutableState.update { it.copy(unavailable = true) }
                    return@launch
                }
                val text = TitleShare.note(note)
                val sent = ArrayList<SocialProfile>()
                val failed = ArrayList<SocialProfile>()
                for (friend in picked) {
                    try {
                        repository.sendMessage(friend.uid, text, content)
                        sent += friend
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logcat(LogPriority.WARN, error) { "Shared title not sent" }
                        failed += friend
                    }
                }
                val summary = TitleShare.summary(sent, failed)
                mutableState.update { it.copy(result = summary, picked = summary.stillPicked().toSet()) }
                if (summary is ShareSummary.All) close()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Title not shared" }
                mutableState.update { it.copy(result = ShareSummary.None(picked)) }
            } finally {
                mutableState.update { it.copy(sending = false) }
            }
        }
    }

    suspend fun loadMedia(uid: String, kind: String, version: Long): ByteArray? =
        repository.loadProfileMedia(uid, kind, version)

    /** Built when sending, from the title as it is now (same rules as the chat's 📖 picker). */
    private suspend fun buildContent(): SocialContent? {
        val manga = getManga.await(mangaId) ?: return null
        val source = sourceManager.get(manga.source)?.let { source ->
            val pkg = extensionManager.loadedExtensionsFlow.first()
                .firstOrNull { extension -> extension.sources.any { it.id == manga.source } }?.pkgName
            TitleShare.source(manga.source, source.name, source.lang, pkg, manga.url)
        }
        val covers = preferences.getBoolean(SHARE_COVERS_KEY, true).get()
        return TitleShare.content(manga, covers, source)
    }

    companion object {
        /** The Friends screen's "Share covers" switch (FriendsViewModel). */
        const val SHARE_COVERS_KEY = "social_share_covers"
    }
}

/** The sheet and its snackbar: always composed on the title page, shows the sheet only while it is open. */
@Composable
fun ShareWithFriendsHost(viewModel: ShareWithFriendsViewModel, snackbarHostState: SnackbarHostState) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val message = state.result?.let { shareMessage(it) }
        ?: if (state.unavailable) stringResource(MR.strings.social_share_unavailable) else null
    // The snackbar runs in the screen's scope: consuming the result changes the key and would cancel it here.
    val scope = rememberCoroutineScope()
    LaunchedEffect(message) {
        if (message == null) return@LaunchedEffect
        viewModel.consumeResult()
        scope.launch { snackbarHostState.showSnackbar(message) }
    }
    if (state.open) ShareWithFriendsSheet(state, viewModel)
}

@Composable
private fun shareMessage(summary: ShareSummary): String = when (summary) {
    is ShareSummary.All -> if (summary.count == 1) {
        stringResource(MR.strings.social_share_sent_one)
    } else {
        stringResource(MR.strings.social_share_sent, summary.count)
    }
    is ShareSummary.Partial -> stringResource(
        MR.strings.social_share_sent_partial,
        summary.sent,
        summary.total,
        summary.failed.joinToString { it.displayName },
    )
    is ShareSummary.None -> stringResource(
        MR.strings.social_share_sent_none,
        summary.failed.joinToString { it.displayName },
    )
}

@Composable
private fun ShareWithFriendsSheet(state: ShareWithFriendsState, viewModel: ShareWithFriendsViewModel) {
    var note by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(state.friends, query) { TitleShare.friends(state.friends, query) }
    AdaptiveSheet(onDismissRequest = viewModel::close) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(MR.strings.social_share_with_friends), style = MaterialTheme.typography.titleMedium)
            Text(
                state.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.incognito) {
                Text(
                    stringResource(MR.strings.social_share_source_visible),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.friends.size > TitleShare.SEARCH_FROM) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(40) },
                    placeholder = { Text(stringResource(MR.strings.social_share_search_friends)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            when {
                !state.loaded -> LinearProgressIndicator(Modifier.fillMaxWidth())
                state.friends.isEmpty() -> Text(
                    stringResource(MR.strings.social_share_no_friends),
                    style = MaterialTheme.typography.bodyMedium,
                )
                else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(shown, key = { it.uid }) { friend ->
                        FriendPickRow(friend, friend.uid in state.picked, viewModel::loadMedia) {
                            viewModel.toggle(friend.uid)
                        }
                    }
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { note = it.replace('\n', ' ').take(TitleShare.MAX_NOTE) },
                placeholder = { Text(stringResource(MR.strings.social_share_note_hint)) },
                singleLine = true,
                enabled = !state.sending,
                modifier = Modifier.fillMaxWidth(),
            )
            if (state.sending) LinearProgressIndicator(Modifier.fillMaxWidth())
            Button(
                onClick = { viewModel.send(note) },
                enabled = state.picked.isNotEmpty() && !state.sending,
                modifier = Modifier.align(Alignment.End),
            ) { Text(stringResource(MR.strings.social_chat_send)) }
        }
    }
}

@Composable
private fun FriendPickRow(
    friend: SocialProfile,
    picked: Boolean,
    loadMedia: ProfileMediaLoader,
    onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Checkbox, onClick = onToggle).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ProfileAvatar(friend, loadMedia, 36.dp)
        Column(Modifier.weight(1f)) {
            Text(friend.displayName, style = MaterialTheme.typography.titleSmall)
            Text(
                "@${friend.handle}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Checkbox(checked = picked, onCheckedChange = null)
    }
}
