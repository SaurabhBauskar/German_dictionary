package com.langenscheidt.deen

import com.langenscheidt.deen.model.Entry
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** [preview] is null when the installed dictionary does not have the word. */
data class SavedWord(val bookmark: Bookmark, val preview: EntryPreview?) {
    /** Found by spelling only, so it may not be the entry that was saved. */
    val moved get() = preview != null && preview.entry.key != bookmark.key
}

/**
 * Saved words. Entry ids change with every dictionary build, so before anything
 * trusts one, [linked] checks which build they belong to. ADR-001.
 */
@Singleton
class Bookmarks @Inject constructor(
    private val dao: UserDao,
    private val store: DictionaryStore,
    private val diagnostics: DiagnosticsLog,
) {
    private val mutex = Mutex()
    private var checked = false

    /** Newest first. */
    val words: Flow<List<SavedWord>> = linked {
        dao.bookmarks().map { bookmarks ->
            store.query { ds -> bookmarks.map { b -> SavedWord(b, b.entryIdCache?.let(ds::entry)?.let(ds::preview)) } }
        }
    }

    /** Set after a dictionary update that moved or lost saved words, until [clearNotice]. */
    val notice: Flow<String?> = linked { dao.state(DbState.NOTICE) }

    fun isSaved(entry: Entry): Flow<Boolean> = linked { dao.isSaved(entry.id) }

    suspend fun toggle(entry: Entry) {
        link()
        if (dao.isSaved(entry.id).first()) {
            dao.removeEntry(entry.id)
        } else {
            dao.add(
                Bookmark(
                    headword = entry.key.headword,
                    homonymIndex = entry.key.homonymIndex,
                    source = entry.key.source.dbValue,
                    headwordNorm = entry.headwordNorm,
                    entryIdCache = entry.id,
                    createdAt = System.currentTimeMillis(),
                )
            )
        }
    }

    suspend fun remove(bookmark: Bookmark) = dao.remove(bookmark.id)

    suspend fun clearNotice() = dao.clearState(DbState.NOTICE)

    private fun <T> linked(block: () -> Flow<T>): Flow<T> = flow {
        link()
        emitAll(block())
    }

    /** Once per launch: the dictionary does not change while the app runs. */
    private suspend fun link() = mutex.withLock {
        if (checked) return@withLock
        val buildId = store.query { it.info().buildId }
        relink(dao, buildId) { bookmarks ->
            store.query { ds -> bookmarks.associateWith { ds.relink(it.key, it.headwordNorm) } }
        }?.let(diagnostics::log)
        checked = true
    }
}

/**
 * Points every bookmark at the entries of dictionary build [buildId], unless
 * that is already done. Returns a line for the log when it had words to relink.
 */
suspend fun relink(
    dao: UserDao,
    buildId: String,
    find: suspend (List<Bookmark>) -> Map<Bookmark, Entry?>,
): String? {
    if (dao.state(DbState.BUILD_ID).first() == buildId) return null
    val found = find(dao.allBookmarks())
    val missing = found.count { (_, entry) -> entry == null }
    val moved = found.count { (bookmark, entry) -> entry != null && entry.key != bookmark.key }
    val summary = "Dictionary updated: ${found.size - missing} of ${found.size} saved words found again" +
        (if (moved > 0) ", $moved by spelling only" else "") +
        (if (missing > 0) ", $missing missing" else "") + "."
    dao.applyLinks(
        buildId = buildId,
        links = found.entries.associate { (bookmark, entry) -> bookmark.id to entry?.id },
        notice = summary.takeIf { moved + missing > 0 },
    )
    return summary.takeIf { found.isNotEmpty() }
}
