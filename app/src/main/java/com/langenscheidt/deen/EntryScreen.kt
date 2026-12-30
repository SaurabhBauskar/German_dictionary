package com.langenscheidt.deen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.langenscheidt.deen.dictionary.DictionaryDataSource
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.EntryExtras
import com.langenscheidt.deen.model.EntryGrammar
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.Phrase
import com.langenscheidt.deen.model.PhraseGroup
import com.langenscheidt.deen.model.Sense
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface EntryState {
    data object Loading : EntryState
    data object NotFound : EntryState
    /** The opened entry first, then the others with exactly its spelling: schwärmen¹, schwärmen². */
    data class Loaded(val pages: List<EntryPage>) : EntryState
}

data class EntryPage(val entry: Entry, val grammar: EntryGrammar, val senses: List<Sense>, val extras: EntryExtras)

private fun DictionaryDataSource.page(entry: Entry) = EntryPage(entry, grammar(entry), senses(entry.id), extras(entry.id))

/** What tapping a word led to. A single match navigates directly instead. */
sealed interface WordTap {
    data class Choose(val word: String, val candidates: List<EntryPreview>) : WordTap
    data class Message(val text: String) : WordTap
}

@HiltViewModel
class EntryViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val store: DictionaryStore,
    private val bookmarks: BookmarkDao,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    private val key = StableKey(
        headword = checkNotNull(saved["headword"]),
        homonymIndex = checkNotNull(saved["homonymIndex"]),
        source = Source.of(checkNotNull(saved["source"])),
    )

    private val _state = MutableStateFlow<EntryState>(EntryState.Loading)
    val state: StateFlow<EntryState> = _state

    /** Null until known, so the button never shows the wrong state first. Stays null if it cannot be read. */
    val isSaved: StateFlow<Boolean?> = bookmarks.isSaved(key.headword, key.homonymIndex, key.source.dbValue)
        .map<Boolean, Boolean?> { it }
        .catch { diagnostics.error("bookmarks could not be read", it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    var wordTap by mutableStateOf<WordTap?>(null)
        private set

    init {
        viewModelScope.launch {
            _state.value = store.query { ds ->
                val opened = ds.entry(key) ?: return@query EntryState.NotFound
                val others = ds.entriesSpelled(opened.headwordNorm)
                    .filter { it.id != opened.id && it.key.headword == key.headword }
                EntryState.Loaded((listOf(opened) + others).map(ds::page))
            }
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

    fun setSaved(entry: Entry, saved: Boolean) {
        viewModelScope.launch {
            diagnostics.savingUserData {
                if (saved) bookmarks.add(Bookmark.of(entry))
                else bookmarks.remove(key.headword, key.homonymIndex, key.source.dbValue)
            }?.let { wordTap = WordTap.Message(it) }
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
                    val entry = (state as? EntryState.Loaded)?.pages?.first()?.entry
                    val saved = isSaved
                    if (entry != null && saved != null) {
                        TextButton(onClick = { viewModel.setSaved(entry, !saved) }) { Text(if (saved) "★ Saved" else "☆ Save") }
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

/**
 * Laid out like the Langenscheidt app: a banner per dictionary, the headword
 * with its grammar, numbered meanings that run on into their examples, and the
 * idioms at the end.
 */
@Composable
internal fun EntryContent(state: EntryState.Loaded, onWord: (String) -> Unit, padding: PaddingValues) {
    var expanded by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val expand = { section: String -> expanded = expanded + section }
    val pages = state.pages
    LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        var lastBanner: String? = null
        fun banner(title: String) {
            if (title != lastBanner) item { Banner(title) }
            lastBanner = title
        }

        for (page in pages) {
            banner(page.entry.key.source.bookTitle)
            item { Header(page, onWord) }
            if (page.senses.isEmpty() && page.extras.isEmpty) {
                item { Text("The dictionary has no details for this entry.") }
            }
            // PONS numbering restarts at 1, so each source gets its own banner. Decision 1.
            page.senses.groupBy { it.source }.forEach { (source, senses) ->
                banner(source.bookTitle)
                items(senses) { Line(senseLine(it), onWord) }
            }
            if (page.extras.patterns.isNotEmpty()) banner(Source.PONS.bookTitle)
            phraseSection("Sentence patterns", page.extras.patterns, "patterns ${page.entry.id}", expanded, expand, onWord)
        }

        // Duden does not tell homonyms apart, so the same phrases hang on each. Shown once.
        val idioms = pages.flatMap { it.extras.idioms }.distinct()
        val phrases = pages.flatMap { it.extras.collocations }.groupBy({ it.meaning }, { it.phrases })
            .map { (meaning, lists) -> PhraseGroup(meaning, lists.flatten().distinct()) }
        if (idioms.isNotEmpty() || phrases.isNotEmpty()) banner("Duden · Stilwörterbuch")
        phraseSection("Idioms", idioms, "idioms", expanded, expand, onWord)
        groupedPhraseSection("Phrases", phrases, "phrases", expanded, expand, onWord)
    }
}

private val Source.bookTitle get() = "$label · Deutsch als Fremdsprache"

@Composable
private fun Banner(title: String) = Text(
    title,
    Modifier
        .fillMaxWidth()
        .padding(top = 8.dp)
        .background(MaterialTheme.colorScheme.secondaryContainer)
        .padding(horizontal = 8.dp, vertical = 6.dp)
        .semantics { heading() },
    color = MaterialTheme.colorScheme.onSecondaryContainer,
    style = MaterialTheme.typography.titleSmall,
    textAlign = TextAlign.Center,
)

@Composable
private fun Header(page: EntryPage, onWord: (String) -> Unit) = Column(
    Modifier.padding(top = 8.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
) {
    val entry = page.entry
    val open by rememberUpdatedState(onWord)
    val headword = remember(page) {
        AnnotatedString.Builder(
            // The dots would split the word, so with them the whole of it is one tap target.
            page.grammar.syllables?.let { tappableAs(it, entry.headword.raw) { word -> open(word) } }
                ?: tappableWords(entry.headword) { open(it) },
        ).apply {
            // Only numbers the book printed. Others are artefacts of parsing.
            if (entry.isTrueHomonym == true) {
                withStyle(SpanStyle(fontSize = 18.sp, baselineShift = BaselineShift(0.4f))) {
                    append(entry.key.homonymIndex.toString())
                }
            }
        }.toAnnotatedString()
    }
    Text(
        headword,
        Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineLarge.copy(
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        ),
    )
    headerLine(entry, page.grammar).takeIf { it.isNotEmpty() }?.let {
        GermanWordText(GermanText(it), onWord, style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic))
    }
    WordList("Synonyms", "≈", page.extras.synonyms, onWord)
    WordList("Opposites", "↔", page.extras.antonyms, onWord)
}

@Composable
private fun WordList(title: String, sign: String, words: List<GermanText>, onWord: (String) -> Unit) {
    if (words.isEmpty()) return
    Column(Modifier.padding(top = 4.dp)) {
        SectionTitle(title)
        GermanWordText(GermanText("$sign " + words.joinToString(", ") { it.raw }), onWord, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SectionTitle(title: String) = Text(
    title,
    Modifier.semantics { heading() },
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.labelLarge,
)

/** Starts short, because a common word such as "gut" has over 160 phrases. Hidden when empty. */
private fun LazyListScope.phraseSection(
    title: String,
    phrases: List<Phrase>,
    section: String,
    expanded: List<String>,
    onExpand: (String) -> Unit,
    onWord: (String) -> Unit,
) {
    if (phrases.isEmpty()) return
    item { SectionTitle(title) }
    val showAll = section in expanded
    items(if (showAll) phrases else phrases.take(PHRASES_SHOWN)) { Line(phraseLine(it), onWord) }
    if (!showAll && phrases.size > PHRASES_SHOWN) {
        item { TextButton(onClick = { onExpand(section) }) { Text("Show all ${phrases.size}") } }
    }
}

/** Like [phraseSection], with each group beside the meaning its phrases illustrate. */
private fun LazyListScope.groupedPhraseSection(
    title: String,
    groups: List<PhraseGroup>,
    section: String,
    expanded: List<String>,
    onExpand: (String) -> Unit,
    onWord: (String) -> Unit,
) {
    if (groups.isEmpty()) return
    item { SectionTitle(title) }
    val showAll = section in expanded
    val total = groups.sumOf { it.phrases.size }
    var left = if (showAll) total else PHRASES_SHOWN
    for (group in groups) {
        if (left == 0) break
        val shown = group.phrases.take(left)
        left -= shown.size
        item { Line(phraseGroupLine(group.copy(phrases = shown)), onWord) }
    }
    if (total > PHRASES_SHOWN && !showAll) {
        item { TextButton(onClick = { onExpand(section) }) { Text("Show all $total") } }
    }
}

private const val PHRASES_SHOWN = 5

@Composable
private fun Line(line: EntryLine, onWord: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    GermanWordText(line, onWord, style = MaterialTheme.typography.bodyLarge) { role ->
        when (role) {
            Role.Number -> SpanStyle(color = colors.tertiary, fontWeight = FontWeight.Bold)
            Role.Label, Role.Example -> SpanStyle(fontStyle = FontStyle.Italic)
            Role.Pattern -> SpanStyle(color = colors.secondary, fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
            Role.Compound -> SpanStyle(fontWeight = FontWeight.Bold)
        }
    }
}
