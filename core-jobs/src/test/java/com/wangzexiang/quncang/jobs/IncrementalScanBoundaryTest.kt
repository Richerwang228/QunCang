package com.wangzexiang.quncang.jobs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IncrementalScanBoundaryTest {
    @Test fun stopsAtCommittedAnchorAndKeepsOnlyNewStableIdentities() {
        val boundary = IncrementalScanBoundary(100, listOf(100, 99, 98))

        val first = boundary.acceptPage(listOf(105, 104, 103), terminal = false)
        assertEquals(listOf(105L, 104L, 103L), first.newMessageIds)
        assertTrue(first.shouldContinue)
        val second = boundary.acceptPage(listOf(103, 102, 101, 100, 99), terminal = false)
        assertEquals(listOf(102L, 101L), second.newMessageIds)
        assertTrue(second.encounteredAnchor)
        assertTrue(!second.shouldContinue)
        assertEquals(105L, boundary.candidateHighWaterMessageId)
        assertEquals(listOf(105L, 104L, 103L, 102L, 101L, 100L), boundary.candidateAnchors())
    }

    @Test fun deletedAnchorsFallBackToCrossingStableHighWaterWithoutDateGuessing() {
        val boundary = IncrementalScanBoundary(100, listOf(99, 98))

        val decision = boundary.acceptPage(listOf(104, 103, 101, 97, 96), terminal = false)

        assertEquals(listOf(104L, 103L, 101L), decision.newMessageIds)
        assertTrue(!decision.encounteredAnchor)
        assertTrue(decision.crossedCommittedHighWater)
        assertTrue(!decision.shouldContinue)
    }

    @Test fun noNewMessagesAdvancesCoverageWithoutInventingAnEmptyBatch() {
        val boundary = IncrementalScanBoundary(100, listOf(100))
        val decision = boundary.acceptPage(listOf(100, 99), terminal = false)

        assertTrue(decision.newMessageIds.isEmpty())
        assertEquals(100L, boundary.candidateHighWaterMessageId)
        assertEquals(listOf(100L), boundary.candidateAnchors())
    }

    @Test fun baselineHonorsItsExternalRangeAndRunsToTerminal() {
        val boundary = IncrementalScanBoundary(null, emptyList())
        assertTrue(boundary.acceptPage(listOf(30, 29), terminal = false).shouldContinue)
        val last = boundary.acceptPage(listOf(28), terminal = true)
        assertEquals(listOf(28L), last.newMessageIds)
        assertTrue(!last.shouldContinue)
        assertEquals(30L, boundary.candidateHighWaterMessageId)
    }

    @Test fun rejectsOutOfOrderPagesInsteadOfRiskingSkippedMessages() {
        val boundary = IncrementalScanBoundary(100, listOf(100))
        boundary.acceptPage(listOf(105, 104), terminal = false)
        assertThrows(IncrementalScanOrderException::class.java) {
            boundary.acceptPage(listOf(106), terminal = false)
        }
    }

    @Test fun anchorsAreBoundedAndPageSeamDuplicatesAreIdempotent() {
        val boundary = IncrementalScanBoundary(1, listOf(1))
        val ids = (40L downTo 9L).toList()
        assertEquals(ids, boundary.acceptPage(ids, terminal = false).newMessageIds)
        assertEquals(listOf(8L, 7L), boundary.acceptPage(listOf(9, 8, 7), terminal = false).newMessageIds)
        assertEquals(32, boundary.candidateAnchors().size)
        assertEquals((40L downTo 9L).toList(), boundary.candidateAnchors())
    }
}
