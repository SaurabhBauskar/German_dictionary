package com.langenscheidt.deen

import android.content.Context
import com.langenscheidt.deen.dictionary.DictionaryDataSource
import com.langenscheidt.deen.dictionary.DictionaryInstaller
import com.langenscheidt.deen.dictionary.DictionaryManifest
import com.langenscheidt.deen.dictionary.InstallResult
import com.langenscheidt.deen.dictionary.NotEnoughSpaceException
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface DictionaryState {
    /** [progress] is null until a copy starts, so ordinary launches show no progress bar. */
    data class Preparing(val progress: Float?) : DictionaryState
    data class Ready(val source: DictionaryDataSource, val install: InstallResult) : DictionaryState
    data class Failed(val message: String) : DictionaryState
}

/**
 * Owns the one open dictionary. Runs in an application-wide scope, so rotating
 * or leaving the app during the first-launch copy does not restart it.
 */
@Singleton
class DictionaryStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val diagnostics: DiagnosticsLog,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _state = MutableStateFlow<DictionaryState>(DictionaryState.Preparing(null))
    val state: StateFlow<DictionaryState> = _state

    /** Starts, or retries after a failure. Call from the main thread. */
    fun start() {
        if (job?.isActive == true || _state.value is DictionaryState.Ready) return
        _state.value = DictionaryState.Preparing(null)
        job = scope.launch { _state.value = open() }
    }

    /** Runs [block] off the main thread once the dictionary is ready. */
    suspend fun <T> query(block: (DictionaryDataSource) -> T): T {
        val ready = state.filterIsInstance<DictionaryState.Ready>().first()
        return withContext(Dispatchers.IO) { block(ready.source) }
    }

    private fun open(): DictionaryState {
        var installer: DictionaryInstaller? = null
        return try {
            val manifest = context.assets.open("dictionary.sha256").bufferedReader()
                .use { DictionaryManifest.parse(it.readText()) }
            installer = DictionaryInstaller(
                // Not backed up: it is large and every APK contains it.
                dir = File(context.noBackupFilesDir, "dictionary"),
                manifest = manifest,
                openAsset = { context.assets.open("dictionary.db") },
            )
            val install = installer.install { _state.value = DictionaryState.Preparing(it) }
            val source = DictionaryDataSource.openReadOnly(install.file.absolutePath)
            val info = source.info() // proves the file answers queries before anyone sees Ready
            diagnostics.log(
                "dictionary ready: build ${info.buildId}, ${info.searchableEntries} entries, " +
                    if (install.extractedNow) "copied in ${install.extractionMillis} ms" else "reused"
            )
            DictionaryState.Ready(source, install)
        } catch (e: NotEnoughSpaceException) {
            diagnostics.log("dictionary not copied: ${e.message}")
            DictionaryState.Failed(
                "Not enough free storage. The dictionary needs ${megabytes(e.neededBytes)}, " +
                    "but only ${megabytes(e.availableBytes)} is free."
            )
        } catch (e: Exception) {
            // The copy may be the problem, so make Retry start from a fresh one.
            installer?.invalidate()
            diagnostics.error("dictionary failed to open", e)
            // The reason goes in the message too: the log cannot be written on a full disk.
            DictionaryState.Failed("The dictionary could not be opened: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

fun megabytes(bytes: Long): String = "${bytes / (1024 * 1024)} MB"
