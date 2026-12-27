package com.goodcontent.pillagerscouts.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncounterResetIdentityTest {
    @Test fun `reset through secondary and then all does not reuse retired encounter identities after reload`() {
        val spec = InvasionRuntimeSpec.create(InvasionRules(scoutWindowMinTicks = 0, scoutWindowMaxTicks = 0),
            listOf(RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED)))
        val players = listOf("a", "b").mapIndexed { index, id ->
            PlayerObservation(id, true, true, true, BlockPoint("minecraft:overworld", index, 64, 0))
        }
        var director = InvasionDirector.create(81, spec)
        director.transition(DirectorFrame(0, players = players))
        val initial = director.activeInvasionIdFor("a")!!
        assertEquals(initial, director.activeInvasionIdFor("b"))
        director.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Reset("b"))))
        assertNull(director.activeInvasionIdFor("a"))
        assertNull(director.activeInvasionIdFor("b"))
        assertFalse(director.hasInvasion(initial))
        director = InvasionDirector.restore(director.snapshot(), spec)
        director.transition(DirectorFrame(0, players = players))
        val next = director.activeInvasionIdFor("a")!!
        assertNotEquals(initial, next)
        assertTrue(director.hasInvasion(next))
        director.transition(DirectorFrame(0, commands = listOf(DirectorCommand.Reset())))
        director = InvasionDirector.restore(director.snapshot(), spec)
        director.transition(DirectorFrame(0, players = players))
        val replacement = director.activeInvasionIdFor("a")!!
        assertNotEquals(initial, replacement)
        assertNotEquals(next, replacement)
        assertFalse(director.hasInvasion(initial))
        assertFalse(director.hasInvasion(next))
    }
}
