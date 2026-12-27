package com.goodcontent.pillagerscouts.system

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CampaignPacketTransactionTest {
    @Test fun `throwing factory and preparation roll back each newly constructed member`() {
        val error = IllegalStateException("provider callback")
        val creation = Fixture()
        val fromFactory = creation.run(create = { if (it == 2) throw error else it })
        assertSame(error, fromFactory.error)
        assertEquals("recruit_creation_failed", fromFactory.rejection)
        assertEquals(listOf(1), creation.discarded)
        assertEquals(setOf(99), creation.live)

        val preparation = Fixture()
        val fromPreparation = preparation.run(prepare = { _, mob -> if (mob == 2) throw error else true })
        assertSame(error, fromPreparation.error)
        assertEquals("recruit_preparation_failed", fromPreparation.rejection)
        assertEquals(listOf(2, 1), preparation.discarded)
        assertEquals(setOf(99), preparation.live)
    }

    @Test fun `canceled insertion and throwing later insertion discard the whole new packet`() {
        for (throws in listOf(false, true)) {
            val fixture = Fixture()
            val error = IllegalStateException("join hook")
            val result = fixture.run(insert = { mob ->
                if (mob == 1) fixture.live.add(mob)
                else if (throws) {
                    fixture.live.add(mob) // A callback can throw after attaching the entity.
                    throw error
                } else false
            })
            assertEquals(0, result.inserted)
            assertEquals("member_insertion_rollback", result.rejection)
            assertSame(if (throws) error else null, result.error)
            assertEquals(listOf(2, 1), fixture.discarded)
            assertEquals(setOf(99), fixture.live)
        }
    }

    @Test fun `only a fully inserted and still loaded packet commits`() {
        val fixture = Fixture()
        var loadedChecks = 0
        val rejected = fixture.run(loaded = { ++loadedChecks == 1 })
        assertEquals(CampaignPacketResult(0, "loaded_boundary_rollback"), rejected)
        assertEquals(setOf(99), fixture.live)

        fixture.discarded.clear()
        val success = fixture.run()
        assertEquals(CampaignPacketResult(2), success)
        assertEquals(setOf(99, 1, 2), fixture.live)
        assertEquals(emptyList(), fixture.discarded)
    }

    @Test fun `fatal failures still escape after cleaning up prepared members`() {
        val fixture = Fixture()
        val error = AssertionError("fatal")
        assertSame(error, assertFailsWith<AssertionError> { fixture.run(prepare = { _, _ -> throw error }) })
        assertEquals(listOf(1), fixture.discarded)
    }

    private class Fixture {
        val live = linkedSetOf(99)
        val discarded = mutableListOf<Int>()
        fun run(
            create: (Int) -> Int? = { it }, prepare: (Int, Int) -> Boolean = { _, _ -> true },
            loaded: () -> Boolean = { true }, insert: (Int) -> Boolean = live::add,
        ): CampaignPacketResult = insertCampaignPacket(listOf(1, 2), create, prepare, loaded, insert) {
            discarded += it
            live.remove(it)
        }
    }
}
