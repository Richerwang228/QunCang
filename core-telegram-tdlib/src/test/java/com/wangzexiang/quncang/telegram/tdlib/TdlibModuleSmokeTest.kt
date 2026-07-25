package com.wangzexiang.quncang.telegram.tdlib

import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibModuleSmokeTest {
    @Test
    fun nativeLibraryIsAttachedAfterRuntimeBuildCompletes() {
        assertTrue(TdlibModule.NATIVE_LIBRARY_ATTACHED)
        assertTrue(TdlibModule.createEngine().engineName == "TDLib")
    }
}
