package com.example.compilationmaker

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedExportReuseTest {
    @get:Rule val sandbox = TemporaryFolder()
    private val dir by lazy { sandbox.newFolder("compilations") }
    private val retained by lazy { File(dir, "first.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) } }
    private val destination by lazy { File(dir, "second.mp4") }
    private val bytes = byteArrayOf(10, 20, 30)
    private var stamp = VerifiedExportReuse.Stamp("external_primary", "db-one", 8, bytes.size.toLong(), 2)
    private var open: () -> java.io.InputStream? = { bytes.inputStream() }

    private suspend fun prepare(uri: String = "content://media/external/video/media/2",
                                settings: String = "medium|20..60", version: Int = 93) =
        VerifiedExportReuse.prepare(dir, VerifiedExportReuse.Source(uri, { stamp }, { open() }), settings, version)

    private fun verified(file: File) = VerifiedCompilationOutput(file, "content://private/" + file.name, file.length(), 40_000L)

    private suspend fun seed() {
        assertTrue(requireNotNull(prepare()).record(verified(retained)))
    }

    @Test fun exactHitCreatesAnIndependentCopyAndOnlyTheLastVerifiedEntryWins(): Unit = runBlocking {
        seed()
        val run = requireNotNull(prepare())
        assertTrue(run.tryCopy(destination))
        assertArrayEquals(retained.readBytes(), destination.readBytes())
        assertTrue(run.record(verified(destination)))
        retained.writeBytes(byteArrayOf(99))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), destination.readBytes())
        val other = File(dir, "third.mp4")
        assertTrue(requireNotNull(prepare()).tryCopy(other))
        assertTrue(requireNotNull(prepare(settings = "low|20..60")).record(verified(other)))
        assertFalse(requireNotNull(prepare()).tryCopy(File(dir, "fourth.mp4")))
    }

    @Test fun staleKeysAndSameLengthSourceEditsMissWithoutCreatingFiles(): Unit = runBlocking {
        seed()
        assertFalse(requireNotNull(prepare(uri = "content://media/external/video/media/3")).tryCopy(destination))
        assertFalse(requireNotNull(prepare(settings = "medium|21..61")).tryCopy(destination))
        assertFalse(requireNotNull(prepare(settings = "low|20..60")).tryCopy(destination))
        assertFalse(requireNotNull(prepare(version = 94)).tryCopy(destination))
        val original = stamp
        stamp = original.copy(generation = 9)
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        stamp = original.copy(version = "db-two")
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        stamp = original.copy(rowId = 3)
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        stamp = original
        bytes[0]++
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        assertFalse(destination.exists())
    }

    @Test fun missingOrTamperedPrivateOutputCannotBeReused(): Unit = runBlocking {
        seed()
        retained.writeBytes(byteArrayOf(4, 3, 2, 1))
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        assertFalse(destination.exists())
        assertTrue(retained.delete())
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
        assertFalse(destination.exists())
    }

    @Test fun changedCopyMustNotReplaceThePreviouslyVerifiedEntry(): Unit = runBlocking {
        seed()
        val run = requireNotNull(prepare())
        assertTrue(run.tryCopy(destination))
        destination.writeBytes(byteArrayOf(4, 3, 2, 1))
        assertFalse(run.record(verified(destination)))
        val next = File(dir, "next.mp4")
        assertTrue(requireNotNull(prepare()).tryCopy(next))
        assertArrayEquals(retained.readBytes(), next.readBytes())
    }

    @Test fun neverReplacesExistingFilesOrUsesAnotherDirectory(): Unit = runBlocking {
        seed()
        val run = requireNotNull(prepare())
        assertFalse(run.tryCopy(retained))
        assertFalse(run.tryCopy(File(dir, "bad.mov")))
        val outside = File(sandbox.root, "other.mp4")
        assertFalse(run.tryCopy(outside))
        assertFalse(outside.exists())
        outside.writeBytes(retained.readBytes())
        assertFalse(run.record(verified(outside)))
        destination.writeText("existing")
        assertFalse(run.tryCopy(destination))
        assertEquals("existing", destination.readText())
    }

    @Test fun changedOrUnavailableSourceDuringCopyDiscardsOnlyTheNewFile(): Unit = runBlocking {
        seed()
        val run = requireNotNull(prepare())
        open = { throw IOException("unreadable") }
        assertFalse(run.tryCopy(destination))
        assertFalse(destination.exists())
        open = { byteArrayOf(10, 20, 31).inputStream() }
        assertFalse(run.tryCopy(destination))
        assertFalse(destination.exists())
        assertFalse(run.record(verified(retained)))
        open = { throw CancellationException("cancelled") }
        val failure = runCatching { run.tryCopy(destination) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(destination.exists())
        assertTrue(retained.exists())
    }

    @Test fun sourceMustHaveStableBoundedMetadataAndExactLength(): Unit = runBlocking {
        val original = stamp
        stamp = original.copy(bytes = 128L * 1024 * 1024 + 1)
        open = { throw AssertionError("oversized sources should not be opened") }
        assertNull(prepare())
        stamp = original.copy(generation = 0)
        assertNull(prepare())
        stamp = original
        open = { byteArrayOf(1, 2).inputStream() }
        assertNull(prepare())
        open = { byteArrayOf(1, 2, 3, 4).inputStream() }
        assertNull(prepare())
        open = { stamp = stamp.copy(generation = 9); bytes.inputStream() }
        assertNull(prepare())
    }

    @Test fun onlyVerifiedStableOutputCanPopulateAnEntry(): Unit = runBlocking {
        val run = requireNotNull(prepare())
        val output = verified(retained)
        assertFalse(run.record(output.copy(durationMs = 0)))
        assertFalse(run.record(output.copy(sizeBytes = 1)))
        assertFalse(run.record(output.copy(uri = "")))
        stamp = stamp.copy(generation = 10)
        assertFalse(run.record(output))
        assertFalse(requireNotNull(prepare()).tryCopy(destination))
    }
}
