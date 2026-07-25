package com.wangzexiang.quncang.background

import com.wangzexiang.quncang.storage.OutputMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveOutputPlanTest {
    @Test fun folderOnlyNeverCreatesZip() {
        assertFalse(ArchiveOutputPlan.forMode(OutputMode.FOLDER_ONLY).createZip)
    }

    @Test fun folderAndZipCreatesZip() {
        assertTrue(ArchiveOutputPlan.forMode(OutputMode.FOLDER_AND_ZIP).createZip)
    }
}
