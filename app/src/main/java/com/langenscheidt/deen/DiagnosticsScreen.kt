package com.langenscheidt.deen

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DiagnosticsReport(val facts: String, val crash: String?, val log: String) {
    fun asText() = "$facts\n\nLAST CRASH\n${crash ?: "none"}\n\nLOG\n$log"
}

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DictionaryStore,
    private val diagnostics: DiagnosticsLog,
) : ViewModel() {
    private val _report = MutableStateFlow<DiagnosticsReport?>(null)
    val report: StateFlow<DiagnosticsReport?> = _report

    init {
        // Rebuilt on every state change, so it is useful while the dictionary is failing too.
        viewModelScope.launch { store.state.collect { load() } }
    }

    fun clearCrash() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { diagnostics.clearCrash() }
            load()
        }
    }

    fun copy(report: DiagnosticsReport) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Diagnostics", report.asText()))
    }

    private suspend fun load() {
        _report.value = withContext(Dispatchers.IO) {
            DiagnosticsReport(facts(), diagnostics.lastCrash(), diagnostics.recentLog())
        }
    }

    private fun facts(): String = buildList {
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        add("App: ${app.versionName} (${context.packageName})")
        add("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        add("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        add("Free storage: ${megabytes(context.filesDir.usableSpace)}")
        when (val state = store.state.value) {
            is DictionaryState.Preparing -> add("Dictionary: preparing")
            is DictionaryState.Failed -> add("Dictionary: FAILED - ${state.message}")
            is DictionaryState.Ready -> {
                val info = state.source.info()
                add("Dictionary build: ${info.buildId}")
                add("Entries: ${info.totalEntries}")
                add("Searchable entries: ${info.searchableEntries}")
                add("SQLite: ${info.sqliteVersion}, FTS5 ${if (info.hasFts5) "yes" else "NO"}")
                add("Copy took: ${state.install.extractionMillis} ms")
                add("This launch: ${if (state.install.extractedNow) "copied" else "reused the existing copy"}")
            }
        }
        addAll(recentExits())
    }.joinToString("\n")

    /** Android's own record. It catches native crashes and freezes, which no Kotlin handler can see. */
    private fun recentExits(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 5)
            .map { "Exit ${Instant.ofEpochMilli(it.timestamp)}: ${exitReason(it.reason)}" }
    }

    private fun exitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by user"
        else -> "other ($reason)"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit, viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val report by viewModel.report.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostics") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        val r = report ?: return@Scaffold
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { viewModel.copy(r) }) { Text("Copy report") }
                if (r.crash != null) {
                    OutlinedButton(onClick = viewModel::clearCrash) { Text("Clear crash") }
                }
            }
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(r.facts)
                    Text("Last crash", style = MaterialTheme.typography.titleMedium)
                    Mono(r.crash ?: "None recorded")
                    Text("Log", style = MaterialTheme.typography.titleMedium)
                    Mono(r.log)
                }
            }
        }
    }
}

@Composable
private fun Mono(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
