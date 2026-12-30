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
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontWeight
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
    bookmarks: BookmarkDao,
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

    /**
     * Set while a dictionary update has left saved words unresolved. ADR-001.
     * A problem with bookmarks must never stop a lookup, so it is only logged.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val bookmarksNotice: StateFlow<String?> = bookmarks.all()
        .mapLatest { all ->
            val changed = store.query { ds -> all.count { ds.entry(it.key) == null } }
            if (changed == 0) null
            else "The dictionary was updated. $changed of ${all.size} saved words need your attention. Tap to see them."
        }
        .catch {
            diagnostics.error("bookmarks could not be checked", it)
            emit(null)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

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
    onBookmarks: () -> Unit,
    onDiagnostics: () -> Unit,
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val dictionary by viewModel.dictionary.collectAsStateWithLifecycle()
    val results by viewModel.results.collectAsStateWithLifecycle()
    val bookmarksNotice by viewModel.bookmarksNotice.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { viewModel.refreshCrashReport() }
    val openBookmarks = {
        focus.clearFocus()
        onBookmarks()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Wörterbuch", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    TextButton(onClick = openBookmarks) { Text("Bookmarks") }
                    TextButton(onClick = onDiagnostics) { Text("Diagnostics") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (viewModel.hasCrashReport) {
                Notice("The app crashed last time. Tap to see the report.", onDiagnostics)
            }
            bookmarksNotice?.let { Notice(it, openBookmarks) }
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
                    headlineContent = { Text(group.first().entry.headword.raw, style = headwordRowStyle()) },
                    supportingContent = { Text("${group.size} entries") },
                    trailingContent = { Text(if (expanded) "Hide" else "Show") },
                    modifier = Modifier.clickable { expanded = !expanded },
                )
                if (expanded) {
                    group.forEach { EntryRow(it, Modifier.padding(start = 24.dp)) { onEntry(it.entry.key) } }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** A whole row is one tap target here, so its German is deliberately not split into words. */
@Composable
fun EntryRow(
    preview: EntryPreview,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) = ListItem(
    headlineContent = { Text(preview.entry.headword.raw, style = headwordRowStyle()) },
    overlineContent = grammarLine(preview.entry).takeIf { it.isNotEmpty() }?.let { { Text(it) } },
    supportingContent = preview.definition?.let {
        { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    },
    trailingContent = trailing,
    modifier = modifier.clickable(onClick = onClick),
)

/** Headwords look the same in a list as on the entry itself. */
@Composable
private fun headwordRowStyle() = MaterialTheme.typography.titleLarge.copy(
    color = MaterialTheme.colorScheme.primary,
    fontWeight = FontWeight.Bold,
)

fun grammarLine(entry: Entry): String =
    listOfNotNull(entry.article, entry.partOfSpeech, entry.key.source.label).joinToString(" · ")

val Entry.article: String?
    get() = when (gender) {
        "maskulinum" -> "der"
        "femininum" -> "die"
        "neutrum" -> "das"
        else -> gender
    }

val Source.label: String
    get() = when (this) {
        Source.LANGENSCHEIDT -> "Langenscheidt"
        Source.PONS -> "PONS"
    }
