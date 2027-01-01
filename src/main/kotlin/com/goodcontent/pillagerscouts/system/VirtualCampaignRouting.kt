package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.PillagerCampaignsMod
import com.goodcontent.pillagerscouts.core.BlockPoint
import com.goodcontent.pillagerscouts.core.InvasionDirector
import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.core.StrategicRouteObservation
import com.goodcontent.pillagercampaigns.core.VirtualReachability
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Bounds
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Result
import com.goodcontent.pillagercampaigns.core.WitnessSpawnCursor
import net.minecraft.core.BlockPos
import net.minecraft.world.entity.EntityType
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal fun <T> activeSearchCount(jobs: Collection<T>, complete: (T) -> Boolean): Int = jobs.count { !complete(it) }

/** The caller stores completed outcomes in FIFO order, separate from the active-search budget. */
internal fun <T> excessCompletedSearches(completed: List<T>, maximum: Int, expired: (T) -> Boolean): List<T> {
    val (stale, retained) = completed.partition(expired)
    return stale + retained.take((retained.size - maximum).coerceAtLeast(0))
}

/** One transient, bounded connectivity proof per campaign; never force-loads terrain. */
internal object VirtualCampaignRouting {
    private const val MAX_JOBS = 4
    private const val MAX_COMPLETED = MAX_JOBS
    private fun newPool() = Executors.newFixedThreadPool(MAX_JOBS) { runnable ->
        Thread(runnable, "Pillager route planner").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private var workers = newPool()
    private const val EXPANSIONS_PER_TICK = 128
    private const val PACKET_PROBES_PER_TICK = 4
    // One shared 32 MiB estimated palette cache, not one per retained campaign.
    private const val MAX_SAVED_CHUNKS = (32 * 1024 * 1024) / (64 * 1024)
    private val planningTimeout = TimeUnit.MINUTES.toNanos(1)
    private const val MAX_TICKS = 1_200L
    private val jobs = linkedMapOf<String, Round>()
    // Dormant assaults must not pin a terrain view indefinitely. Eviction is equivalent to a
    // restart: insertion must reacquire a witness for the same committed origin and deployment.
    private val proofs = LinkedHashMap<String, Proof>(16, 0.75f, true)
    private const val RETAINED_BYTES = 64L * 1024 * 1024

    private fun trimProofs() {
        var bytes = proofs.values.sumOf { it.estimatedBytes() }
        val iterator = proofs.values.iterator()
        while (bytes > RETAINED_BYTES && iterator.hasNext()) {
            bytes -= iterator.next().estimatedBytes()
            iterator.remove()
        }
    }

    data class Request(val playerId: String, val id: String, val origin: BlockPoint, val target: BlockPoint, val pursuedId: String,
                       val candidate: Boolean = false, val alternative: BlockPoint? = null,
                       val attempt: Int = 0, val rules: InvasionRules = InvasionRules())
    data class Band(val min: Int, val max: Int)
    enum class Admission { READY, WAIT, REJECT }

    fun clear() {
        jobs.values.forEach(Round::cancel)
        jobs.clear(); proofs.clear()
        VirtualCampaignTerrain.clear()
        workers.shutdownNow()
        workers = newPool()
    }
    fun retain(ids: Set<String>) {
        jobs.keys.filterNot(ids::contains).forEach(::discard)
        proofs.keys.retainAll(ids)
    }
    fun discard(id: String) { jobs.remove(id)?.cancel(); proofs.remove(id) }
    fun targetId(id: String): String? = proofs[id]?.request?.pursuedId

    /** Only the virtual leg is evidence of the approach. The suffix is not mob movement. */
    fun approachTo(id: String, anchor: BlockPos): List<BlockPos> {
        val proof = proofs[id] ?: return emptyList()
        return approachPrefix(proof.path, anchor)
    }

    /** The insertion check already resolved every support. Reuse its non-loading terrain view. */
    fun supports(id: String, route: List<BlockPos>): List<net.minecraft.resources.ResourceLocation> {
        val view = proofs[id]?.view ?: return emptyList()
        return route.map { net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(view.getBlockState(it.below()).block) }
    }

    internal fun approachPrefix(path: List<Point>, anchor: BlockPos): List<BlockPos> {
        val end = path.indexOfFirst { it.blockPos() == anchor }
        if (end < 1) return emptyList()
        return path.subList(0, end + 1).map { it.blockPos() }
    }

    fun onResidencyChange(pos: ChunkPos) {
        VirtualCampaignTerrain.invalidateSaved(pos)
        jobs.values.forEach { round ->
            round.primary.invalidate(pos)
            round.other?.invalidate(pos)
        }
        proofs.values.forEach { it.invalidate(pos) }
    }

    fun busy(request: Request): Boolean {
        jobs[request.id]?.let { if (it.request != request) discard(request.id) }
        return jobs.containsKey(request.id)
    }
    fun hasCapacity() = activeSearchCount(jobs.values) { it.finished != null } < MAX_JOBS

    private fun pruneCompleted() {
        val completed = jobs.values.mapNotNull { it.finished }
        val expired = excessCompletedSearches(completed, MAX_COMPLETED) { job ->
            job.completedAt?.let { job.level.gameTime - it >= MAX_TICKS } == true
        }
        expired.forEach { discard(it.request.id) }
    }

    fun enqueue(level: ServerLevel, request: Request, goal: BlockPoint, band: Band,
                excluded: List<BlockPoint>, packet: List<EntityType<*>>) {
        require(packet.isNotEmpty())
        check(hasCapacity() && !busy(request))
        proofs.remove(request.id)
        jobs[request.id] = Round(request) { origin ->
            val index = if (origin == request.origin) request.attempt else request.attempt + 1
            Job(level, request.copy(origin = origin, attempt = index), goal, band, excluded, packet)
        }
        PillagerCampaignsMod.LOGGER.debug("VIRTUAL_APPROACH queued id={} origin={} target={} band={}",
            request.id, request.origin, goal, band)
    }

    /** Spare slots can race a second origin. A new party takes precedence over speculation. */
    private class Round(val request: Request, private val create: (BlockPoint) -> Job) {
        val primary = create(request.origin)
        var other: Job? = null
            private set
        private var alternateFirst = false
        val finished: Job? get() = when {
            primary.done?.proof != null -> primary
            other?.done?.proof != null -> other
            primary.done != null && other?.done != null && primary.done?.reason == "virtual_origin_unknown" -> other
            primary.done != null && (other == null || other?.done != null) -> primary
            else -> null
        }
        fun cancel() { primary.cancel(); other?.cancel() }
        fun allocate(spare: Boolean): Boolean {
            val second = request.alternative ?: return false
            if (finished != null || primary.done != null || other?.done != null) return false
            if (spare && other == null) other = create(second)
            if (!spare) { other?.cancel(); other = null }
            return other != null
        }
        fun advance(until: Long) {
            alternateFirst = !alternateFirst
            val pair = if (alternateFirst) listOfNotNull(other, primary) else listOfNotNull(primary, other)
            for (job in pair) {
                if (job.done == null) job.advance(until)
                if (finished != null) { cancel(); break }
                if (System.nanoTime() - until >= 0) break
            }
        }
    }

    /** Rotate first access to the shared capture budget. Workers never wait on the server. */
    fun tick() {
        pruneCompleted()
        trimProofs()
        if (jobs.isEmpty()) return
        var spare = MAX_JOBS - jobs.values.count { it.finished == null }
        // Preserve in-flight alternates before assigning any free slot.
        for (round in jobs.values.sortedBy { it.other == null }) if (round.allocate(spare > 0)) spare--
        val until = System.nanoTime() + 1_000_000L
        for (id in jobs.keys.toList()) {
            val job = jobs[id] ?: continue
            if (job.finished != null) continue
            jobs.remove(id)
            job.advance(until)
            jobs[id] = job
            if (System.nanoTime() - until >= 0) break
        }
        pruneCompleted()
    }

    fun poll(request: Request): StrategicRouteObservation? {
        pruneCompleted()
        if (!busy(request)) return null
        val round = jobs[request.id] ?: return null
        val job = round.finished ?: return null
        val outcome = job.done ?: return null
        jobs.remove(request.id)
        outcome.proof?.let { proofs[request.id] = it }
        val anchor = outcome.proof?.anchor
        PillagerCampaignsMod.LOGGER.debug(
            "VIRTUAL_APPROACH result id={} result={} anchor={} expansions={} savedReads={} liveReads={} witness={} searchMicros={} maxSliceMicros={}",
            request.id, outcome.reason ?: "reachable", anchor, job.expanded, job.view.savedReads, job.view.liveReads,
            outcome.proof?.path?.size, job.searchMicros, job.maxSliceMicros)
        return StrategicRouteObservation(request.playerId, request.id, request.target, job.level.gameTime,
            listOfNotNull(anchor), outcome.reason,
            outcome.proof?.path?.first()?.toBlockPoint(request.origin.dimension), outcome.proof?.goal,
            triedAlternative = round.other?.done != null)
    }

    fun admission(level: ServerLevel, id: String, anchor: BlockPoint?, liveTarget: BlockPoint,
                  fixedDeployment: Boolean = false): Admission {
        val proof = proofs[id] ?: return Admission.REJECT
        if (proof.level !== level || anchor != proof.anchor || liveTarget.dimension != proof.goal.dimension ||
            (!fixedDeployment && (horizontalDistance(liveTarget.toPoint(), proof.goal.toPoint()) > 16 ||
                abs(liveTarget.y - proof.goal.y) > 8))) {
            discard(id)
            return Admission.REJECT
        }
        val start = System.nanoTime()
        val result = proof.verify(start + 1_000_000L)
        val gate = when (result) {
            is Result.Reachable -> if (fixedDeployment && proof.path.last() != liveTarget.toPoint())
                proof.checkTrigger(liveTarget.toPoint())
            else if (VirtualReachability.connectedEndpoint(proof.path.last(), liveTarget.toPoint(),
                level.minBuildHeight..level.maxBuildHeight - 1, VirtualCampaignTerrain(level, 0)::cell))
                Admission.READY else Admission.REJECT
            Result.Running -> if (proof.verificationStarted == Long.MAX_VALUE || level.gameTime - proof.verificationStarted < MAX_TICKS)
                Admission.WAIT else Admission.REJECT
            else -> Admission.REJECT
        }
        if (gate == Admission.WAIT && proof.verificationStarted != Long.MAX_VALUE &&
            level.gameTime - proof.verificationStarted >= MAX_TICKS) {
            discard(id)
            return Admission.REJECT
        }
        if (gate != Admission.WAIT) {
            PillagerCampaignsMod.LOGGER.debug("VIRTUAL_COMMIT id={} result={} action={} witness={} micros={}",
                id, result, gate, proof.path.size, (System.nanoTime() - start) / 1_000)
            if (gate == Admission.REJECT) discard(id) else proof.verificationStarted = Long.MAX_VALUE
        } else if (proof.verificationStarted == Long.MAX_VALUE) {
            proof.verificationStarted = level.gameTime
        }
        return gate
    }

    private class Proof(val level: ServerLevel, val request: Request, val goal: BlockPoint,
                        val anchor: BlockPoint, val path: List<Point>, bounds: Bounds) {
        val view = VirtualCampaignTerrain(level, MAX_SAVED_CHUNKS, shared = true)
        private val validator = VirtualReachability(path.first(), bounds, { it == path.last() }, { 0 }, 1, view::cell)
        var verificationStarted = Long.MAX_VALUE
        private var cursor = 0
        private val live = mutableListOf<IntRange>()
        private val checked = hashSetOf<Long>()

        fun invalidate(pos: ChunkPos) {
            if (pos.toLong() in checked) reset()
        }

        private fun reset() { cursor = 0; live.clear(); checked.clear() }

        /** Slice the long saved leg. Repeat all mutable ranges in the final tick so edits to a
         * loaded block between slices cannot admit a stale route. Never skip a boundary edge. */
        fun verify(until: Long): Result {
            val initial = cursor
            while (cursor < path.size) {
                if (System.nanoTime() >= until) return Result.Running
                val end = minOf(cursor + 64, path.size)
                view.beginSlice()
                val result = validator.validateRange(path, cursor, end)
                if (result == Result.Running) {
                    view.prefetch(path.subList(cursor, minOf(cursor + 128, path.size)))
                    return result
                }
                if (result !is Result.Reachable) return result
                if (view.touchedLive) live += cursor until end
                for (i in cursor until end) checked += ChunkPos.asLong(path[i].x shr 4, path[i].z shr 4)
                cursor = end
            }
            for (range in live) {
                if (range.first >= initial) break
                view.beginSlice()
                val result = validator.validateRange(path, range.first, range.last + 1)
                if (result !is Result.Reachable) return result
            }
            // A witness may still be walkable after grass grows at its departure. Placement is stricter.
            view.beginSlice()
            when (view.spawnCell(path.first())) {
                Cell.PENDING -> return Result.Running
                Cell.CLEAR -> Unit
                else -> return Result.Unreachable
            }
            reset()
            return Result.Reachable(path.last())
        }

        private val localTerrain = VirtualCampaignTerrain(level, 0)
        private var trigger: Point? = null
        private var tail: VirtualReachability? = null
        fun estimatedBytes() = 128L * 1024 + 48L * path.size + (tail?.estimatedSearchBytes() ?: 0L)
        /** A returning player need not stand at the original destination. Prove a live, loaded
         * connection from the original deployment, without moving the party or inventing traces. */
        fun checkTrigger(target: Point): Admission {
            localTerrain.beginSlice()
            val previous = trigger
            if (previous == null || horizontalDistance(previous, target) > 16 || abs(previous.y - target.y) > 8) {
                trigger = target
                val horizontal = Int.MIN_VALUE..Int.MAX_VALUE
                val liveBounds = Bounds(horizontal, level.minBuildHeight until level.maxBuildHeight, horizontal)
                tail = VirtualReachability(anchor.toPoint(), liveBounds, { it == target },
                    { 2 * it.lowerBoundTo(target) }, Int.MAX_VALUE, localTerrain::cell,
                    retainWitness = true, firstVisitOnly = true)
            }
            val search = requireNotNull(tail)
            return when (search.advance(EXPANSIONS_PER_TICK)) {
                Result.Running -> Admission.WAIT
                is Result.Reachable -> if (search.validate(search.witness) is Result.Reachable &&
                    VirtualReachability.connectedEndpoint(search.witness.last(), target,
                        level.minBuildHeight until level.maxBuildHeight, localTerrain::cell)) Admission.READY else Admission.REJECT
                else -> Admission.REJECT
            }
        }
    }
    private data class Outcome(val proof: Proof? = null, val reason: String? = null)

    private class Job(
        val level: ServerLevel, val request: Request, private val goal: BlockPoint, private val band: Band,
        private val excluded: List<BlockPoint>, private val packet: List<EntityType<*>>,
    ) {
        val view = VirtualCampaignTerrain(level, MAX_SAVED_CHUNKS, shared = true)
        private val target = goal.toPoint()
        private val started = System.nanoTime()
        private var worker: CampaignSearch? = null
        private var local: VirtualReachability? = null
        private var path: List<Point>? = null
        private var verifying: Proof? = null
        fun cancel() { worker?.cancel(); worker = null }
        fun invalidate(pos: ChunkPos) {
            view.invalidate(pos)
            verifying?.invalidate(pos)
        }
        private lateinit var bounds: Bounds
        private var anchors: WitnessSpawnCursor? = null
        var expanded = 0
            private set
        var done: Outcome? = null
            private set
        var completedAt: Long? = null
            private set
        var searchMicros = 0L
            private set
        var maxSliceMicros = 0L
            private set

        fun advance(until: Long) {
            val start = System.nanoTime()
            try { advanceSlice(until) } catch (failure: java.util.concurrent.ExecutionException) {
                PillagerCampaignsMod.LOGGER.warn("Campaign route search failed for {}", request.id, failure.cause)
                done = Outcome(reason = "virtual_worker_failure")
            } finally {
                if (done != null) {
                    completedAt = level.gameTime
                    cancel()
                    worker = null
                }
                val elapsed = (System.nanoTime() - start) / 1_000
                searchMicros += elapsed
                maxSliceMicros = maxOf(maxSliceMicros, elapsed)
            }
        }

        private fun advanceSlice(until: Long) {
            if (System.nanoTime() - started >= planningTimeout) {
                done = Outcome(reason = "virtual_route_deadline")
                return
            }
            view.beginSlice()
            anchors?.let { cursor ->
                val outcome = verifying?.let { Outcome(it) } ?: selectAnchor(requireNotNull(path), cursor) ?: return
                val proof = outcome.proof
                if (proof == null) { done = outcome; return }
                verifying = proof
                // Discard speculative snapshots. A real server-side check precedes dispatch as well as insertion.
                done = when (proof.verify(until)) {
                    Result.Running -> null
                    is Result.Reachable -> outcome
                    else -> Outcome(reason = "virtual_witness_changed")
                }
                return
            }
            if (worker == null && local == null) prepare(until)
            val search = worker
            val result = search?.advance(workers, until, view::cell) ?: local?.advance(EXPANSIONS_PER_TICK) ?: return
            expanded = search?.expanded ?: local!!.expanded
            done = when (result) {
                Result.Running -> null
                is Result.Reachable -> {
                    val witness = search?.witness ?: local!!.witness
                    path = witness
                    worker = null
                    anchors = WitnessSpawnCursor(witness, band.min..band.max)
                    null
                }
                Result.Unreachable -> Outcome(reason = "no_virtual_route")
                is Result.Unknown -> Outcome(reason = when (result.reason) {
                    VirtualReachability.UnknownReason.SEARCH_BUDGET -> "virtual_search_budget"
                    VirtualReachability.UnknownReason.TERRAIN_OR_BOUNDARY -> "virtual_terrain_unknown"
                })
            }
        }

        private fun selectAnchor(path: List<Point>, cursor: WitnessSpawnCursor): Outcome? {
            val targetBlock = target.blockPos()
            val anchor = cursor.scan(EXPANSIONS_PER_TICK, PACKET_PROBES_PER_TICK,
                preflight = { step -> (band.max != 0 || step == target) && level.isPositionEntityTicking(step.blockPos()) &&
                    excluded.none { it.x == step.x && it.z == step.z } },
                validate = { step -> LoadedSpawnChecks.loadedRectangle(level, step.blockPos(), targetBlock) &&
                    LoadedSpawnChecks.packetPositions(level, step.blockPos(), packet).size == packet.size })
            if (anchor != null) return Outcome(Proof(level, request, goal, anchor.toBlockPoint(goal.dimension), path, bounds))
            return if (cursor.exhausted) Outcome(reason = "virtual_connected_no_spawn_on_witness") else null
        }

        private val departureBand = InvasionDirector.departureBand(request.attempt, request.rules)
        private val frontier = request.candidate && request.attempt >= InvasionDirector.DISTANT_ATTEMPTS
        private val sites = if (request.candidate) InvasionDirector.departureSites(level.seed, request.id,
            request.attempt, request.target, request.origin, request.rules) else emptyList()
        private var siteIndex = if (frontier) 0 else 1
        private var columns = when {
            !request.candidate -> sequenceOf(request.origin)
            frontier -> emptySequence()
            else -> InvasionDirector.departureColumns(request.origin, goal, departureBand)
        }.iterator()

        // Keep the original site's full eight-block scan. For extra bearings, consult only
        // the center chunk until one is readable. Pending reads resume on a later tick.
        private fun nextSite(): Boolean {
            if (request.candidate && !sawTerrain && view.readFailure == null && siteIndex < sites.size) {
                val site = sites[siteIndex]
                when (view.availability(site.x, site.z)) {
                    Cell.PENDING -> return false
                    Cell.CLEAR -> {
                        // An arbitrary cutoff inside continuous known terrain is not a frontier.
                        // All later samples already have an unknown neighbor on the outer side.
                        if (frontier && siteIndex == 0) {
                            val inner = sites.getOrNull(1) ?: request.target
                            val outside = view.availability(site.x + (site.x - inner.x), site.z + (site.z - inner.z))
                            if (outside == Cell.PENDING) return false
                            if (outside != Cell.UNKNOWN || view.readFailure != null) {
                                done = Outcome(reason = view.readFailure ?: "virtual_no_frontier")
                                return false
                            }
                        }
                        columns = InvasionDirector.departureColumns(site, goal, departureBand).iterator()
                        if (frontier) {
                            siteIndex = sites.size // Never slide past a known coast or obstruction.
                            return true
                        }
                    }
                    else -> Unit
                }
                siteIndex++
                return true
            }
            done = Outcome(reason = view.readFailure ?: if (sawTerrain) "virtual_origin_unstandable" else "virtual_origin_unknown")
            return false
        }
        private var column: Point? = null
        private var sawTerrain = false

        private fun prepare(until: Long) {
            if (request.origin.dimension != goal.dimension) {
                done = Outcome(reason = "virtual_origin_wrong_dimension")
                return
            }
            val start = resolveOrigin(until) ?: return
            // World-border and generated-terrain eligibility are enforced by the server terrain view.
            val horizontal = Int.MIN_VALUE..Int.MAX_VALUE
            bounds = Bounds(horizontal, level.minBuildHeight until level.maxBuildHeight, horizontal)
            if (!request.candidate && start.lowerBoundTo(target) <= 16) {
                // Yield after each slice even if a short connection needs a long detour.
                local = VirtualReachability(start, bounds, { it == target }, { 2 * it.lowerBoundTo(target) },
                    Int.MAX_VALUE, view::cell, retainWitness = true, firstVisitOnly = true)
            } else worker = CampaignSearch(start, target, bounds, started)
        }

        private fun resolveOrigin(until: Long): Point? {
            // Resume the same column on pending I/O. Never slide a committed departure.
            repeat(8) {
                if (System.nanoTime() >= until) return null
                if (column == null && !columns.hasNext()) {
                    if (!nextSite()) return null
                    return@repeat
                }
                val hint = column ?: columns.next().toPoint().also { column = it }
                val heights = if (request.candidate) level.maxBuildHeight - 1 downTo level.minBuildHeight
                    else hint.y - 1 downTo hint.y - 1
                for (y in heights) {
                    val floor = Point(hint.x, y, hint.z)
                    when (if (request.candidate) view.surfaceCell(floor) else view.cell(floor)) {
                        Cell.CLEAR -> continue
                        Cell.PENDING -> return null
                        Cell.UNKNOWN -> break
                        Cell.OBSTACLE -> { sawTerrain = true; break }
                        Cell.SUPPORT -> {
                            sawTerrain = true
                            val feet = floor.offset(dy = 1)
                            when (view.spawnCell(feet)) {
                                Cell.PENDING -> return null
                                Cell.CLEAR -> return feet
                                else -> break
                            }
                        }
                    }
                }
                column = null
            }
            return null
        }
    }

    private fun horizontalDistance(a: Point, b: Point) = maxOf(abs(a.x - b.x), abs(a.z - b.z))
    private fun BlockPoint.toPoint() = Point(x, y, z)
    private fun Point.blockPos() = BlockPos(x, y, z)
    private fun Point.toBlockPoint(dimension: String) = BlockPoint(dimension, x, y, z)
}
