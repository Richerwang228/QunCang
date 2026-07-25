package com.wangzexiang.quncang.jobs.model

object JobTransitionPolicy {
    val activeStates: Set<JobState> = setOf(
        JobState.SCANNING,
        JobState.PROBING,
        JobState.DOWNLOADING,
        JobState.VERIFYING,
        JobState.WRITING_OUTPUT,
        JobState.ZIPPING,
        JobState.VERIFYING_ZIP,
    )

    val pausedStates: Set<JobState> = setOf(
        JobState.PAUSED_USER,
        JobState.PAUSED_AUTH,
        JobState.PAUSED_PERMISSION,
        JobState.PAUSED_RESOURCE,
        JobState.INTERRUPTED,
    )

    private val pausableStates: Set<JobState> = activeStates + JobState.READY

    val terminalStates: Set<JobState> = setOf(
        JobState.COMPLETED,
        JobState.PARTIAL,
        JobState.FAILED,
        JobState.CANCELLED,
    )

    private val forward = mapOf(
        JobState.CREATED to setOf(JobState.SCANNING),
        JobState.SCANNING to setOf(JobState.PROBING),
        JobState.PROBING to setOf(JobState.READY),
        JobState.READY to setOf(JobState.DOWNLOADING),
        JobState.DOWNLOADING to setOf(JobState.VERIFYING),
        JobState.VERIFYING to setOf(JobState.WRITING_OUTPUT),
        JobState.WRITING_OUTPUT to setOf(JobState.ZIPPING),
        JobState.ZIPPING to setOf(JobState.VERIFYING_ZIP),
        JobState.VERIFYING_ZIP to setOf(
            JobState.COMPLETED,
            JobState.PARTIAL,
            JobState.FAILED,
        ),
    )

    fun canTransition(from: JobState, to: JobState, resumeFrom: JobState? = null): Boolean {
        if (from in terminalStates || from == to) return false
        if (to == JobState.CANCELLED) return true
        if (to in pausedStates) return from in pausableStates
        if (from in pausedStates) return resumeFrom == to && to in pausableStates
        if (to == JobState.FAILED) return from in activeStates
        return to in forward.orEmpty(from)
    }

    /** Purpose-aware forward path; quick saves publish directly and never enter ZIP phases. */
    fun canTransition(
        purpose: JobPurpose,
        from: JobState,
        to: JobState,
        resumeFrom: JobState? = null,
    ): Boolean = when (purpose) {
        JobPurpose.ARCHIVE -> canTransition(from, to, resumeFrom)
        JobPurpose.QUICK_SAVE -> when {
            from == JobState.WRITING_OUTPUT && to == JobState.ZIPPING -> false
            from == JobState.WRITING_OUTPUT &&
                to in setOf(JobState.COMPLETED, JobState.PARTIAL) -> true
            else -> canTransition(from, to, resumeFrom)
        }
        JobPurpose.UNKNOWN -> false
    }

    fun requireTransition(from: JobState, to: JobState, resumeFrom: JobState? = null) {
        require(canTransition(from, to, resumeFrom)) { "Illegal job transition: $from -> $to" }
    }

    fun requireTransition(
        purpose: JobPurpose,
        from: JobState,
        to: JobState,
        resumeFrom: JobState? = null,
    ) {
        require(canTransition(purpose, from, to, resumeFrom)) {
            "Illegal $purpose job transition: $from -> $to"
        }
    }

    private fun <K, V> Map<K, Set<V>>.orEmpty(key: K): Set<V> = get(key).orEmpty()
}

object DownloadTransitionPolicy {
    private val allowed = mapOf(
        DownloadItemState.PENDING to setOf(
            DownloadItemState.DOWNLOADING,
            DownloadItemState.MISSING,
            DownloadItemState.FAILED,
        ),
        DownloadItemState.DOWNLOADING to setOf(
            DownloadItemState.DOWNLOADED,
            DownloadItemState.RETRY_WAIT,
            DownloadItemState.PARTIAL,
            DownloadItemState.MISSING,
            DownloadItemState.FAILED,
        ),
        DownloadItemState.RETRY_WAIT to setOf(
            DownloadItemState.PENDING,
            DownloadItemState.MISSING,
            DownloadItemState.FAILED,
        ),
        DownloadItemState.DOWNLOADED to setOf(
            DownloadItemState.VERIFIED,
            DownloadItemState.RETRY_WAIT,
            DownloadItemState.PARTIAL,
            DownloadItemState.FAILED,
        ),
        DownloadItemState.VERIFIED to setOf(
            DownloadItemState.COPIED,
            DownloadItemState.RETRY_WAIT,
            DownloadItemState.PARTIAL,
            DownloadItemState.FAILED,
        ),
        DownloadItemState.COPIED to setOf(DownloadItemState.PACKED),
    )

    fun canTransition(from: DownloadItemState, to: DownloadItemState): Boolean =
        from != to && to in allowed[from].orEmpty()

    fun requireTransition(from: DownloadItemState, to: DownloadItemState) {
        require(canTransition(from, to)) { "Illegal download transition: $from -> $to" }
    }
}
