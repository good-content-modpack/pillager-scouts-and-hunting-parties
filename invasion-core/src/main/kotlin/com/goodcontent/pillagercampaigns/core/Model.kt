package com.goodcontent.pillagerscouts.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class InvasionRules(
    val scoutWindowMinTicks: Long = 7_200L,
    val scoutWindowMaxTicks: Long = 14_400L,
    val assaultWindowMinTicks: Long = 72_000L,
    val assaultWindowMaxTicks: Long = 144_000L,
    val assaultWarningSurfaceTicks: Long = 2_400L,
    val deathGraceTicks: Long = 24_000L,
    val maximumIntensity: Int = 5,
    val scoutMinimumMembers: Int = 3,
    val scoutMaximumMembers: Int = 6,
    val scoutGroupCap: Int = 12,
    val assaultMinimumMembers: Int = 16,
    val assaultMaximumMembers: Int = 24,
    val assaultGroupCap: Int = 48,
    val groupRadiusBlocks: Int = 64,
    val assaultWaves: Int = 3,
    val waveProgressTimeoutTicks: Long = 1_500L,
    val scoutActiveTicks: Long = 2_400L,
    val assaultActiveTicks: Long = 14_400L,
    val activeIdleTicks: Long = 6_000L,
    val targetUnavailableTicks: Long = 1_200L,
    val approachMinimumBlocks: Int = 48,
    val approachMaximumBlocks: Int = 72,
    val localApproachRetryTicks: Long = 100L,
    val localApproachTimeoutTicks: Long = 2_400L,
    val strategicOriginMinimumBlocks: Int = 512,
    val strategicOriginMaximumBlocks: Int = 768,
    val scoutStrategicMilliBlocksPerTick: Int = 80,
    val assaultStrategicMilliBlocksPerTick: Int = 50,
    val globalCampaignMobCap: Int = 96,
    val maximumSpawnsPerTick: Int = 8,
    val maximumSpawnsPerSecond: Int = 24,
    val normalPacketSpacingTicks: Long = 20L,
) {
    init {
        require(scoutWindowMinTicks in 0..scoutWindowMaxTicks)
        require(assaultWindowMinTicks in 0..assaultWindowMaxTicks)
        require(assaultWarningSurfaceTicks >= 0 && deathGraceTicks >= 0)
        require(maximumIntensity >= 0)
        require(scoutMinimumMembers in 1..scoutMaximumMembers && scoutMaximumMembers <= scoutGroupCap)
        require(assaultMinimumMembers in 1..assaultMaximumMembers && assaultMaximumMembers <= assaultGroupCap)
        require(groupRadiusBlocks > 0 && assaultWaves == 3 && waveProgressTimeoutTicks > 0)
        require(scoutActiveTicks > 0 && assaultActiveTicks > 0 && activeIdleTicks > 0 && targetUnavailableTicks > 0)
        require(approachMinimumBlocks in 1..approachMaximumBlocks)
        require(localApproachRetryTicks > 0 && localApproachTimeoutTicks > 0)
        require(strategicOriginMinimumBlocks > approachMaximumBlocks)
        require(strategicOriginMinimumBlocks <= strategicOriginMaximumBlocks)
        require(scoutStrategicMilliBlocksPerTick > 0 && assaultStrategicMilliBlocksPerTick > 0)
        require(globalCampaignMobCap > 0 && maximumSpawnsPerTick > 0 && maximumSpawnsPerSecond >= maximumSpawnsPerTick)
        require(normalPacketSpacingTicks > 0)
    }
}

@Serializable enum class RecruitRole { LINE, RANGED, FRONTLINE, SUPPORT, ELITE }

@Serializable
data class RecruitSpec(
    val entityId: String,
    val cost: Int,
    val unlockIntensity: Int,
    val role: RecruitRole,
    val weight: Int = 1,
    val maximumPerSquad: Int = 24,
    val optional: Boolean = false,
)

@Serializable data class BlockPoint(val dimension: String, val x: Int, val y: Int, val z: Int)

/** Inert definition for the existing campaign save fields; not a routing input. */
@Serializable
data class SurfaceCell(val x: Int, val bodyY: Int, val z: Int, val passable: Boolean = true)

// DEFENSE is only a value in old snapshots, never a successful route observation.
@Serializable enum class StrategicFrontier { OPEN, DEFENSE, UNKNOWN }

@Serializable
data class StrategicRouteObservation(
    val playerId: String,
    val invasionId: String,
    val target: BlockPoint,
    val checkedAtTick: Long,
    val route: List<BlockPoint>,
    val failureReason: String? = null,
    val provenOrigin: BlockPoint? = null,
    val provenGoal: BlockPoint? = null,
    val triedAlternative: Boolean = false,
)

@Serializable
data class PlayerObservation(
    val playerId: String,
    val eligible: Boolean,
    val surfaceEligible: Boolean,
    val physicallyAvailable: Boolean,
    val position: BlockPoint? = null,
    val lowHealth: Boolean = false,
    // Synthetic callers explicitly describe familiarity; native observations consult saved presence.
    val regionFamiliar: Boolean = true,
)

@Serializable enum class EncounterKind { SCOUT, ASSAULT }
@Serializable enum class InvasionPhase { WARNED, APPROACHING, READY_TO_MATERIALIZE, ACTIVE, RETIRING }
@Serializable enum class InvasionOutcome { CLEARED, TARGET_DIED, RETIRED }

@Serializable data class MemberPlan(
    val memberId: String, val recruitId: String, val cost: Int, val waveIndex: Int = 0,
    // Older positive-tier plans issued every Pillager a Tinkers crossbow.
    val basicCrossbow: Boolean = false,
)

@Serializable
data class WavePlan(
    val waveIndex: Int,
    val budget: Int,
    val members: List<MemberPlan>,
    var queuedMembers: Int = 0,
    var materializedMembers: Int = 0,
    var startedTick: Long = -1L,
    var startedActiveTick: Long? = null,
)

@Serializable
data class HuntingParty(
    var contactAt: Long? = null,
    var resisted: Boolean = false,
    var trader: String? = null,
    var withdrawing: Boolean = false,
    var nextPotion: Long = 0,
) {
    companion object {
        const val BREAK_OFF = 600L
        const val ESCAPE = 400L
    }
}

@Serializable
data class InvasionState(
    val invasionId: String,
    val kind: EncounterKind,
    val targetPlayerId: String,
    val participantPlayerIds: List<String>,
    val intensity: Int,
    val waves: List<WavePlan>,
    var currentWave: Int = 0,
    var phase: InvasionPhase = InvasionPhase.WARNED,
    var warningSurfaceTicks: Long = 0L,
    var activeTicks: Long = 0L,
    var lastCombatTick: Long = 0L,
    var targetUnavailableTicks: Long = 0L,
    var nextPacketTick: Long = 0L,
    var routeTarget: BlockPoint? = null,
    val defeatedMemberIds: MutableSet<String> = linkedSetOf(),
    // Save shape only. The director never reads these retired surface-planning fields.
    private val observedCells: Map<String, SurfaceCell> = emptyMap(),
    private val surfaceObservationComplete: Boolean = false,
    var anchor: BlockPoint? = null,
    val usedAnchors: MutableList<BlockPoint> = mutableListOf(),
    var pendingOutcome: InvasionOutcome? = null,
    var pillageUntilTick: Long? = null,
    var scheduledArrivalEligibleTick: Long = 0L,
    var warningIssued: Boolean = false,
    var strategicOrigin: BlockPoint? = null,
    var departureCandidate: BlockPoint? = null,
    var departureAttempt: Int = 0,
    // Only an accepted assault witness can establish a fixed deployment. Legacy and scout
    // journeys without one retain their original pursuit semantics.
    var deployment: BlockPoint? = null,
    var ambushTarget: String? = null,
    var silentAmbush: Boolean = false,
    var waitingSince: Long? = null,
    var strategicPosition: BlockPoint? = null,
    var strategicRoute: MutableList<BlockPoint> = mutableListOf(),
    var strategicRouteIndex: Int = 0,
    var strategicTravelMilliBlocks: Long = 0L,
    var strategicJourneyTotalMilliBlocks: Long = 0L,
    var localApproachTicks: Long = 0L,
    var lastRouteFailure: String = "none",
    @SerialName("strategicAtlasRevision") var routeCheckedAtTick: Long = -1L,
    var strategicFrontier: StrategicFrontier = StrategicFrontier.UNKNOWN,
    var validatedAnchor: BlockPoint? = null,
    var adminExpedited: Boolean = false,
    // The legacy world tick is still useful for logs, but is not a pause-aware deadline.
    var lastCombatActiveTick: Long? = null,
    var encounterEligibleTick: Long? = null,
    var routePursuedPlayerId: String? = null,
    var warningDeliveredAtEligibleTick: Long? = null,
    val materializedEntityIds: MutableMap<String, String> = linkedMapOf(),
    val combatantIds: MutableSet<String> = linkedSetOf(),
    val hunt: HuntingParty? = if (kind == EncounterKind.SCOUT) HuntingParty() else null,
) {
    val force: IncursionForce get() = waves.firstOrNull()?.members?.firstOrNull()?.let { RegionalRoster.forceOf(it.recruitId) }
        ?: IncursionForce.PILLAGERS
    fun eligibleClock(ownerEligibleTick: Long): Long = encounterEligibleTick ?: ownerEligibleTick
    val members: List<MemberPlan> get() = waves.flatMap(WavePlan::members)
    val threatBudget: Int get() = waves.sumOf(WavePlan::budget)

    fun acceptsMaterializedEntity(memberId: String?, entityId: String): Boolean =
        memberId != null && memberId !in defeatedMemberIds && materializedEntityIds[memberId]?.let { it == entityId } != false

    fun alreadyMaterialized(memberId: String): Boolean = memberId in materializedEntityIds ||
        waves.any { wave -> wave.members.take(wave.materializedMembers.coerceAtLeast(0)).any { it.memberId == memberId } }

    fun validMaterializedEntityIds(): Boolean {
        val planned = members.mapTo(hashSetOf()) { it.memberId }
        return materializedEntityIds.keys.all { it in planned } &&
            materializedEntityIds.values.toSet().size == materializedEntityIds.size &&
            materializedEntityIds.values.all(::validEntityId)
    }

    fun rememberMaterializedEntities(identities: Map<String, String>): Boolean {
        val planned = members.mapTo(hashSetOf()) { it.memberId }
        val combined = materializedEntityIds + identities
        if (!identities.all { (member, entity) -> member in planned && validEntityId(entity) &&
                materializedEntityIds[member]?.let { it == entity } != false } ||
            combined.values.toSet().size != combined.size) return false
        materializedEntityIds.putAll(identities)
        return true
    }

    private fun validEntityId(id: String) = try { java.util.UUID.fromString(id).toString() == id }
        catch (_: IllegalArgumentException) { false }

    internal fun detachedCopy() = copy(hunt = hunt?.copy(), participantPlayerIds = participantPlayerIds.toList(),
        waves = waves.map { it.copy(members = it.members.toList()) }, defeatedMemberIds = defeatedMemberIds.toMutableSet(),
        observedCells = LinkedHashMap(observedCells), usedAnchors = usedAnchors.toMutableList(), strategicRoute = strategicRoute.toMutableList(),
        materializedEntityIds = LinkedHashMap(materializedEntityIds), combatantIds = combatantIds.toMutableSet())
}

@Serializable
data class PlayerPressureTrack(
    val playerId: String,
    var eligibleTicks: Long = 0L,
    var nextScoutEligibleTick: Long = -1L,
    var nextAssaultEligibleTick: Long = -1L,
    var encounterSequence: Long = 0L,
    // Preserve saved outcome credit, never infer victories from legacy eligible time.
    @SerialName("outcomeAdjustment") var assaultIntensity: Int = 0,
    var invasion: InvasionState? = null,
    var joinedInvasionId: String? = null,
    var expediteNextEncounter: EncounterKind? = null,
    var forcedIntensity: Int? = null,
    var forcedNextEncounter: EncounterKind? = null,
)

@Serializable
data class DirectorSnapshot(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val worldSeed: Long,
    var tick: Long = 0L,
    var effectSequence: Long = 0L,
    var fairServiceCursor: Int = 0,
    val tracks: MutableMap<String, PlayerPressureTrack> = linkedMapOf(),
    val pendingEffects: MutableMap<String, DirectorEffect> = linkedMapOf(),
    val regionalPresence: MutableMap<String, RegionalPresence> = linkedMapOf(),
    // A deleted/reset player track cannot make a new encounter reuse a persisted entity's identity.
    var campaignGeneration: Long = 0L,
) {
    companion object { const val CURRENT_SCHEMA_VERSION: Int = 5 }

    fun snapshotTracks(): Map<String, PlayerPressureTrack> = copyTracks()

    private fun copyTracks(): MutableMap<String, PlayerPressureTrack> =
        tracks.mapValuesTo(linkedMapOf()) { (_, track) -> track.copy(invasion = track.invasion?.detachedCopy()) }

    fun detachedCopy() = copy(tracks = copyTracks(),
        pendingEffects = pendingEffects.mapValuesTo(linkedMapOf()) { (_, effect) -> effect.detachedCopy() },
        regionalPresence = regionalPresence.mapValuesTo(linkedMapOf()) { (_, presence) ->
            presence.copy(cells = presence.cells.mapValuesTo(linkedMapOf()) { (_, cell) -> cell.copy() })
        })
}

@Serializable enum class EffectKind { WARN, MATERIALIZE, RETIRE }

@Serializable
data class DirectorEffect(
    val effectId: String,
    val kind: EffectKind,
    val playerId: String,
    val invasionId: String,
    val encounterKind: EncounterKind = EncounterKind.ASSAULT,
    val waveIndex: Int = 0,
    val anchor: BlockPoint? = null,
    val members: List<MemberPlan> = emptyList(),
    val participantPlayerIds: List<String> = emptyList(),
    // Serialized pending effects retain their existing shape; neither field is an admission input.
    private val strategicFrontier: StrategicFrontier = StrategicFrontier.OPEN,
    private val validateApproach: Boolean = true,
    val announceWave: Boolean = false,
    val silentArrival: Boolean = false,
    val abbreviatedWarning: Boolean = false,
    val force: IncursionForce = IncursionForce.PILLAGERS,
) {
    internal fun detachedCopy() = copy(members = members.toList(), participantPlayerIds = participantPlayerIds.toList())
}

@Serializable data class EffectResult(val effectId: String, val successful: Boolean = true)
@Serializable data class MemberDefeatObservation(val invasionId: String, val memberId: String)
@Serializable data class CombatObservation(val invasionId: String, val playerId: String? = null)
@Serializable data class TargetDeathObservation(val playerId: String, val expectedInvasionId: String? = null)

@Serializable
sealed interface DirectorCommand {
    @Serializable data class Force(
        val playerId: String,
        val kind: EncounterKind = EncounterKind.ASSAULT,
        val expediteTravel: Boolean = false,
        val intensity: Int? = null,
    ) : DirectorCommand
    @Serializable data class Reset(val playerId: String? = null) : DirectorCommand
}

@Serializable
data class DirectorFrame(
    val elapsedTicks: Long,
    val players: List<PlayerObservation> = emptyList(),
    val effectResults: List<EffectResult> = emptyList(),
    val memberDefeats: List<MemberDefeatObservation> = emptyList(),
    val combat: List<CombatObservation> = emptyList(),
    val targetDeaths: List<TargetDeathObservation> = emptyList(),
    val commands: List<DirectorCommand> = emptyList(),
    val liveCampaignMobs: Int = 0,
    val secondSpawnCount: Int = 0,
    val strategicRoutes: List<StrategicRouteObservation> = emptyList(),
    val deploymentTriggers: Map<String, String> = emptyMap(),
) {
    init { require(liveCampaignMobs >= 0 && secondSpawnCount >= 0) { "Campaign population counters cannot be negative" } }
}

data class DirectorTransition(val events: List<DirectorEvent>, val effects: List<DirectorEffect>)
@Serializable data class DirectorEvent(val tick: Long, val type: String, val subjectId: String, val detail: String = "")
