package com.langenscheidt.deen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.langenscheidt.deen.dictionary.DictionaryDataSource
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** An entry plus the start of its first definition, which is what tells homonyms apart. */
data class EntryPreview(val entry: Entry, val definition: String?)

fun DictionaryDataSource.preview(entry: Entry) =
    EntryPreview(entry, senses(entry.id).firstOrNull()?.definition?.raw)

/** Results together with the query they answer, so "nothing found" never describes an older query. */
data class SearchResults(val query: String, val groups: List<List<EntryPreview>>)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val store: DictionaryStore,
    private val bookmarks: Bookmarks,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    val dictionary: StateFlow<DictionaryState> = store.state

    var query by mutableStateOf(saved.get<String>("query").orEmpty())
        private set

    var hasCrashReport by mutableStateOf(false)
        private set

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    val results: StateFlow<SearchResults?> = snapshotFlow { query.trim() }
        .debounce(80)
        .mapLatest { q ->
            if (q.isEmpty()) return@mapLatest null
            store.query { ds ->
                SearchResults(q, ds.search(q, limit = 30).map { group -> group.entries.map(ds::preview) })
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** A problem with saved words must never stop a lookup, so it is only logged. */
    val savedNotice: StateFlow<String?> = bookmarks.notice
        .catch {
            diagnostics.error("saved words could not be checked", it)
            emit(null)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun clearSavedNotice() {
        viewModelScope.launch { diagnostics.guard("notice could not be cleared") { bookmarks.clearNotice() } }
    }

    fun onQueryChange(value: String) {
        query = value
        saved["query"] = value
    }

    fun retry() = store.start()

    fun refreshCrashReport() {
        hasCrashReport = diagnostics.lastCrash() != null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    onEntry: (StableKey) -> Unit,
    onSaved: () -> Unit,
    onDiagnostics: () -> Unit,
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val dictionary by viewModel.dictionary.collectAsStateWithLifecycle()
    val results by viewModel.results.collectAsStateWithLifecycle()
    val savedNotice by viewModel.savedNotice.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { viewModel.refreshCrashReport() }
    val openSaved = {
        viewModel.clearSavedNotice() // that screen marks the same words
        onSaved()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Wörterbuch") },
                actions = {
                    TextButton(onClick = openSaved) { Text("Saved") }
                    TextButton(onClick = onDiagnostics) { Text("Diagnostics") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (viewModel.hasCrashReport) {
                Notice("The app crashed last time. Tap to see the report.", onDiagnostics)
            }
            savedNotice?.let {
                Notice("$it Tap to see your saved words.", openSaved)
            }
            when (val state = dictionary) {
                is DictionaryState.Preparing -> state.progress?.let { Preparing(it) }
                is DictionaryState.Failed -> Failed(state.message, viewModel::retry)
                is DictionaryState.Ready -> {
                    OutlinedTextField(
                        value = viewModel.query,
                        onValueChange = viewModel::onQueryChange,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        label = { Text("Search a German word") },
                        trailingIcon = {
                            if (viewModel.query.isNotEmpty()) {
                                TextButton(onClick = { viewModel.onQueryChange("") }) { Text("Clear") }
                            }
                        },
                        singleLine = true,
                        // Capitalisation is meaningful (Ehe / ehe), so the keyboard must not add it.
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Search,
                        ),
                    )
                    results?.let {
                        Results(it) { key ->
                            // Otherwise the keyboard outlives this screen and swallows a quick Back.
                            focus.clearFocus()
                            onEntry(key)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Notice(text: String, onClick: () -> Unit) =
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clickable(onClick = onClick)) {
        Text(text, Modifier.padding(16.dp))
    }

@Composable
private fun Preparing(progress: Float) = Column(
    Modifier.fillMaxWidth().padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    Text("Preparing the dictionary: ${(progress * 100).toInt()} %")
    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    Text("This happens once, after installing or updating.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Failed(message: String, onRetry: () -> Unit) = Column(
    Modifier.fillMaxWidth().padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    Text(message)
    Button(onClick = onRetry) { Text("Try again") }
}

@Composable
private fun Results(results: SearchResults, onEntry: (StableKey) -> Unit) {
    if (results.groups.isEmpty()) {
        Text("Nothing found for “${results.query}”.", Modifier.padding(24.dp))
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(results.groups, key = { it.first().entry.headwordNorm }) { group ->
            // One row per spelling; several meanings expand in place. Decision 3.
            var expanded by rememberSaveable { mutableStateOf(false) }
            if (group.size == 1) {
                EntryRow(group.single(), onClick = { onEntry(group.single().entry.key) })
            } else {
                ListItem(
                    headlineContent = { Text(group.first().entry.headword.raw) },
                    supportingContent = { Text("${group.size} entries") },
                    trailingContent = { Text(if (expanded) "Hide" else "Show") },
                    modifier = Modifier.clickable { expanded = !expanded },
                )
                if (expanded) {
                    group.forEach { EntryRow(it, Modifier.padding(start = 24.dp)) { onEntry(it.entry.key) } }
                }
            }
        }
    }
}

/** A whole row is one tap target here, so its German is deliberately not split into words. */
@Composable
fun EntryRow(preview: EntryPreview, modifier: Modifier = Modifier, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(preview.entry.headword.raw) },
    overlineContent = grammarLine(preview.entry).takeIf { it.isNotEmpty() }?.let { { Text(it) } },
    supportingContent = preview.definition?.let {
        { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    },
    modifier = modifier.clickable(onClick = onClick),
)

fun grammarLine(entry: Entry): String {
    val article = when (entry.gender) {
        "maskulinum" -> "der"
        "femininum" -> "die"
        "neutrum" -> "das"
        else -> entry.gender
    }
    return listOfNotNull(article, entry.partOfSpeech, entry.key.source.label).joinToString(" · ")
}

val Source.label: String
    get() = when (this) {
        Source.LANGENSCHEIDT -> "Langenscheidt"
        Source.PONS -> "PONS"
    }
