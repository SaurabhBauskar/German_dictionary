package com.langenscheidt.deen.dictionary

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** What the APK ships. Written next to the asset by the stageDictionaryAsset Gradle task. */
data class DictionaryManifest(val sha256: String, val bytes: Long) {
    companion object {
        /** Format: "<sha256> <bytes>". */
        fun parse(text: String): DictionaryManifest {
            val (sha, bytes) = text.trim().split(' ')
            return DictionaryManifest(sha, bytes.toLong())
        }
    }
}

class NotEnoughSpaceException(val neededBytes: Long, val availableBytes: Long) :
    IOException("not enough space: need $neededBytes bytes, $availableBytes available")

data class InstallResult(
    val file: File,
    /** False when an existing verified copy was reused. */
    val extractedNow: Boolean,
    /** Duration of the extraction that produced [file], whenever it happened. */
    val extractionMillis: Long,
)

/**
 * Copies the dictionary out of the APK once, and proves the copy is complete.
 *
 * SQLite cannot open a compressed asset in place, so the first launch streams
 * it to private storage. The gate is a SHA-256 of the streamed bytes: equal
 * hashes mean the file is byte-identical to the one package_db.sh validated,
 * which subsumes re-running quick_check and row counts on the phone.
 *
 * The marker is written last, so a process killed at any point leaves either
 * no marker or a stale one, and the next launch starts over. It holds the hash
 * rather than meta.build_id because build_id fingerprints entry keys only: a
 * rebuild that corrects definitions keeps the same build_id.
 *
 * Pure JVM, so every failure path is tested on the desktop.
 */
class DictionaryInstaller(
    private val dir: File,
    private val manifest: DictionaryManifest,
    private val openAsset: () -> InputStream,
    // The parent, because usableSpace is 0 for a directory that does not exist yet.
    private val usableSpace: () -> Long = { dir.absoluteFile.parentFile.usableSpace },
) {
    private val target = File(dir, "dictionary.db")
    private val partial = File(dir, "dictionary.db.partial")
    private val marker = File(dir, "dictionary.ok")

    fun install(onProgress: (Float) -> Unit): InstallResult {
        installedMillis()?.let { return InstallResult(target, extractedNow = false, it) }

        // An outdated or unverified copy is useless and reproducible from the
        // APK, so free its space before measuring what is available.
        invalidate()
        val available = usableSpace()
        val needed = manifest.bytes + HEADROOM_BYTES
        if (available < needed) throw NotEnoughSpaceException(needed, available)
        // After the space check: on a full disk even mkdirs fails, with no reason given.
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")

        val start = System.nanoTime()
        try {
            val sha = copy(onProgress)
            if (sha != manifest.sha256) {
                throw IOException("dictionary copy is damaged: expected ${manifest.sha256}, got $sha")
            }
            if (!partial.renameTo(target)) throw IOException("cannot rename $partial")
        } catch (e: Throwable) {
            partial.delete()
            throw e
        }
        val millis = (System.nanoTime() - start) / 1_000_000
        marker.writeText("${manifest.sha256} $millis")
        return InstallResult(target, extractedNow = true, millis)
    }

    /** Discards the installed copy, so the next [install] extracts afresh. */
    fun invalidate() {
        marker.delete()
        target.delete()
        partial.delete()
    }

    /** The recorded extraction time if the installed copy matches the APK, else null. */
    private fun installedMillis(): Long? {
        if (!marker.exists() || target.length() != manifest.bytes) return null
        val parts = marker.readText().split(' ')
        return if (parts.size == 2 && parts[0] == manifest.sha256) parts[1].toLongOrNull() else null
    }

    private fun copy(onProgress: (Float) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openAsset().use { input ->
            FileOutputStream(partial).use { output ->
                val buffer = ByteArray(1 shl 18)
                var copied = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    copied += n
                    onProgress((copied.toFloat() / manifest.bytes).coerceAtMost(1f))
                }
                output.fd.sync()
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** Left free so the extraction does not fill the phone to the last byte. */
        const val HEADROOM_BYTES = 20L * 1024 * 1024
    }
}
