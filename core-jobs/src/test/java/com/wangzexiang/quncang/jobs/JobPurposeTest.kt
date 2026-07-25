package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.JobTypeConverters
import com.wangzexiang.quncang.jobs.model.JobPurpose
import org.junit.Assert.assertEquals
import org.junit.Test

class JobPurposeTest {
    private val converters = JobTypeConverters()

    @Test fun stableWireCodesRoundTrip() {
        JobPurpose.entries.forEach { purpose ->
            assertEquals(purpose, converters.jobPurpose(converters.jobPurpose(purpose)))
        }
    }

    @Test fun unknownFutureWireCodeFailsClosed() {
        assertEquals(JobPurpose.UNKNOWN, JobPurpose.fromWire("FUTURE_PURPOSE"))
        assertEquals(JobPurpose.UNKNOWN, converters.jobPurpose("FUTURE_PURPOSE"))
    }
}
