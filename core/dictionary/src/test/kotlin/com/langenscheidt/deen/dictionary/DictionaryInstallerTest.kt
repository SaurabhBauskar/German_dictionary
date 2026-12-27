package com.langenscheidt.deen.dictionary

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictionaryInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val v1 = ByteArray(1_000_000) { (it * 31).toByte() }
    private val v2 = v1.copyOf().also { it[500_000]++ } // same size, one byte differs
    private var opens = 0

    private fun manifestOf(bytes: ByteArray) = DictionaryManifest(
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        bytes.size.toLong(),
    )

    private fun installer(
        shipped: ByteArray,
        space: Long = Long.MAX_VALUE,
        stream: () -> InputStream = { ByteArrayInputStream(shipped) },
    ) = DictionaryInstaller(File(tmp.root, "d"), manifestOf(shipped), { opens++; stream() }, { space })

    private fun files() = File(tmp.root, "d").list().orEmpty().toSet()

    @Test
    fun firstRunExtractsAndSecondRunReuses() {
        val progress = mutableListOf<Float>()
        val first = installer(v1).install(progress::add)
        assertTrue(first.extractedNow)
        assertArrayEquals(v1, first.file.readBytes())
        assertEquals(1f, progress.last())
        assertEquals(progress.sorted(), progress)

        val second = installer(v1).install {}
        assertFalse(second.extractedNow)
        assertEquals(first.extractionMillis, second.extractionMillis)
        assertEquals(1, opens)
    }

    @Test
    fun aNewDictionaryOfTheSameSizeReplacesTheOldOne() {
        installer(v1).install {}
        val result = installer(v2).install {}
        assertTrue(result.extractedNow)
        assertArrayEquals(v2, result.file.readBytes())
    }

    @Test
    fun aTruncatedAssetIsRejectedAndLeavesNothingBehind() {
        val cut = installer(v1) { ByteArrayInputStream(v1, 0, 400_000) }
        assertThrows(IOException::class.java) { cut.install {} }
        assertEquals(emptySet<String>(), files())
        assertTrue(installer(v1).install {}.extractedNow)
    }

    @Test
    fun aProcessKilledMidCopyStartsOver() {
        val dir = File(tmp.root, "d").apply { mkdirs() }
        File(dir, "dictionary.db.partial").writeBytes(v1.copyOf(300_000))
        val result = installer(v1).install {}
        assertArrayEquals(v1, result.file.readBytes())
        assertEquals(setOf("dictionary.db", "dictionary.ok"), files())
    }

    @Test
    fun aShortenedInstalledFileIsReplaced() {
        installer(v1).install {}
        File(tmp.root, "d/dictionary.db").writeBytes(v1.copyOf(10))
        assertArrayEquals(v1, installer(v1).install {}.file.readBytes())
    }

    @Test
    fun theDefaultSpaceCheckWorksBeforeTheDirectoryExists() {
        val dir = File(tmp.root, "new")
        assertTrue(DictionaryInstaller(dir, manifestOf(v1), { ByteArrayInputStream(v1) }).install {}.extractedNow)
    }

    @Test
    fun lowStorageFailsBeforeCopyingAnything() {
        val e = assertThrows(NotEnoughSpaceException::class.java) { installer(v1, space = 5_000_000).install {} }
        assertEquals(5_000_000, e.availableBytes)
        assertEquals(0, opens)
        // A full disk cannot even create the directory, so that must not be attempted first.
        assertFalse(File(tmp.root, "d").exists())
    }
}
