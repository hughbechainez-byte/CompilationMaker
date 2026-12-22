package com.example.compilationmaker

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntermediateCompilationVerificationTest {
    @Test fun privateClipPassesStructuralCheckButCannotBecomeSharedFinalOutput() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val folder = File(ctx.cacheDir, "hybrid-clips/verify-${UUID.randomUUID()}")
        check(folder.mkdirs())
        val clip = File(folder, "clip.mp4")
        try {
            val descriptor = instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/CompilationQA/Batch_Empty.mp4"
            )
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                clip.outputStream().use { input.copyTo(it) }
            }
            assertTrue("The standard Batch_Empty fixture must be staged", bytes > 0L)
            VideoCompilationEngine(ctx).use { engine ->
                val verified = engine.verifyIntermediateCompilation(clip)
                assertEquals(clip, verified.file)
                assertEquals(bytes, verified.sizeBytes)
                assertEquals(65_000L, verified.durationMs)
                val corrupt = File(folder, "corrupt.mp4")
                try {
                    corrupt.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                    assertTrue("A nonempty corrupt clip must not pass private verification",
                        runCatching { engine.verifyIntermediateCompilation(corrupt) }.isFailure)
                } finally {
                    corrupt.delete()
                }
                val failure = runCatching { engine.verifyCompilationOutput(clip) }.exceptionOrNull()
                assertTrue("Private clip unexpectedly accepted as shareable final output: $failure",
                    failure is IllegalArgumentException && failure.message.orEmpty().contains("configured root"))

                // Exercise the worker's final verification with a real, shareable H.264 output.
                val outputs = File(ctx.filesDir, "compilations").apply { mkdirs() }
                val finalFile = File(outputs, "verify-${UUID.randomUUID()}.mp4")
                try {
                    clip.copyTo(finalFile)
                    val capture = OutputMetadataCapture(bytes)
                    val finalOutput = engine.verifyCompilationOutput(finalFile, capture)
                    val metadata = requireNotNull(capture.metadata)
                    assertEquals(bytes, finalOutput.sizeBytes)
                    assertEquals(verified.durationMs, finalOutput.durationMs)
                    assertEquals(bytes, metadata.getLong("bytes"))
                    assertEquals(finalOutput.durationMs, metadata.getLong("durationMs"))
                    assertTrue(metadata.getDouble("averageContainerBitrateBps") > 0)
                    val tracks = metadata.getJSONArray("tracks")
                    assertTrue((0 until tracks.length()).any { tracks.getJSONObject(it).getString("mime") == "video/avc" })
                    assertTrue(!metadata.toString().contains(finalFile.name))
                } finally {
                    finalFile.delete()
                }
            }
        } finally {
            clip.delete()
            folder.delete()
        }
        Unit
    }
}
