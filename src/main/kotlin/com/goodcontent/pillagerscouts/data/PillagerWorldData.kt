package com.goodcontent.pillagerscouts.data

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import com.goodcontent.pillagerscouts.system.CampaignDeparture
import net.minecraft.server.level.ServerLevel
import com.goodcontent.pillagerscouts.core.DirectorFrame
import com.goodcontent.pillagerscouts.core.DirectorSnapshot
import com.goodcontent.pillagerscouts.core.DirectorTransition
import com.goodcontent.pillagerscouts.core.EffectKind
import com.goodcontent.pillagerscouts.core.InvasionDirector
import com.goodcontent.pillagerscouts.core.InvasionRuntimeSpec
import com.goodcontent.pillagerscouts.core.invasionFor
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.saveddata.SavedData

class PillagerWorldData private constructor(
    private var restored: DirectorSnapshot,
    private val unreadable: CompoundTag? = null,
    private val quarantinedIds: Set<String> = emptySet(),
    private val recoverySnapshots: ListTag = ListTag(),
) : SavedData() {
    private var engine: InvasionDirector? = null
    private var runtimeRevision: String = "unresolved"

    fun isReadOnly(): Boolean = unreadable != null
    internal fun isQuarantined(invasionId: String): Boolean = isReadOnly() || invasionId in quarantinedIds

    fun transition(frame: DirectorFrame, spec: InvasionRuntimeSpec): DirectorTransition {
        if (isReadOnly()) return DirectorTransition(emptyList(), emptyList())
        return director(spec).transition(frame).also { setDirty() }
    }

    internal fun flushCombat(frame: DirectorFrame) {
        val director = engine ?: return
        director.flushCombat(frame)
        setDirty()
    }

    private fun director(spec: InvasionRuntimeSpec) = engine ?: InvasionDirector.restore(restored, spec).also {
        engine = it
        runtimeRevision = spec.revision
    }

    fun attach(spec: InvasionRuntimeSpec, level: ServerLevel) {
        if (!isReadOnly() && engine == null) {
            engine = InvasionDirector.restore(restored, spec) { target, proposed ->
                CampaignDeparture.select(level, target, proposed, spec.rules.approachMaximumBlocks)
            }
            runtimeRevision = spec.revision
        }
    }

    fun recordPresence(playerId: String, position: com.goodcontent.pillagerscouts.core.BlockPoint) {
        if (isReadOnly()) return
        val director = engine
        if (director != null) director.recordPresence(playerId, position)
        else restored.regionalPresence.getOrPut(playerId) { com.goodcontent.pillagerscouts.core.RegionalPresence() }.record(position)
        setDirty()
    }

    fun regionFamiliar(playerId: String, position: com.goodcontent.pillagerscouts.core.BlockPoint): Boolean =
        engine?.regionFamiliar(playerId, position) ?: (restored.regionalPresence[playerId]?.familiar(position) == true)

    fun snapshot(): DirectorSnapshot = engine?.snapshot() ?: restored.detachedCopy()
    internal fun snapshotTracks() = engine?.snapshotTracks() ?: restored.snapshotTracks()
    fun isPillaging(id: String): Boolean = engine?.isPillaging(id) ?: restored.tracks.values.any { track ->
        track.invasion?.let { it.invasionId == id && it.pillageUntilTick != null } == true
    }
    internal fun hasInvasion(id: String): Boolean = engine?.hasInvasion(id) ?:
        restored.tracks.values.any { it.invasion?.invasionId == id }
    private fun savedInvasion(id: String) = restored.tracks.values.firstNotNullOfOrNull {
        it.invasion?.takeIf { raid -> raid.invasionId == id }
    }
    internal fun invasionSnapshot(id: String) = if (engine != null) engine?.invasionSnapshot(id)
        else restored.snapshotTracks().values.firstNotNullOfOrNull { it.invasion?.takeIf { raid -> raid.invasionId == id } }
    internal fun acceptsMaterializedEntity(id: String, memberId: String?, entityId: String): Boolean =
        engine?.acceptsMaterializedEntity(id, memberId, entityId) ?: (savedInvasion(id)?.acceptsMaterializedEntity(memberId, entityId) == true)
    internal fun rememberMaterializedEntities(id: String, entities: Map<String, String>): Boolean {
        if (isQuarantined(id)) return false
        val accepted = engine?.rememberMaterializedEntities(id, entities)
            ?: (savedInvasion(id)?.rememberMaterializedEntities(entities) == true)
        if (accepted) setDirty()
        return accepted
    }
    internal fun activeInvasionIdFor(playerId: String): String? = if (engine != null) engine?.activeInvasionIdFor(playerId)
        else restored.invasionFor(playerId)?.invasionId

    fun runtimeRevision(): String = runtimeRevision

    internal fun restoreSnapshot(snapshot: DirectorSnapshot, spec: InvasionRuntimeSpec) {
        check(!isReadOnly()) { "Campaign data is read-only until recovered" }
        restored = snapshot.detachedCopy()
        engine = InvasionDirector.restore(restored, spec)
        runtimeRevision = spec.revision
        setDirty()
    }

    override fun save(tag: CompoundTag): CompoundTag {
        unreadable?.let { return it.copy() }
        if (recoverySnapshots.isNotEmpty()) tag.put("recoverySnapshots", recoverySnapshots.copy())
        if (quarantinedIds.isNotEmpty()) tag.put("quarantinedInvasions", ListTag().also { list ->
            quarantinedIds.sorted().forEach { list.add(StringTag.valueOf(it)) }
        })
        val snapshot = snapshot()
        tag.putInt("schema", DirectorSnapshot.CURRENT_SCHEMA_VERSION)
        tag.putString("runtimeRevision", runtimeRevision)
        // NBT strings have a 65,535-byte modified-UTF limit; regional maps exceed it.
        tag.putByteArray("snapshotBytes", JSON.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
        return tag
    }

    companion object {
        private const val KEY = "pillager_scouts_world"
        private val JSON = Json { encodeDefaults = true; ignoreUnknownKeys = false }

        fun get(server: MinecraftServer): PillagerWorldData {
            val seed = server.overworld().seed
            return server.overworld().dataStorage.computeIfAbsent(
                { tag -> load(tag, seed) },
                { PillagerWorldData(DirectorSnapshot(worldSeed = seed)) },
                KEY,
            )
        }

        internal fun load(tag: CompoundTag, worldSeed: Long): PillagerWorldData {
            val schema = tag.getInt("schema")
            fun unreadable(reason: String, error: Exception? = null): PillagerWorldData {
                val message = "Suspending campaigns and retaining unreadable Pillager Scouts & Hunting Parties data: $reason"
                if (error == null) PillagerCampaignsMod.LOGGER.error(message)
                else PillagerCampaignsMod.LOGGER.error(message, error)
                return PillagerWorldData(DirectorSnapshot(worldSeed = worldSeed), unreadable = tag.copy())
            }
            if (!tag.contains("schema", Tag.TAG_INT.toInt()) || schema !in 2..DirectorSnapshot.CURRENT_SCHEMA_VERSION)
                return unreadable("unsupported schema $schema")
            val serialized = when {
                tag.contains("snapshotBytes", Tag.TAG_BYTE_ARRAY.toInt()) ->
                    String(tag.getByteArray("snapshotBytes"), Charsets.UTF_8)
                !tag.contains("snapshotBytes") && tag.contains("snapshot", Tag.TAG_STRING.toInt()) -> tag.getString("snapshot")
                else -> return unreadable("missing or incorrectly typed snapshot")
            }
            var snapshot = try {
                val payload = JSON.parseToJsonElement(serialized).jsonObject
                JSON.decodeFromJsonElement<DirectorSnapshot>(payload).also {
                    // Older writers could omit the inner schema when it was their default.
                    require("schemaVersion" !in payload || it.schemaVersion == schema) {
                        "snapshot schema ${it.schemaVersion} disagrees with outer schema $schema"
                    }
                    require(it.worldSeed == worldSeed) { "snapshot belongs to a different world seed" }
                    require(it.campaignGeneration in 0L until Long.MAX_VALUE) { "invalid campaign generation counter" }
                }
            } catch (error: IllegalArgumentException) {
                return unreadable("cannot decode snapshot", error)
            }
            if (schema == 2) {
                snapshot = snapshot.copy(schemaVersion = DirectorSnapshot.CURRENT_SCHEMA_VERSION,
                    pendingEffects = linkedMapOf()).also { migrated ->
                    migrated.tracks.values.forEach { track ->
                        track.invasion = null
                        track.joinedInvasionId = null
                    }
                }
                PillagerCampaignsMod.LOGGER.warn(
                    "Migrated Pillager Scouts & Hunting Parties schema 2 clocks to schema 4; active near-player campaigns were cleared")
            }
            if (schema == 3) {
                snapshot = snapshot.copy(schemaVersion = DirectorSnapshot.CURRENT_SCHEMA_VERSION,
                    pendingEffects = linkedMapOf()).also { migrated ->
                    migrated.tracks.values.mapNotNull { it.invasion }.forEach { invasion ->
                        invasion.anchor = null
                        invasion.validatedAnchor = null
                        invasion.strategicRoute.clear()
                        invasion.strategicRouteIndex = 0
                        invasion.strategicOrigin = null
                        invasion.strategicPosition = null
                        invasion.strategicTravelMilliBlocks = 0L
                        invasion.strategicJourneyTotalMilliBlocks = 0L
                        invasion.strategicFrontier = com.goodcontent.pillagerscouts.core.StrategicFrontier.UNKNOWN
                        invasion.phase = com.goodcontent.pillagerscouts.core.InvasionPhase.APPROACHING
                        invasion.lastRouteFailure = "migrated_schema_3"
                    }
                }
                PillagerCampaignsMod.LOGGER.warn(
                    "Migrated Pillager Scouts & Hunting Parties schema 3 active encounters to virtual strategic travel")
            }
            // Older worlds retain cadence/encounters but start with no invented presence history.
            snapshot = snapshot.copy(schemaVersion = DirectorSnapshot.CURRENT_SCHEMA_VERSION)
            val recovery = tag.getList("recoverySnapshots", Tag.TAG_COMPOUND.toInt()).copy()
            val savedQuarantines = tag.getList("quarantinedInvasions", Tag.TAG_STRING.toInt())
            if ((tag.contains("recoverySnapshots") && recovery.isEmpty()) ||
                (tag.contains("quarantinedInvasions") && savedQuarantines.isEmpty()))
                return unreadable("invalid recovery data")
            val quarantined = savedQuarantines.map { it.asString }.toMutableSet()
            val campaigns = snapshot.tracks.values.mapNotNull { it.invasion }.groupBy { it.invasionId }
            for ((id, copies) in campaigns) {
                if (copies.size != 1 || copies.any { invasion ->
                        invasion.currentWave !in invasion.waves.indices || invasion.activeTicks < 0L ||
                            invasion.lastCombatActiveTick?.let { it !in 0L..invasion.activeTicks } == true ||
                            invasion.encounterEligibleTick?.let { it < 0L } == true ||
                            invasion.warningDeliveredAtEligibleTick?.let { warned ->
                                warned < 0L || invasion.encounterEligibleTick?.let { warned > it } == true
                            } == true || invasion.waves.withIndex().any { (index, wave) ->
                                wave.waveIndex != index || wave.members.isEmpty() ||
                                    wave.materializedMembers !in 0..wave.queuedMembers ||
                                    wave.queuedMembers !in 0..wave.members.size ||
                                    wave.startedActiveTick?.let { it !in 0L..invasion.activeTicks } == true ||
                                    wave.members.any { it.waveIndex != index }
                            } || invasion.members.map { it.memberId }.toSet().size != invasion.members.size ||
                            !invasion.validMaterializedEntityIds()
                    }) quarantined += id
            }
            val packets = snapshot.pendingEffects.values.filter { it.kind == EffectKind.MATERIALIZE }.groupBy { it.invasionId }
            for ((id, effects) in packets) {
                val invasion = campaigns[id]?.singleOrNull() ?: continue
                if (effects.size != 1 || effects.any { effect ->
                        val wave = invasion.waves.getOrNull(effect.waveIndex)
                        wave == null || effect.waveIndex != invasion.currentWave || effect.members.isEmpty() ||
                            wave.materializedMembers !in 0..wave.queuedMembers ||
                            wave.queuedMembers !in 0..wave.members.size ||
                            wave.members.subList(wave.materializedMembers, wave.queuedMembers) != effect.members
                    }) quarantined += id
            }
            var repaired = false
            for (track in snapshot.tracks.values) {
                if (track.invasion?.invasionId in quarantined) { track.invasion = null; repaired = true }
                val joined = track.joinedInvasionId
                if (joined != null && (joined in quarantined || joined !in campaigns)) {
                    track.joinedInvasionId = null
                    repaired = true
                }
            }
            repaired = snapshot.pendingEffects.entries.removeIf { (_, effect) ->
                effect.invasionId in quarantined || effect.invasionId !in campaigns
            } || repaired
            if (repaired) {
                // Keep the original input for recovery; avoid nesting old recovery files in each new entry.
                recovery.add(tag.copy().also { it.remove("recoverySnapshots"); it.remove("quarantinedInvasions") })
                PillagerCampaignsMod.LOGGER.error("Retained invalid campaign records for recovery; quarantined invasions: {}", quarantined)
            }
            return PillagerWorldData(snapshot, quarantinedIds = quarantined, recoverySnapshots = recovery)
                .also { it.runtimeRevision = tag.getString("runtimeRevision").ifBlank { "unresolved" } }
        }

    }
}
