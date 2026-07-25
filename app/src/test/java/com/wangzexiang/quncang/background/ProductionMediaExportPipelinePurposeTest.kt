package com.wangzexiang.quncang.background

import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobPurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProductionMediaExportPipelinePurposeTest {
    @Test fun unknownPurposeIsRejectedAtTheIoFreeEntryGuard() {
        assertEquals(
            ExportPipelineResult.Failed(FailureCode.INTERNAL),
            rejectUnknownPurposeBeforeIo(JobPurpose.UNKNOWN),
        )
        assertNull(rejectUnknownPurposeBeforeIo(JobPurpose.ARCHIVE))
        assertNull(rejectUnknownPurposeBeforeIo(JobPurpose.QUICK_SAVE))
    }
}
