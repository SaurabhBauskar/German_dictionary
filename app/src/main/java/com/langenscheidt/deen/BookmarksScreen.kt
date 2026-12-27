package com.langenscheidt.deen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** [found] is null when this dictionary has no such entry; [candidates] then share its spelling. */
data class SavedWord(val bookmark: Bookmark, val found: EntryPreview?, val candidates: List<EntryPreview>)

sealed interface BookmarksState {
    data object Loading : BookmarksState
    data object Failed : BookmarksState
    data class Loaded(val words: List<SavedWord>) : BookmarksState
}

@HiltViewModel
class BookmarksViewModel @Inject constructor(
    private val dao: BookmarkDao,
    private val store: DictionaryStore,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    /** An empty list is only claimed once it was really read. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<BookmarksState> = dao.all()
        .mapLatest<_, BookmarksState> { bookmarks ->
            val words = store.query { ds ->
                bookmarks.map { bookmark ->
                    val entry = ds.entry(bookmark.key)
                    SavedWord(
                        bookmark,
                        found = entry?.let(ds::preview),
                        candidates = if (entry != null) emptyList() else ds.entriesSpelled(bookmark.headwordNorm).map(ds::preview),
                    )
                }
            }
            BookmarksState.Loaded(words)
        }
        .catch {
            diagnostics.error("bookmarks could not be read", it)
            emit(BookmarksState.Failed)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookmarksState.Loading)

    /** Each returns a message if it failed. */
    suspend fun remove(bookmark: Bookmark) = diagnostics.savingUserData { dao.delete(bookmark) }
    suspend fun restore(bookmark: Bookmark) = diagnostics.savingUserData { dao.add(bookmark) }
    suspend fun relink(bookmark: Bookmark, entry: Entry) = diagnostics.savingUserData { dao.relink(bookmark, entry) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarksScreen(
    onEntry: (StableKey) -> Unit,
    onBack: () -> Unit,
    viewModel: BookmarksViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun remove(bookmark: Bookmark) = scope.launch {
        val error = viewModel.remove(bookmark)
        if (error != null) {
            snackbar.showSnackbar(error)
        } else if (snackbar.showSnackbar("Removed “${bookmark.headword}”", "Undo") == SnackbarResult.ActionPerformed) {
            viewModel.restore(bookmark)?.let { snackbar.showSnackbar(it) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bookmarks") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val all = when (val s = state) {
            BookmarksState.Loading -> return@Scaffold
            BookmarksState.Failed -> {
                Text(
                    "Your bookmarks could not be read. Diagnostics has the details.",
                    Modifier.padding(padding).padding(24.dp),
                )
                return@Scaffold
            }
            is BookmarksState.Loaded -> s.words
        }
        if (all.isEmpty()) {
            Text("No bookmarks yet. Open a word and tap Save.", Modifier.padding(padding).padding(24.dp))
            return@Scaffold
        }
        val (kept, changed) = all.partition { it.found != null }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            // First, so words lost to a dictionary update are never overlooked. ADR-001.
            if (changed.isNotEmpty()) {
                item {
                    Text(
                        "The dictionary was updated. ${changed.size} of ${all.size} saved words need your attention.",
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(changed, key = { it.bookmark.id }) { word ->
                    ChangedWord(
                        word,
                        onPick = { entry ->
                            scope.launch { viewModel.relink(word.bookmark, entry)?.let { snackbar.showSnackbar(it) } }
                        },
                        onRemove = { remove(word.bookmark) },
                    )
                }
            }
            items(kept, key = { it.bookmark.id }) { word ->
                val preview = word.found!!
                EntryRow(
                    preview,
                    trailing = { TextButton(onClick = { remove(word.bookmark) }) { Text("Remove") } },
                ) { onEntry(preview.entry.key) }
            }
        }
    }
}

@Composable
private fun ChangedWord(word: SavedWord, onPick: (Entry) -> Unit, onRemove: () -> Unit) = Column(
    Modifier.padding(top = 12.dp),
) {
    val headword = word.bookmark.headword
    Text(
        if (word.candidates.isEmpty()) {
            "“$headword” is no longer in the dictionary under this spelling."
        } else {
            "“$headword” has changed. Tap the entry you meant to keep it:"
        },
        Modifier.padding(horizontal = 16.dp),
    )
    word.candidates.forEach { candidate ->
        EntryRow(candidate, Modifier.padding(start = 24.dp)) { onPick(candidate.entry) }
    }
    TextButton(onClick = onRemove, Modifier.padding(horizontal = 4.dp)) { Text("Remove “$headword”") }
    HorizontalDivider()
}
