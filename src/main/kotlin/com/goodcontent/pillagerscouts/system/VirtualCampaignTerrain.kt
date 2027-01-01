package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.Holder
import net.minecraft.core.registries.Registries
import net.minecraft.tags.BiomeTags
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.Biomes
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.SupportType
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.ChunkStatus
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.PalettedContainerRO
import net.minecraft.world.level.material.FluidState
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

/** One query's read-only view. Live chunks win; neither source takes a chunk ticket. */
internal class VirtualCampaignTerrain(private val level: ServerLevel, private val maximumSavedReads: Int,
                                      private val shared: Boolean = false) : BlockGetter {
    private val isolated = SavedReadCache<CompletableFuture<SavedChunk?>>(maximumSavedReads)
    // Server-thread-owned LRU. Only immutable decoded palettes cross query boundaries.
    // A zero-budget view remains strictly live-only even on a cache hit.
    companion object {
        private val palettes = LinkedHashMap<Long, CompletableFuture<SavedChunk?>>(128, 0.75f, true)
        private val outstanding = java.util.concurrent.atomic.AtomicInteger()
        private var owner: ServerLevel? = null
        fun clear() { palettes.clear(); owner = null }
        fun invalidateSaved(pos: ChunkPos) { palettes.remove(pos.toLong()) }
    }
    var touchedLive = false
        private set
    private val liveChunkKeys = mutableSetOf<Long>()
    private val cellMemo = mutableMapOf<Point, Cell>()
    var savedReads = 0
        private set
    val liveReads: Int get() = liveChunkKeys.size

    /** Live shape lookups stay on the server thread; clear transient data between tick slices. */
    fun beginSlice() {
        check(level.server.isSameThread)
        cellMemo.clear()
        touchedLive = false
    }

    fun cell(point: Point): Cell = cellMemo.getOrPut(point) {
        val pos = BlockPos(point.x, point.y, point.z)
        if (isOutsideBuildHeight(pos) || !level.worldBorder.isWithinBounds(pos)) return@getOrPut Cell.OBSTACLE
        try {
            val block = getBlockState(pos)
            if (!block.fluidState.isEmpty || block.`is`(BlockTags.FIRE) || block.`is`(Blocks.POWDER_SNOW) || block.`is`(Blocks.CACTUS) ||
                block.`is`(Blocks.MAGMA_BLOCK) || block.`is`(Blocks.CAMPFIRE) || block.`is`(Blocks.SOUL_CAMPFIRE)) {
                return@getOrPut Cell.OBSTACLE
            }
            val shape = block.getCollisionShape(this, pos)
            when {
                shape.isEmpty -> Cell.CLEAR
                shape.max(Direction.Axis.Y) == 1.0 &&
                    block.isFaceSturdy(this, pos, Direction.UP, SupportType.FULL) -> Cell.SUPPORT
                else -> Cell.OBSTACLE
            }
        } catch (_: AwaitingChunk) {
            Cell.PENDING
        } catch (_: MissingTerrain) {
            Cell.UNKNOWN
        }
    }

    // Like MOTION_BLOCKING_NO_LEAVES, but use the same non-loading terrain view as the solver.
    // Ignore leaves only while locating ground, never when checking headroom or traversability.
    fun surfaceCell(point: Point): Cell {
        val cell = cell(point)
        if (cell != Cell.SUPPORT && cell != Cell.OBSTACLE) return cell
        val pos = BlockPos(point.x, point.y, point.z)
        if (!level.worldBorder.isWithinBounds(pos)) return Cell.OBSTACLE
        return if (getBlockState(pos).`is`(BlockTags.LEAVES)) Cell.CLEAR else cell
    }

    // Use vanilla biome zoom, but never its normal world lookup (which may request a chunk).
    private val spawnBiomes by lazy {
        level.biomeManager.withDifferentSource { x, y, z ->
            val cx = x shr 2
            val cz = z shr 2
            level.chunkSource.getChunkNow(cx, cz)?.getNoiseBiome(x, y, z)
                ?: storedChunk(cx, cz).biome(x, y, z)
        }
    }

    /** Strict placement, distinct from walking through collision-free grass. */
    fun spawnCell(feet: Point): Cell {
        val pos = BlockPos(feet.x, feet.y, feet.z)
        if (isOutsideBuildHeight(pos.above()) || !level.worldBorder.isWithinBounds(pos)) return Cell.OBSTACLE
        return try {
            val floor = pos.below()
            val support = cell(feet.offset(dy = -1))
            when {
                support == Cell.PENDING || support == Cell.UNKNOWN -> support
                support != Cell.SUPPORT || !getBlockState(floor).isSolidRender(this, floor) -> Cell.OBSTACLE
                !getBlockState(pos).isAir || !getBlockState(pos.above()).isAir -> Cell.OBSTACLE
                spawnBiomes.getBiome(pos).`is`(BiomeTags.IS_OCEAN) -> Cell.OBSTACLE
                else -> Cell.CLEAR
            }
        } catch (_: AwaitingChunk) { Cell.PENDING } catch (_: MissingTerrain) { Cell.UNKNOWN }
    }

    fun invalidate(pos: ChunkPos) { isolated.invalidate(pos.toLong()); invalidateSaved(pos) }

    /** Request all witness columns without blocking; collision shapes may request extra neighbors. */
    fun prefetch(path: List<Point>) {
        for (point in path.distinctBy { ChunkPos.asLong(it.x shr 4, it.z shr 4) }) {
            try { getBlockState(BlockPos(point.x, point.y, point.z)) }
            catch (_: AwaitingChunk) { /* Needed by a later validation pass. */ }
            catch (_: MissingTerrain) { /* Validation will report unknown if this column is needed. */ }
        }
    }

    override fun getHeight() = level.height
    override fun getMinBuildHeight() = level.minBuildHeight
    override fun getBlockEntity(pos: BlockPos): BlockEntity? =
        if (getBlockState(pos).hasBlockEntity()) throw MissingTerrain else null
    override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

    override fun getBlockState(pos: BlockPos): BlockState {
        if (isOutsideBuildHeight(pos)) return Blocks.VOID_AIR.defaultBlockState()
        val chunkX = pos.x shr 4
        val chunkZ = pos.z shr 4
        val key = ChunkPos.asLong(chunkX, chunkZ)
        level.chunkSource.getChunkNow(chunkX, chunkZ)?.let { live ->
            touchedLive = true
            liveChunkKeys += key
            return live.getBlockState(pos)
        }
        return storedChunk(chunkX, chunkZ).block(pos)
    }

    var readFailure: String? = null
        private set

    /** Availability only. Never infer walkability or placement from a successful read. */
    fun availability(x: Int, z: Int): Cell = try {
        if (level.chunkSource.getChunkNow(x shr 4, z shr 4) == null) storedChunk(x shr 4, z shr 4)
        Cell.CLEAR
    } catch (_: AwaitingChunk) { Cell.PENDING } catch (_: MissingTerrain) { Cell.UNKNOWN }

    private fun storedChunk(chunkX: Int, chunkZ: Int): SavedChunk {
        if (maximumSavedReads == 0) throw MissingTerrain
        val key = ChunkPos.asLong(chunkX, chunkZ)
        fun submit(): CompletableFuture<SavedChunk?> {
            val chunk = ChunkPos(chunkX, chunkZ)
            val registry = level.registryAccess().registryOrThrow(Registries.BIOME)
            val read = level.chunkSource.chunkMap.read(chunk)
                .thenApplyAsync { tag -> tag.orElse(null)?.let {
                    // Protochunks are normal at an exploration boundary. A rejected FULL
                    // chunk is different: it must not be mistaken for unexplored land.
                    if (ChunkStatus.byName(it.getString("Status")) != ChunkStatus.FULL) null
                    else SavedChunk.decode(chunk, it, registry) ?: throw InvalidPalette()
                } }
            outstanding.incrementAndGet()
            read.whenComplete { _, _ -> outstanding.decrementAndGet() }
            savedReads++
            return read
        }
        val future = if (!shared) isolated.getOrRead(key, ::submit) ?: throw MissingTerrain else {
            if (owner !== level) { clear(); owner = level }
            palettes[key] ?: run {
                if (outstanding.get() >= 8) throw AwaitingChunk
                if (palettes.size >= maximumSavedReads) {
                    val oldest = palettes.entries.firstOrNull { it.value.isDone } ?: throw AwaitingChunk
                    palettes.remove(oldest.key)
                }
                submit().also { palettes[key] = it }
            }
        }
        if (!future.isDone) throw AwaitingChunk
        val stored = try { future.getNow(null) } catch (failure: CompletionException) {
            readFailure = if (failure.cause is InvalidPalette) "virtual_saved_chunk_invalid" else "virtual_saved_read_failed"
            null
        }
        return stored ?: throw MissingTerrain
    }

    private class InvalidPalette : RuntimeException()
    private object AwaitingChunk : RuntimeException(null, null, false, false)
    private object MissingTerrain : RuntimeException(null, null, false, false)

    private class SavedChunk(private val sections: Map<Int, PalettedContainerRO<BlockState>>,
                             private val biomes: Map<Int, PalettedContainerRO<Holder<Biome>>>) {
        fun biome(x: Int, y: Int, z: Int): Holder<Biome> =
            biomes[y shr 2]?.get(x and 3, y and 3, z and 3) ?: throw MissingTerrain
        fun block(pos: BlockPos): BlockState = sections[pos.y shr 4]?.get(pos.x and 15, pos.y and 15, pos.z and 15)
            ?: Blocks.AIR.defaultBlockState()

        companion object {
            private val states = PalettedContainer.codecRO(
                Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES,
                Blocks.AIR.defaultBlockState(),
            )

            /** Decode only current-version, fully generated chunk palettes, with no POI/entity work. */
            fun decode(pos: ChunkPos, tag: CompoundTag, registry: net.minecraft.core.Registry<Biome>): SavedChunk? {
                if (tag.getInt("DataVersion") != SharedConstants.getCurrentVersion().dataVersion.version ||
                    tag.getInt("xPos") != pos.x || tag.getInt("zPos") != pos.z ||
                    ChunkStatus.byName(tag.getString("Status")) != ChunkStatus.FULL ||
                    !tag.contains("sections", Tag.TAG_LIST.toInt())) return null
                val sections = mutableMapOf<Int, PalettedContainerRO<BlockState>>()
                val biomes = mutableMapOf<Int, PalettedContainerRO<Holder<Biome>>>()
                val codec = PalettedContainer.codecRO(registry.asHolderIdMap(), registry.holderByNameCodec(),
                    PalettedContainer.Strategy.SECTION_BIOMES, registry.getHolderOrThrow(Biomes.PLAINS))
                val list = tag.getList("sections", Tag.TAG_COMPOUND.toInt())
                for (i in 0 until list.size) {
                    val section = list.getCompound(i)
                    if (!section.contains("block_states")) continue // Lighting-only section.
                    if (!section.contains("Y", Tag.TAG_BYTE.toInt()) ||
                        !section.contains("block_states", Tag.TAG_COMPOUND.toInt())) return null
                    val palette = states.parse(NbtOps.INSTANCE, section.getCompound("block_states")).result().orElse(null)
                        ?: return null
                    val y = section.getByte("Y").toInt()
                    if (sections.put(y, palette) != null) return null
                    if (section.contains("biomes", Tag.TAG_COMPOUND.toInt())) {
                        codec.parse(NbtOps.INSTANCE, section.getCompound("biomes")).result().ifPresent { biomes[y] = it }
                    }
                }
                return SavedChunk(sections, biomes)
            }
        }
    }
}
