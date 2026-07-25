package com.wangzexiang.quncang.ui.archive

import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveSeriesCompatibilityTest {
    @Test fun changingEitherBaselineDateCreatesANewSeriesBoundary() {
        val series = ArchiveSeriesEntity(
            seriesId = "series",
            accountLocalId = "account",
            chatId = 1,
            includedTypeFlags = 1,
            baselineRangeStartEpochSeconds = 10,
            baselineRangeEndEpochSeconds = 20,
            encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )

        assertTrue(series.matchesBaselineRange(10, 20))
        assertFalse(series.matchesBaselineRange(11, 20))
        assertFalse(series.matchesBaselineRange(10, 21))
        assertFalse(series.matchesBaselineRange(null, 20))
    }
}
