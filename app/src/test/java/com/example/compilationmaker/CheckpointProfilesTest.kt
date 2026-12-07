package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class CheckpointProfilesTest {
    @Test
    fun offersBothThirtySecondProfilesAndOptInTurbo() {
        val profiles = compilationScanProfiles()
        assertEquals(listOf("FAST_REUSE", "FAST", "FAST_TURBO_45","HYPER_15","HYPER_10"),profiles.map { it.scannerProfileId })
        assertEquals(listOf(30_000L,30_000L,45_000L,15_000L,10_000L),profiles.map { it.frameStepMs })
        assertTrue(profiles.all { it.mode == ScanMode.StableCheckpoint })
        assertEquals(com.hughbechainez.numberchangedetector.scanner.ScanProfile.FAST_TURBO_45,canonicalProfileFor(45_000L,"FAST_TURBO_45"))
    }

    @Test
    fun scanIntervalControlsAreVisibleInTheAppLayout() {
        val layout = locateLayout()
        val document = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(layout)

        listOf("scanIntervalLabel", "scanSpeedPicker", "menuButton", "cleanupShortcut", "updateShortcut").forEach { id ->
            val node = (0 until document.getElementsByTagName("*").length)
                .map { document.getElementsByTagName("*").item(it) }
                .first { it.attributes?.getNamedItemNS(ANDROID_NS, "id")?.nodeValue == "@+id/$id" }
            assertFalse(node.attributes?.getNamedItemNS(ANDROID_NS, "visibility")?.nodeValue == "gone")
        }
    }

    private fun locateLayout(): File {
        return listOf(
            File("src/main/res/layout/activity_main.xml"),
            File("app/src/main/res/layout/activity_main.xml")
        ).first(File::isFile)
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
