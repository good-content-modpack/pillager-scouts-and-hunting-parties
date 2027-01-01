package com.goodcontent.pillagerscouts.probe;

import com.goodcontent.pillagerscouts.core.BlockPoint;
import com.goodcontent.pillagerscouts.core.InvasionDirector;
import com.goodcontent.pillagerscouts.core.InvasionState;
import com.goodcontent.pillagerscouts.core.IncursionForce;
import com.goodcontent.pillagerscouts.core.RegionalPresence;
import net.minecraft.world.entity.Mob;
import net.minecraftforge.registries.ForgeRegistries;
import com.goodcontent.pillagerscouts.PillagerCampaignsConfig;
import com.goodcontent.pillagerscouts.system.VirtualCampaignRouting;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.event.level.ChunkEvent;
import java.util.LinkedHashSet;
import com.goodcontent.pillagerscouts.data.PillagerWorldData;
import com.goodcontent.pillagerscouts.system.InvasionRuntime;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Test source only. One fresh default overworld, one stationary, connected survival target. */
@Mod.EventBusSubscriber(modid = "pillager_scouts")
public final class SeedProbe {
    private static final String KIND = System.getProperty("probe.kind");
    private static ServerPlayer player;
    private static int tick;
    private static boolean done;
    private static volatile int dispatch;
    private static java.util.concurrent.CompletableFuture<Boolean> saved;
    private static BlockPoint target;
    private static final LinkedHashSet<ChunkPos> prepare = new LinkedHashSet<>();
    private static final LinkedHashSet<ChunkPos> remote = new LinkedHashSet<>();
    private static volatile boolean loadedRemote;
    private static final boolean EMPTY = Boolean.getBoolean("probe.empty");
    private static final boolean FRONTIER = Boolean.getBoolean("probe.frontier");
    private static final boolean HANDOFF = Boolean.getBoolean("probe.handoff");
    private static final boolean NATURAL = Boolean.getBoolean("probe.natural");
    private static final boolean RESTART = Boolean.getBoolean("probe.restart");
    private static final boolean RESUME = RESTART && Boolean.getBoolean("probe.resume");
    private static final Path CHECKPOINT = Path.of("checkpoint.txt");
    private static boolean monitoring;
    private static int departed;
    private static final java.util.ArrayDeque<java.util.concurrent.CompletableFuture<Boolean>> generating = new java.util.ArrayDeque<>();
    private static BlockPoint committed;
    private static ServerPlayer visitor;
    private static long priorTick, worstTick, totalTicks;
    private static int measured;
    private static long peakHeap;

    @SubscribeEvent
    public static void onLoad(ChunkEvent.Load event) {
        if (monitoring && event.getLevel() instanceof ServerLevel level && level == player.serverLevel()) {
            var pos = event.getChunk().getPos();
            if (Math.hypot(pos.getMiddleBlockX() - target.getX(), pos.getMiddleBlockZ() - target.getZ()) > 400)
                loadedRemote = true;
        }
    }

    // Fixture exploration only: generate unmodified terrain along three predetermined bearings, then unload it.
    private static void explore(ServerLevel level) {
        String id = KIND + ":" + player.getStringUUID() + ":g1";
        for (int i = 0; i < 3; i++) {
            var point = InvasionDirector.Companion.departureCandidate(level.getSeed(), id, i, target, PillagerCampaignsConfig.INSTANCE.rules());
            int radius = InvasionDirector.SITE_RADIUS;
            for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz <= radius * radius)
                    remote.add(new ChunkPos((point.getX() + dx) >> 4, (point.getZ() + dz) >> 4));
            }
            for (int step = 0; step <= 96; step++) {
                int x = (target.getX() + (point.getX() - target.getX()) * step / 96) >> 4;
                int z = (target.getZ() + (point.getZ() - target.getZ()) * step / 96) >> 4;
                for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++)
                    prepare.add(new ChunkPos(x + dx, z + dz));
            }
        }
    }

    @SubscribeEvent
    public static void tick(TickEvent.ServerTickEvent event) throws IOException {
        if (event.phase != TickEvent.Phase.END || done) return;
        var server = event.getServer();
        var level = server.overworld();
        var data = PillagerWorldData.Companion.get(server);
        ++tick;
        if (tick == 1 && NATURAL && !RESUME) {
            // Keep the idle Survival target alive through the overnight wait. No changes to
            // campaign rules, eligibility, game time, weather, terrain or player health.
            server.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_DOMOBSPAWNING).set(false, server);
        }
        if (tick == 3) {
            var profile = new GameProfile(UUID.nameUUIDFromBytes("SeedProbe".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "SeedProbe");
            player = new ServerPlayer(server, level, profile);
            var connection = new Connection(PacketFlow.SERVERBOUND);
            new EmbeddedChannel(connection);
            server.getPlayerList().placeNewPlayer(connection, player);
            player.setGameMode(GameType.SURVIVAL);
        }
        if (RESUME) {
            if (tick >= 3) verifyRestart(server, data);
            return;
        }
        if (tick == 25) {
            var ground = nearestGround(level);
            if (ground == null) { finish(server, false, "no_ground_fixture"); return; }
            player.teleportTo(ground.getX() + .5, ground.getY(), ground.getZ() + .5);
        }
        if (tick == 60) {
            target = new BlockPoint("minecraft:overworld", player.getBlockX(), player.getBlockY(), player.getBlockZ());
            if (!EMPTY && !FRONTIER) explore(level);
        }
        if (tick < 60) return;
        if (!prepare.isEmpty() || !generating.isEmpty()) {
            // Fixture only: issue normal generation futures without holding a server tick open
            // during disk pressure. Finish every request before observing remote unloads.
            if (tick > 4800) { finish(server, false, "fixture_generation_timeout"); return; }
            while (!generating.isEmpty() && generating.peek().isDone()) {
                if (!generating.remove().join()) { finish(server, false, "fixture_generation_failed"); return; }
            }
            var it = prepare.iterator();
            while (generating.size() < 16 && it.hasNext()) {
                var pos = it.next();
                generating.add(level.getChunkSource().getChunkFuture(pos.x, pos.z,
                        net.minecraft.world.level.chunk.ChunkStatus.FULL, true).thenApply(chunk -> chunk.left().isPresent()));
                it.remove();
            }
            return;
        }
        if (dispatch == 0) {
            if (NATURAL && (!player.isAlive() || player.gameMode.getGameModeForPlayer() != GameType.SURVIVAL)) {
                finish(server, false, "lost_survival_target"); return;
            }
            if (monitoring && loadedRemote) { finish(server, false, "remote_load_before_dispatch"); return; }
            if (!monitoring && tick > 6000) { finish(server, false, "fixture_unload_timeout"); return; }
            if (!monitoring && remote.stream().anyMatch(c -> level.getChunkSource().getChunkNow(c.x, c.z) != null)) return;
            // Wait for the explored columns, without synchronously flushing an entire world in one tick.
            if (!monitoring && !EMPTY && !FRONTIER) {
                if (saved == null) {
                    saved = java.util.concurrent.CompletableFuture.completedFuture(true);
                    for (var pos : remote) saved = saved.thenCombine(level.getChunkSource().chunkMap.read(pos),
                            (ok, tag) -> ok && tag.isPresent() && tag.get().getString("Status").equals("minecraft:full"));
                    return;
                }
                if (!saved.isDone()) return;
                if (!saved.join()) { saved = null; return; }
            }
            monitoring = true;
            if (NATURAL) {
                if (tick > RegionalPresence.REQUIRED_TICKS + 1200) { finish(server, false, "natural_dispatch_timeout"); return; }
                if (tick % 10 != 0) return;
                var owner = data.snapshot().getTracks().get(player.getStringUUID());
                if (owner == null || owner.getInvasion() == null) return;
                if (tick - 2 < RegionalPresence.REQUIRED_TICKS || owner.getInvasion().getAdminExpedited()
                        || !data.regionFamiliar(player.getStringUUID(), target)) {
                    finish(server, false, "premature_or_forced_dispatch"); return;
                }
            } else {
                // Accelerate only the regional-presence prerequisite and dispatch timer.
                for (int i = 0; i < 36000; i++) data.recordPresence(player.getStringUUID(), target);
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "pillager_scouts force " + KIND + " SeedProbe");
            }
            dispatch = tick;
        }
        long now = System.nanoTime();
        if (priorTick != 0) {
            long interval = now - priorTick;
            worstTick = Math.max(worstTick, interval);
            totalTicks += interval;
            measured++;
            var runtime = Runtime.getRuntime();
            peakHeap = Math.max(peakHeap, runtime.totalMemory() - runtime.freeMemory());
        }
        priorTick = now;
        if (!HANDOFF && (tick - dispatch) % 10 != 0) return;
        var track = data.snapshot().getTracks().get(player.getStringUUID());
        var invasion = track == null ? null : track.getInvasion();
        if (invasion == null || !invasion.getKind().name().equalsIgnoreCase(KIND)) {
            finish(server, false, "dispatch_failed"); return;
        }
        var live = InvasionRuntime.INSTANCE.liveMembers(server, invasion.getInvasionId());
        if (HANDOFF && invasion.getDeployment() != null) {
            if (departed == 0) {
                committed = invasion.getDeployment();
                departed = tick;
                server.getPlayerList().remove(player);
            }
            if (!committed.equals(invasion.getDeployment()) || (visitor == null && !live.isEmpty())) {
                finish(server, false, "moved_or_premature_ambush"); return;
            }
            if (tick == departed + 100) {
                var profile = new GameProfile(UUID.nameUUIDFromBytes("Visitor".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "Visitor");
                visitor = new ServerPlayer(server, level, profile);
                var connection = new Connection(PacketFlow.SERVERBOUND);
                new EmbeddedChannel(connection);
                server.getPlayerList().placeNewPlayer(connection, visitor);
                visitor.setGameMode(GameType.SURVIVAL);
                visitor.teleportTo(target.getX() + .5, target.getY(), target.getZ() + .5);
            }
        }
        var wave = invasion.getWaves().get(0);
        var pass = wave.getMaterializedMembers() == wave.getMembers().size() && live.size() == wave.getMembers().size()
                && (!HANDOFF || (visitor != null && visitor.getStringUUID().equals(invasion.getAmbushTarget())))
                && live.stream().allMatch(m -> m.getTarget() == (HANDOFF ? visitor : player));
        var origin = invasion.getStrategicOrigin();
        if (EMPTY) {
            boolean pending = origin == null && live.isEmpty() && !invasion.getWarningIssued() && !loadedRemote;
            if (!pending || invasion.getDepartureAttempt() >= 3 || tick - dispatch >= 1200)
                finish(server, pending && invasion.getDepartureAttempt() >= 3, "empty attempts=" + invasion.getDepartureAttempt() + " origin=" + origin + " reason=" + invasion.getLastRouteFailure());
            return;
        }
        // An unforced party still waits for a distant march, including on the frontier.
        if (!pass && tick - dispatch < (NATURAL ? 18_000 : 3600)) return;
        var anchor = invasion.getValidatedAnchor();
        double distance = origin == null ? 0 : Math.hypot(origin.getX() - target.getX(), origin.getZ() - target.getZ());
        int band = anchor == null ? 0 : Math.max(Math.abs(anchor.getX() - target.getX()), Math.abs(anchor.getZ() - target.getZ()));
        var path = anchor == null ? List.<BlockPos>of() : VirtualCampaignRouting.INSTANCE.approachTo(invasion.getInvasionId(), new BlockPos(anchor.getX(), anchor.getY(), anchor.getZ()));
        boolean validOrigin = FRONTIER
                ? distance >= 128 && distance <= 511 && invasion.getDepartureAttempt() >= InvasionDirector.DISTANT_ATTEMPTS
                    && prepare.isEmpty() && remote.isEmpty()
                : distance >= 512 && distance <= 768 && remote.contains(new ChunkPos(origin.getX() >> 4, origin.getZ() >> 4));
        boolean proved = validOrigin && band >= 48 && band <= 72 && !loadedRemote
                && !path.isEmpty() && path.get(0).equals(new BlockPos(origin.getX(), origin.getY(), origin.getZ()))
                && path.get(path.size()-1).equals(new BlockPos(anchor.getX(), anchor.getY(), anchor.getZ()));
        if (NATURAL && pass && track.getEligibleTicks() < invasion.getScheduledArrivalEligibleTick()) {
            finish(server, false, "arrived_before_scheduled_travel"); return;
        }
        boolean regional = invasion.getForce() == IncursionForce.Companion.at(level.getSeed(), target.getX(), target.getZ());
        if (pass && proved && regional && RESTART) {
            Files.writeString(CHECKPOINT, checkpoint(invasion, live), java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        finish(server, pass && proved && regional, "natural=" + NATURAL + " dispatch=" + dispatch + " force=" + invasion.getForce()
                + " biome=" + level.getBiome(player.blockPosition()).unwrapKey().orElseThrow().location()
                + " distance=" + distance + " band=" + band + " marks=" + path.size() + " loadedRemote=" + loadedRemote
                + " attempt=" + invasion.getDepartureAttempt() + " target=" + player.blockPosition() + " origin=" + origin
                + " anchor=" + invasion.getValidatedAnchor() + " live=" + live.size() + " planned=" + wave.getMembers().size()
                + " handoff=" + HANDOFF + " reason=" + invasion.getLastRouteFailure());
    }

    // Compare immutable plans (including later waves and crossbow assignments) and actual
    // member identities. Do not require timers, mutable item NBT or positions to stand still.
    private static String checkpoint(InvasionState invasion, List<Mob> live) {
        var members = live.stream().map(m -> InvasionRuntime.INSTANCE.memberId(m) + "=" + m.getStringUUID()
                + ":" + ForgeRegistries.ENTITY_TYPES.getKey(m.getType())
                + ":" + ForgeRegistries.ITEMS.getKey(m.getMainHandItem().getItem())).sorted().toList();
        return invasion.getInvasionId() + " " + invasion.getForce() + " " + invasion.getIntensity()
                + " " + invasion.getStrategicOrigin() + " " + invasion.getDeployment() + " " + invasion.getCurrentWave()
                + "\n" + invasion.getMembers() + "\n" + members;
    }

    private static void verifyRestart(MinecraftServer server, PillagerWorldData data) throws IOException {
        var owner = data.snapshot().getTracks().get(player.getStringUUID());
        if (data.isReadOnly() || owner == null || owner.getInvasion() == null) {
            finish(server, false, "lost_saved_encounter"); return;
        }
        var invasion = owner.getInvasion();
        var live = InvasionRuntime.INSTANCE.liveMembers(server, invasion.getInvasionId());
        if (!live.isEmpty() && live.stream().allMatch(m -> m.getTarget() == player)
                && Files.readString(CHECKPOINT).equals(checkpoint(invasion, live))) {
            finish(server, true, "restart force=" + invasion.getForce() + " live=" + live.size());
        } else if (tick >= 400) {
            finish(server, false, "restart_mismatch " + checkpoint(invasion, live));
        }
    }

    private static void finish(MinecraftServer server, boolean pass, String detail) throws IOException {
        done = true;
        var result = (pass ? "PASS" : "FAIL") + " seed=" + server.overworld().getSeed() + " kind=" + KIND + " tick=" + tick + " " + detail;
        result += " meanIntervalUs=" + totalTicks / Math.max(1, measured) / 1000 + " maxIntervalUs=" + worstTick / 1000
                + " peakUsedMiB=" + (peakHeap >> 20);
        Files.writeString(Path.of(RESUME ? "restart-result.txt" : "result.txt"), result + "\n", java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println(result);
        server.halt(false);
    }

    /** Choose by ground conditions only, never by origin, route or spawn success. */
    private static BlockPos nearestGround(ServerLevel level) {
        var center = level.getSharedSpawnPos();
        for (int r = 0; r <= 64; r++) for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
            int x = center.getX() + dx, z = center.getZ() + dz;
            var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (chunk == null) continue;
            int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
            var feet = new BlockPos(x, y, z);
            var floor = level.getBlockState(feet.below());
            if (floor.is(BlockTags.LOGS) || floor.is(BlockTags.LEAVES) || !floor.isFaceSturdy(level, feet.below(), Direction.UP)) continue;
            if (List.of(feet, feet.above()).stream().allMatch(p -> level.getFluidState(p).isEmpty() && level.getBlockState(p).getCollisionShape(level, p).isEmpty())
                    && floor.getFluidState().isEmpty()) return feet;
        }
        return null;
    }
}
