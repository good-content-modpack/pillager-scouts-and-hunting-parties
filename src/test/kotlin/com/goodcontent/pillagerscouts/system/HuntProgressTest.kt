package com.goodcontent.pillagerscouts.system

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HuntProgressTest {
    @Test fun `stalled direct probe switches sides and allows a different partial endpoint`() {
        val probes = HuntProbeState<String>()
        assertEquals(0, probes.choice(false, 0))
        probes.started(0, "wall", false)
        assertEquals(1, probes.choice(true, 0))
        probes.started(1, "doorway", true)
        assertEquals(0, probes.choice(false, 0))
        assertFalse(probes.partialAdvances(0, "wall", 18.0, 30.0))
        assertTrue(probes.partialAdvances(0, "beyond opening", 12.0, 30.0))
        assertFalse(probes.partialAdvances(1, "beyond opening", 12.0, 30.0))
    }

    @Test fun `denied hunters retry before successful hunters cooldown expires`() {
        val due = LongArray(9) { 70L }
        val served = mutableSetOf<Int>()
        for (now in 70L..72L) {
            var spent = 0
            for (id in due.indices) {
                if (due[id] > now) continue
                if (spent < 4) {
                    spent++
                    served += id
                    due[id] = now + 20
                } else due[id] = huntRetryAfterBudgetDenial(now)
            }
        }
        assertEquals(due.indices.toSet(), served)
    }
    @Test fun idleAndMovingPathsHaveDifferentGracePeriods() {
        val progress = HuntProgress()
        assertFalse(progress.stalled(0, "a", 0.0, 0.0, 0.0, true))
        assertFalse(progress.stalled(39, "a", 0.0, 0.0, 0.0, true))
        assertTrue(progress.stalled(40, "a", 0.0, 0.0, 0.0, true))
        assertFalse(progress.stalled(79, "a", 0.0, 0.0, 0.0, false))
        assertTrue(progress.stalled(80, "a", 0.0, 0.0, 0.0, false))
    }

    @Test fun movementInAnyDirectionCountsAsProgress() {
        val progress = HuntProgress()
        progress.stalled(0, "a", 0.0, 0.0, 0.0, false)
        assertFalse(progress.stalled(79, "a", -1.0, 0.0, 0.0, false))
        assertFalse(progress.stalled(150, "a", -1.0, 0.0, 0.0, false))
        assertTrue(progress.stalled(159, "a", -1.0, 0.0, 0.0, false))
    }

    @Test fun smallJitterDoesNotHideAStall() {
        val progress = HuntProgress()
        progress.stalled(0, "a", 0.0, 0.0, 0.0, false)
        assertTrue(progress.stalled(80, "a", 0.1, 0.1, 0.1, false))
    }

    @Test fun targetChangeResetAndClockRollbackRestartObservation() {
        val progress = HuntProgress()
        progress.stalled(100, "a", 0.0, 0.0, 0.0, true)
        assertFalse(progress.stalled(200, "b", 0.0, 0.0, 0.0, true))
        assertFalse(progress.stalled(0, "b", 0.0, 0.0, 0.0, true))
        progress.reset()
        assertFalse(progress.stalled(100, "b", 0.0, 0.0, 0.0, true))
    }
}
