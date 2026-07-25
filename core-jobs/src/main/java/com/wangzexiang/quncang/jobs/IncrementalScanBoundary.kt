package com.wangzexiang.quncang.jobs

/**
 * Cross-job scan boundary based only on stable Telegram message identities.
 * The per-job `scanNextFromMessageId` cursor remains a crash-resume detail and never enters here.
 * Pages must be supplied newest first, as returned by Telegram history/search APIs.
 */
class IncrementalScanBoundary(
    private val committedHighWaterMessageId: Long?,
    committedAnchors: List<Long>,
    private val maximumAnchors: Int = 32,
) {
    private val anchors = committedAnchors.toHashSet()
    private val seen = hashSetOf<Long>()
    private val recent = ArrayList<Long>(maximumAnchors)
    private var lastUniqueMessageId: Long? = null
    private var stopped = false

    var candidateHighWaterMessageId: Long? = committedHighWaterMessageId
        private set

    init {
        require(committedHighWaterMessageId == null || committedHighWaterMessageId > 0)
        require(maximumAnchors in 1..32)
        require(committedAnchors.size <= 32 && committedAnchors.distinct().size == committedAnchors.size)
        require(committedAnchors.all { it > 0 && (committedHighWaterMessageId == null || it <= committedHighWaterMessageId) })
    }

    /**
     * Returns only identities newer than the last committed high-water. Duplicates at page seams
     * are ignored. When an anchor was deleted, crossing the numeric high-water is the safe stable-ID
     * fallback; dates are deliberately not consulted.
     */
    fun acceptPage(messageIdsNewestFirst: List<Long>, terminal: Boolean): IncrementalPageDecision {
        check(!stopped) { "Incremental boundary was already reached" }
        require(messageIdsNewestFirst.all { it > 0 })
        val selected = mutableListOf<Long>()
        var encounteredAnchor = false
        var crossedHighWater = false

        for (messageId in messageIdsNewestFirst) {
            if (!seen.add(messageId)) continue
            val previous = lastUniqueMessageId
            if (previous != null && messageId > previous) {
                throw IncrementalScanOrderException()
            }
            lastUniqueMessageId = messageId
            candidateHighWaterMessageId = maxOf(candidateHighWaterMessageId ?: messageId, messageId)
            if (recent.size < maximumAnchors) recent += messageId

            if (messageId in anchors) {
                encounteredAnchor = true
                stopped = true
                break
            }
            val highWater = committedHighWaterMessageId
            if (highWater != null && messageId <= highWater) {
                crossedHighWater = true
                stopped = true
                break
            }
            selected += messageId
        }
        if (terminal) stopped = true
        return IncrementalPageDecision(
            newMessageIds = selected,
            encounteredAnchor = encounteredAnchor,
            crossedCommittedHighWater = crossedHighWater,
            terminal = terminal,
            shouldContinue = !stopped,
        )
    }

    /** Anchors to persist only after the immutable batch has fully committed. */
    fun candidateAnchors(): List<Long> = recent.toList()
}

data class IncrementalPageDecision(
    val newMessageIds: List<Long>,
    val encounteredAnchor: Boolean,
    val crossedCommittedHighWater: Boolean,
    val terminal: Boolean,
    val shouldContinue: Boolean,
)

class IncrementalScanOrderException :
    ScanProtocolInvariantException("Telegram incremental pages were not ordered newest first")
