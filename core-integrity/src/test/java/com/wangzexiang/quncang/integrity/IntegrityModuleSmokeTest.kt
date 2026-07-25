package com.wangzexiang.quncang.integrity

import org.junit.Assert.assertEquals
import org.junit.Test

class IntegrityModuleSmokeTest {
    @Test
    fun archiveHashAlgorithmIsSha256() {
        assertEquals("SHA-256", IntegrityModule.HASH_ALGORITHM)
    }
}

