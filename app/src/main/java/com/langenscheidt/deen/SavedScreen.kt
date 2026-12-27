package com.langenscheidt.deen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface SavedState {
    data object Loading : SavedState
    data object Failed : SavedState
    data class Loaded(val words: List<SavedWord>) : SavedState
}

@HiltViewModel
class SavedViewModel @Inject constructor(
    private val bookmarks: Bookmarks,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    val state: StateFlow<SavedState> = bookmarks.words
        .map<_, SavedState> { SavedState.Loaded(it) }
        .catch {
            diagnostics.error("saved words could not be read", it)
            emit(SavedState.Failed)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SavedState.Loading)

    fun remove(bookmark: Bookmark) {
        viewModelScope.launch {
            diagnostics.guard("saved word could not be removed") { bookmarks.remove(bookmark) }
        }
    }
}

/** Every saved word, including those the installed dictionary no longer has. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavedScreen(
    onEntry: (StableKey) -> Unit,
    onSearch: (String) -> Unit,
    onBack: () -> Unit,
    viewModel: SavedViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Saved words") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        when (val s = state) {
            SavedState.Loading -> Unit
            SavedState.Failed -> Text(
                "Your saved words could not be read. Diagnostics has the details.",
                Modifier.padding(padding).padding(24.dp),
            )
            is SavedState.Loaded -> if (s.words.isEmpty()) {
                Text("Nothing saved yet. Open a word and tap Save.", Modifier.padding(padding).padding(24.dp))
            } else {
                // Missing words first: they are the ones that need the user.
                val (found, missing) = s.words.partition { it.preview != null }
                LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                    if (missing.isNotEmpty()) {
                        item { Heading("Not in this dictionary. Tap to search.") }
                        items(missing, key = { it.bookmark.id }) { word ->
                            ListItem(
                                headlineContent = { Text(word.bookmark.headword) },
                                supportingContent = { Text(word.bookmark.key.source.label) },
                                trailingContent = {
                                    TextButton(onClick = { viewModel.remove(word.bookmark) }) { Text("Remove") }
                                },
                                modifier = Modifier.clickable { onSearch(word.bookmark.headword) },
                            )
                        }
                    }
                    if (missing.isNotEmpty() && found.isNotEmpty()) item { Heading("Found") }
                    items(found, key = { it.bookmark.id }) { word ->
                        val preview = checkNotNull(word.preview)
                        EntryRow(preview) { onEntry(preview.entry.key) }
                        if (word.moved) {
                            Text(
                                "Saved as “${word.bookmark.headword}” from ${word.bookmark.key.source.label}. " +
                                    "The dictionary changed, so check that this is the right entry.",
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) = Text(
    text,
    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    style = MaterialTheme.typography.titleSmall,
)
