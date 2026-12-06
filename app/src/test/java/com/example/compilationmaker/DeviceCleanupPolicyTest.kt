package com.example.compilationmaker

import org.junit.Assert.*
import org.junit.Test

class DeviceCleanupPolicyTest {
    @Test fun folderBoundariesExcludeUnrelatedPaths() {
        assertTrue(isCleanupFolder("Movies/CompilationMaker/","Movies/CompilationMaker"))
        assertTrue(isCleanupFolder("Download/Subfolder/","Download"))
        assertFalse(isCleanupFolder("Movies/CompilationMakerBackup/","Movies/CompilationMaker"))
        assertFalse(isCleanupFolder("Pictures/Download/","Download"))
        assertFalse(isCleanupFolder("DownloadsOther/","Downloads"))
    }
}
