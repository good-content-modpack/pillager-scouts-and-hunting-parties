package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.EffectResult
import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.effectiveCampaignTickCap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class CampaignCommitBudgetTest {
    private val rules = InvasionRules(maximumSpawnsPerTick = 1, maximumSpawnsPerSecond = 2, globalCampaignMobCap = 3)
    private val inserted = CampaignPacketResult(1)

    @Test fun `retry and fresh packets consume the same tick and rolling second budget`() {
        val server = CampaignCommitBudget()
        assertSame(CampaignAdmission.Wait, server.attempt(85, 1, 3, rules) { error("no space") })
        assertIs<CampaignAdmission.Completed>(server.attempt(85, 1, 2, rules) { inserted })
        assertSame(CampaignAdmission.Wait, server.attempt(85, 1, 0, rules) { error("same tick") })
        assertIs<CampaignAdmission.Completed>(server.attempt(86, 1, 0, rules) { inserted })
        assertSame(CampaignAdmission.Wait, server.attempt(104, 1, 0, rules) { error("rolling second") })
        assertIs<CampaignAdmission.Completed>(server.attempt(105, 1, 0, rules) { inserted })
        assertSame(CampaignAdmission.Oversized, server.attempt(106, 2, 0, rules) { error("cannot ever fit") })
        val replacementServer = CampaignCommitBudget()
        assertIs<CampaignAdmission.Completed>(replacementServer.attempt(1, 1, 0, rules) { inserted })
        assertEquals(1, replacementServer.recent(1))
        assertEquals(1, server.recent(106))
        assertEquals(0, server.recent(2)) // Defensive reset only on the same instance when its clock rewinds.
    }

    @Test fun `configured per-second ceiling cannot grow to accommodate a larger per-tick request`() {
        assertEquals(2, effectiveCampaignTickCap(8, 2))
        assertEquals(1, effectiveCampaignTickCap(1, 2))
        val capped = InvasionRules(maximumSpawnsPerTick = effectiveCampaignTickCap(8, 2), maximumSpawnsPerSecond = 2)
        val budget = CampaignCommitBudget()
        assertIs<CampaignAdmission.Completed>(budget.attempt(100, 2, 0, capped) { CampaignPacketResult(2) })
        for (tick in 101L..119L) {
            assertSame(CampaignAdmission.Wait, budget.attempt(tick, 1, 0, capped) { error("exceeded configured second") })
        }
        assertIs<CampaignAdmission.Completed>(budget.attempt(120, 1, 0, capped) { inserted })
    }

    @Test fun `rollback releases admission and reentrant debug request waits`() {
        val budget = CampaignCommitBudget()
        val failed = budget.attempt(8, 1, 0, rules) {
            assertSame(CampaignAdmission.Wait, budget.attempt(8, 1, 0, rules) { error("reentrant insertion") })
            CampaignPacketResult(0, "native admission veto")
        }
        assertEquals("native admission veto", assertIs<CampaignAdmission.Completed>(failed).packet.rejection)
        assertEquals(0, budget.recent(8))
        assertIs<CampaignAdmission.Completed>(budget.attempt(8, 1, 0, rules) { inserted })
        assertEquals(1, budget.recent(8))
    }

    @Test fun `throwing packet telemetry sinks never suppress acknowledgment or the next event`() {
        for (failEnable in listOf(false, true)) {
            val log = com.goodcontent.pillagerscouts.diagnostics.PlaytestLog("campaign_test",
                object : com.goodcontent.pillagerscouts.diagnostics.PlaytestLog.Sink {
                    override fun enabled(category: String, level: String): Boolean {
                        check(!failEnable) { "logger enable failed" }
                        return true
                    }
                    override fun write(category: String, level: String, message: String) = error("logger write failed")
                }, { 0L }, java.util.Properties())
            val order = mutableListOf<String>()
            completeCampaignEffects(listOf(EffectResult("pending")), listOf({
                com.goodcontent.pillagerscouts.diagnostics.FeatureTelemetry.packet(log, "encounter", 0, 2, "pending")
            }, { order += "native event" }), { order += "acknowledged" }, { throw AssertionError(it) })
            assertEquals(listOf("acknowledged", "native event"), order)
        }
    }

    @Test fun `both packets are acknowledged before a throwing observer and later observers still run`() {
        val effects = listOf(EffectResult("retry"), EffectResult("fresh"))
        val sequence = mutableListOf<String>()
        completeCampaignEffects(effects, listOf({
            sequence.add("observer-1")
            throw IllegalStateException("provider did not consume event")
        }, { sequence.add("observer-2") }), { committed ->
            assertEquals(effects, committed)
            sequence.addAll(committed.map { "ack-${it.effectId}" })
        }, { sequence.add(it.message!!) })
        assertEquals(listOf("ack-retry", "ack-fresh", "observer-1", "provider did not consume event", "observer-2"), sequence)
    }
}
