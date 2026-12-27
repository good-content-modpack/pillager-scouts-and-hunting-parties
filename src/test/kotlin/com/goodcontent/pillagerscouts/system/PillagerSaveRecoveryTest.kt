package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.*
import com.goodcontent.pillagerscouts.data.PillagerWorldData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PillagerSaveRecoveryTest {
    private val spec = InvasionRuntimeSpec.create(InvasionRules(), InvasionRoster.authored())
    private val home = BlockPoint("minecraft:overworld", 0, 64, 0)
    private val one = MemberPlan("one", "minecraft:pillager", 2)
    private val two = one.copy(memberId = "two")
    private val preparedWave = WavePlan(0, 6, listOf(one, two), queuedMembers = 2, materializedMembers = 1)

    @Test fun `present unreadable saves remain byte-for-byte data equivalent across activity and save`() {
        val cases = listOf(
            encode(DirectorSnapshot(worldSeed = 47)).also { it.putInt("schema", 99) },
            CompoundTag().also { it.putInt("schema", 5); it.putByteArray("snapshotBytes", byteArrayOf(123)) },
            CompoundTag().also { it.putInt("schema", 5); it.putInt("snapshotBytes", 4) },
            CompoundTag(),
        )
        for (original in cases) {
            val data = PillagerWorldData.load(original, 47)
            assertTrue(data.isReadOnly())
            assertTrue(data.isQuarantined("previously-live"))
            data.recordPresence("visitor", home)
            val result = data.transition(DirectorFrame(20, commands = listOf(DirectorCommand.Force("visitor"))), spec)
            assertTrue(result.effects.isEmpty())
            assertTrue(data.snapshot().tracks.isEmpty())
            assertFalse(data.isDirty)
            assertEquals(original, data.save(CompoundTag()))
        }
    }

    @Test fun `old wrapper can supply schema when old payload used its own default`() {
        val data = PillagerWorldData.load(CompoundTag().also {
            it.putInt("schema", 4)
            it.putString("snapshot", """{"worldSeed":47}""")
        }, 47)
        assertFalse(data.isReadOnly())
        assertEquals(DirectorSnapshot.CURRENT_SCHEMA_VERSION, data.snapshot().schemaVersion)
    }

    @Test fun `seed and explicit schema disagreement never replace retained saves`() {
        val cases = listOf(
            encode(DirectorSnapshot(worldSeed = 48)),
            encode(DirectorSnapshot(schemaVersion = 4, worldSeed = 47)).also { it.putInt("schema", 5) },
            encode(DirectorSnapshot(worldSeed = 47, campaignGeneration = -1)),
        )
        for (original in cases) {
            val data = PillagerWorldData.load(original, 47)
            assertTrue(data.isReadOnly())
            assertEquals(original, data.save(CompoundTag()))
        }
        assertFalse(PillagerWorldData.load(encode(DirectorSnapshot(worldSeed = 47)), 47).isReadOnly())
    }

    @Test fun `shutdown persists only queued combat from that world and cannot retire a replacement`() {
        val wave = WavePlan(0, 6, listOf(one, two), queuedMembers = 2, materializedMembers = 2)
        val invasion = InvasionState("current", EncounterKind.ASSAULT, "owner", listOf("owner", "friend"), 0,
            listOf(wave), phase = InvasionPhase.ACTIVE, anchor = home)
        val raw = encode(DirectorSnapshot(worldSeed = 47, tick = 73,
            tracks = linkedMapOf("owner" to PlayerPressureTrack("owner", invasion = invasion),
                "friend" to PlayerPressureTrack("friend", joinedInvasionId = "current"))))
        val data = PillagerWorldData.load(raw, 47)
        data.transition(DirectorFrame(0), spec)
        val firstWorld = CampaignCombatJournal()
        val secondWorld = CampaignCombatJournal()
        firstWorld.defeated("current", "one")
        firstWorld.defeated("current", "one")
        firstWorld.died("friend", "replaced-encounter")
        secondWorld.died("friend", "current")
        assertEquals("current", data.activeInvasionIdFor("friend"))
        data.flushCombat(firstWorld.drain()!!)
        assertNull(firstWorld.drain())
        val restarted = PillagerWorldData.load(data.save(CompoundTag()), 47)
        val snapshot = restarted.snapshot()
        assertEquals(73, snapshot.tick)
        assertTrue(snapshot.pendingEffects.isEmpty())
        assertEquals(setOf("one"), snapshot.invasionFor("friend")!!.defeatedMemberIds)
        assertEquals(73, snapshot.invasionFor("friend")!!.lastCombatTick)
        assertNull(snapshot.invasionFor("friend")!!.pillageUntilTick)
        assertTrue(restarted.hasInvasion("current"))
        assertEquals(listOf(TargetDeathObservation("friend", "current")), secondWorld.drain()!!.targetDeaths)
    }

    @Test fun `invalid wave indexes and counters quarantine only their campaigns and retain original input`() {
        val good = InvasionState("good", EncounterKind.ASSAULT, "healthy", listOf("healthy", "friend"), 0,
            listOf(preparedWave), phase = InvasionPhase.ACTIVE, anchor = home)
        val healthyPacket = DirectorEffect("healthy-packet", EffectKind.MATERIALIZE, "healthy", "good",
            anchor = home, members = listOf(two), participantPlayerIds = good.participantPlayerIds)
        val bad = InvasionState("bad", EncounterKind.ASSAULT, "owner", listOf("owner", "follower"), 0,
            listOf(preparedWave))
        val badPacket = healthyPacket.copy(effectId = "bad-packet", playerId = "owner", invasionId = "bad",
            participantPlayerIds = bad.participantPlayerIds)
        for ((broken, effect) in listOf(
            bad.copy(waves = emptyList()) to badPacket,
            bad.copy(currentWave = 1) to badPacket,
            bad.copy(waves = listOf(preparedWave.copy(queuedMembers = -1))) to badPacket,
            bad.copy(waves = listOf(preparedWave.copy(queuedMembers = 3))) to badPacket,
            bad.copy(waves = listOf(preparedWave.copy(materializedMembers = 3))) to badPacket,
            bad to badPacket.copy(waveIndex = 2),
            bad to badPacket.copy(members = listOf(one)),
        )) {
            val raw = encode(DirectorSnapshot(worldSeed = 47, tracks = linkedMapOf(
                "owner" to PlayerPressureTrack("owner", eligibleTicks = 42, invasion = broken),
                "follower" to PlayerPressureTrack("follower", joinedInvasionId = "bad"),
                "healthy" to PlayerPressureTrack("healthy", invasion = good),
                "friend" to PlayerPressureTrack("friend", joinedInvasionId = "good"),
            ), pendingEffects = linkedMapOf(healthyPacket.effectId to healthyPacket, effect.effectId to effect)))
            val loaded = PillagerWorldData.load(raw, 47)
            assertFalse(loaded.isReadOnly())
            assertTrue(loaded.isQuarantined("bad"))
            assertFalse(loaded.isQuarantined("good"))
            with(loaded.snapshot()) {
                assertNull(tracks.getValue("owner").invasion)
                assertEquals(42, tracks.getValue("owner").eligibleTicks)
                assertNull(tracks.getValue("follower").joinedInvasionId)
                assertEquals(good, tracks.getValue("healthy").invasion)
                assertEquals("good", tracks.getValue("friend").joinedInvasionId)
                assertEquals(listOf(healthyPacket), pendingEffects.values.toList())
            }
            val saved = loaded.save(CompoundTag())
            assertEquals(raw, saved.getList("recoverySnapshots", Tag.TAG_COMPOUND.toInt()).getCompound(0))
            val reopened = PillagerWorldData.load(saved, 47)
            assertTrue(reopened.isQuarantined("bad"))
            val accepted = reopened.transition(DirectorFrame(0, effectResults = listOf(EffectResult("healthy-packet"))), spec)
            assertTrue(accepted.events.any { it.type == "packet_materialized" })
            assertEquals(2, reopened.snapshot().tracks.getValue("healthy").invasion!!.waves.single().materializedMembers)
        }
    }

    private fun encode(snapshot: DirectorSnapshot): CompoundTag = CompoundTag().also {
        it.putInt("schema", snapshot.schemaVersion)
        it.putByteArray("snapshotBytes", Json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
    }
}
