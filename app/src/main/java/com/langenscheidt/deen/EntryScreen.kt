package com.langenscheidt.deen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.EntryExtras
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.Phrase
import com.langenscheidt.deen.model.PhraseGroup
import com.langenscheidt.deen.model.Sense
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface EntryState {
    data object Loading : EntryState
    data object NotFound : EntryState
    data class Loaded(val entry: Entry, val senses: List<Sense>, val extras: EntryExtras) : EntryState
}

/** What tapping a word led to. A single match navigates directly instead. */
sealed interface WordTap {
    data class Choose(val word: String, val candidates: List<EntryPreview>) : WordTap
    data class Message(val text: String) : WordTap
}

@HiltViewModel
class EntryViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val store: DictionaryStore,
    private val bookmarks: Bookmarks,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    private val key = StableKey(
        headword = checkNotNull(saved["headword"]),
        homonymIndex = checkNotNull(saved["homonymIndex"]),
        source = Source.of(checkNotNull(saved["source"])),
    )

    private val _state = MutableStateFlow<EntryState>(EntryState.Loading)
    val state: StateFlow<EntryState> = _state

    /** Null until known, so the button never shows the wrong state first. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val isSaved: StateFlow<Boolean?> = _state.filterIsInstance<EntryState.Loaded>()
        .flatMapLatest { bookmarks.isSaved(it.entry) }
        .map<Boolean, Boolean?> { it }
        .catch { diagnostics.error("saved words could not be read", it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    var wordTap by mutableStateOf<WordTap?>(null)
        private set

    init {
        viewModelScope.launch {
            _state.value = store.query { ds ->
                ds.entry(key)?.let { EntryState.Loaded(it, ds.senses(it.id), ds.extras(it.id)) } ?: EntryState.NotFound
            }
        }
    }

    fun toggleSaved() {
        val entry = (_state.value as? EntryState.Loaded)?.entry ?: return
        viewModelScope.launch {
            val done = diagnostics.guard("saved words could not be changed") { bookmarks.toggle(entry) }
            if (!done) wordTap = WordTap.Message("That did not work. Diagnostics has the details.")
        }
    }

    /** Rule 2: one match opens, several are offered best first, never guessed. */
    fun onWord(word: String, open: (StableKey) -> Unit) {
        viewModelScope.launch {
            val candidates = store.query { ds -> ds.resolve(word).map(ds::preview) }
            when {
                candidates.isEmpty() -> wordTap = WordTap.Message("“$word” is not in the dictionary")
                candidates.size > 1 -> wordTap = WordTap.Choose(word, candidates)
                candidates.single().entry.key == key -> wordTap = WordTap.Message("You are already reading “$word”")
                else -> open(candidates.single().entry.key)
            }
        }
    }

    fun clearWordTap() {
        wordTap = null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntryScreen(
    onEntry: (StableKey) -> Unit,
    onBack: () -> Unit,
    viewModel: EntryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val isSaved by viewModel.isSaved.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val onWord = { word: String -> viewModel.onWord(word, onEntry) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                actions = {
                    isSaved?.let { saved ->
                        TextButton(onClick = viewModel::toggleSaved) { Text(if (saved) "Remove from saved" else "Save") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        when (val s = state) {
            EntryState.Loading -> Unit
            EntryState.NotFound -> Text(
                "This entry is not in the installed dictionary.",
                Modifier.padding(padding).padding(24.dp),
            )
            is EntryState.Loaded -> EntryContent(s, onWord, padding)
        }
    }

    when (val tap = viewModel.wordTap) {
        null -> Unit
        is WordTap.Message -> LaunchedEffect(tap) {
            snackbar.showSnackbar(tap.text)
            viewModel.clearWordTap()
        }
        is WordTap.Choose -> ModalBottomSheet(onDismissRequest = viewModel::clearWordTap) {
            LazyColumn {
                item {
                    Text(
                        "“${tap.word}” can be:",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(tap.candidates, key = { it.entry.id }) { candidate ->
                    EntryRow(candidate) {
                        viewModel.clearWordTap()
                        onEntry(candidate.entry.key)
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryContent(state: EntryState.Loaded, onWord: (String) -> Unit, padding: PaddingValues) {
    val extras = state.extras
    var allIdioms by rememberSaveable { mutableStateOf(false) }
    var allPatterns by rememberSaveable { mutableStateOf(false) }
    var allPhrases by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            GermanWordText(
                state.entry.headword,
                onWord,
                style = MaterialTheme.typography.headlineLarge.copy(
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Bold,
                    fontSize = 32.sp,
                    color = MaterialTheme.colorScheme.primary,
                ),
            )
            Text(grammarLine(state.entry), style = MaterialTheme.typography.labelLarge)
        }
        if (extras.synonyms.isNotEmpty()) item { WordList("Synonyms", extras.synonyms, onWord) }
        if (extras.antonyms.isNotEmpty()) item { WordList("Opposites", extras.antonyms, onWord) }
        if (state.senses.isEmpty() && extras.isEmpty) {
            item { Text("The dictionary has no details for this entry.") }
        }
        // PONS numbering restarts at 1, so each source gets its own heading. Decision 1.
        state.senses.groupBy { it.source }.forEach { (source, senses) ->
            item { Text(source.label, style = MaterialTheme.typography.titleSmall) }
            items(senses) { SenseBlock(it, onWord) }
        }
        phraseSection("Idioms · Duden", extras.idioms, allIdioms, { allIdioms = true }, onWord)
        phraseSection("Sentence patterns · PONS", extras.patterns, allPatterns, { allPatterns = true }, onWord)
        groupedPhraseSection("Phrases · Duden", extras.collocations, allPhrases, { allPhrases = true }, onWord)
    }
}

@Composable
private fun WordList(title: String, words: List<GermanText>, onWord: (String) -> Unit) = Column {
    Text(title, style = MaterialTheme.typography.titleSmall)
    GermanWordText(GermanText(words.joinToString(", ") { it.raw }), onWord, style = MaterialTheme.typography.bodyLarge)
}

/** Starts short, because a common word such as "gut" has over 160 phrases. Hidden when empty. */
private fun LazyListScope.phraseSection(
    title: String,
    phrases: List<Phrase>,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onWord: (String) -> Unit,
) {
    if (phrases.isEmpty()) return
    item { Text(title, style = MaterialTheme.typography.titleSmall) }
    items(if (showAll) phrases else phrases.take(PHRASES_SHOWN)) { phrase ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            GermanWordText(phrase.text, onWord, style = MaterialTheme.typography.bodyLarge)
            phrase.meaning?.let {
                GermanWordText(
                    it,
                    onWord,
                    Modifier.padding(start = 20.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                )
            }
        }
    }
    if (!showAll && phrases.size > PHRASES_SHOWN) {
        item { TextButton(onClick = onShowAll) { Text("Show all ${phrases.size}") } }
    }
}

/** Like [phraseSection], with each group under the meaning its phrases illustrate. */
private fun LazyListScope.groupedPhraseSection(
    title: String,
    groups: List<PhraseGroup>,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onWord: (String) -> Unit,
) {
    if (groups.isEmpty()) return
    item { Text(title, style = MaterialTheme.typography.titleSmall) }
    val total = groups.sumOf { it.phrases.size }
    var left = if (showAll) total else PHRASES_SHOWN
    for (group in groups) {
        if (left == 0) break
        val shown = group.phrases.take(left)
        left -= shown.size
        group.meaning?.let { meaning ->
            item {
                GermanWordText(
                    meaning,
                    onWord,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }
        items(shown) { phrase ->
            GermanWordText(
                phrase,
                onWord,
                Modifier.padding(start = if (group.meaning == null) 0.dp else 20.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
    if (total > PHRASES_SHOWN && !showAll) {
        item { TextButton(onClick = onShowAll) { Text("Show all $total") } }
    }
}

private const val PHRASES_SHOWN = 5

@Composable
private fun SenseBlock(sense: Sense, onWord: (String) -> Unit) = Column(
    verticalArrangement = Arrangement.spacedBy(4.dp),
) {
    val body = MaterialTheme.typography.bodyLarge
    val small = MaterialTheme.typography.bodyMedium
    sense.usageLabel?.let {
        GermanWordText(GermanText(it), onWord, style = small.copy(fontStyle = FontStyle.Italic))
    }
    GermanWordText(GermanText("${sense.number}. ${sense.definition.raw}"), onWord, style = body)
    // The parsers join examples with " | ".
    sense.examples?.raw?.split(" | ")?.forEach { example ->
        GermanWordText(
            GermanText(example),
            onWord,
            Modifier.padding(start = 20.dp),
            style = small.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
        )
    }
}
