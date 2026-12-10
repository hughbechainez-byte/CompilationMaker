package com.example.compilationmaker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CompilationLifecycleSourceTest {
    private val sourceRoot = listOf(
        File("src/main/java/com/example/compilationmaker"),
        File("app/src/main/java/com/example/compilationmaker")
    ).first(File::isDirectory)

    @Test
    fun activityLifecycleNeverCancelsOrDeletesActiveWorkerOutputAndReplaceIsStaleOnly() {
        val source = sourceRoot.resolve("MainActivity.kt").readText()
        val onDestroy = source.substringAfter("override fun onDestroy()").substringBefore("private fun setUpUi")

        val stopAction = source.substringAfter("private fun confirmStopCompilation()")
            .substringBefore("private fun setUiBusy(")
        val outsideStop = source.replace(stopAction, "")
        assertFalse(outsideStop.contains("cancelWorkById"))
        assertFalse(outsideStop.contains("cancelUniqueWork"))
        assertFalse(onDestroy.contains("confirmStopCompilation"))
        assertTrue(stopAction.contains(".setPositiveButton(\"Stop\")"))
        assertTrue(stopAction.contains("activeBatch?.id == batch.id"))
        assertTrue(stopAction.contains("compilationWorkId == workId"))
        assertTrue(stopAction.contains("workManager.cancelUniqueWork(batch.workName)"))
        assertTrue(stopAction.contains("workManager.cancelWorkById(workId)"))
        assertFalse(onDestroy.contains("delete()"))
        assertTrue(source.contains("ExistingWorkPolicy.KEEP"))
        assertTrue(source.contains("replaceStaleWork"))
        assertTrue(source.contains("if (replaceStaleWork) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP"))
    }

    @Test
    fun scanAreaChangesOnlyAfterConfirmingTheMenuEditor() {
        val ui = sourceRoot.resolve("MainActivity.kt").readText()
        val editor = sourceRoot.resolve("ScanAreaEditor.kt").readText()
        assertTrue(ui.contains("areaStore.save(chosen)"))
        assertFalse(ui.contains("restoreRoiState("))
        assertTrue(editor.contains("onSave(editor.area)"))
        assertTrue(editor.contains("version != generation || !dialog.isShowing"))
    }

    @Test
    fun unrelatedStatusChannelsCannotCallLegacyCompilationProgress() {
        val source = sourceRoot.resolve("MainActivity.kt").readText()

        assertFalse(source.contains("emitProgress("))
        assertTrue(source.contains("emitRoiStatus("))
        assertTrue(source.contains("emitUpdateStatus("))
        assertTrue(source.contains("emitLogStatus("))
        assertTrue(source.contains("emitTransientStatus("))
    }

    @Test
    fun postScanStagesAndTerminalReturnsRemainExplicitlyLogged() {
        val worker = sourceRoot.resolve("CompilationWorker.kt").readText()
        val engine = sourceRoot.resolve("CompilationModels.kt").readText()
        assertTrue(worker.contains("[clip plan] candidates="))
        assertTrue(worker.contains("[verify] output="))
        assertTrue(engine.contains("[export] exporter=media3-transformer"))
        assertTrue(worker.contains("[worker] returning success"))
        assertTrue(worker.contains("[worker] returning failure"))
        assertTrue(worker.contains("[worker] returning cancelled"))
    }
}
