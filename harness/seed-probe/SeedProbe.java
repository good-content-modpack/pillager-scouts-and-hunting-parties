package com.goodcontent.pillagerscouts.probe;

import com.goodcontent.pillagerscouts.core.BlockPoint;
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

    @SubscribeEvent
    public static void tick(TickEvent.ServerTickEvent event) throws IOException {
        if (event.phase != TickEvent.Phase.END || done) return;
        var server = event.getServer();
        var level = server.overworld();
        var data = PillagerWorldData.Companion.get(server);
        ++tick;
        if (tick == 3) {
            var profile = new GameProfile(UUID.nameUUIDFromBytes("SeedProbe".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "SeedProbe");
            player = new ServerPlayer(server, level, profile);
            var connection = new Connection(PacketFlow.SERVERBOUND);
            new EmbeddedChannel(connection);
            server.getPlayerList().placeNewPlayer(connection, player);
            player.setGameMode(GameType.SURVIVAL);
        }
        if (tick == 25) {
            var ground = nearestGround(level);
            if (ground == null) { finish(server, false, "no_ground_fixture"); return; }
            player.teleportTo(ground.getX() + .5, ground.getY(), ground.getZ() + .5);
        }
        if (tick == 60) {
            var target = new BlockPoint("minecraft:overworld", player.getBlockX(), player.getBlockY(), player.getBlockZ());
            // Accelerate only the regional-presence prerequisite and dispatch timer.
            for (int i = 0; i < 36000; i++) data.recordPresence(player.getStringUUID(), target);
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "pillager_scouts force " + KIND + " SeedProbe");
        }
        if (tick < 60 || tick % 10 != 0) return;
        var track = data.snapshot().getTracks().get(player.getStringUUID());
        var invasion = track == null ? null : track.getInvasion();
        if (invasion == null || !invasion.getKind().name().equalsIgnoreCase(KIND)) {
            finish(server, false, "dispatch_failed"); return;
        }
        var live = InvasionRuntime.INSTANCE.liveMembers(server, invasion.getInvasionId());
        var wave = invasion.getWaves().get(0);
        var pass = wave.getMaterializedMembers() == wave.getMembers().size() && live.size() == wave.getMembers().size()
                && live.stream().allMatch(m -> m.getTarget() == player);
        if (pass || tick >= 1260) finish(server, pass, "target=" + player.blockPosition() + " origin=" + invasion.getStrategicOrigin()
                + " anchor=" + invasion.getValidatedAnchor() + " live=" + live.size() + " planned=" + wave.getMembers().size()
                + " reason=" + invasion.getLastRouteFailure());
    }

    private static void finish(MinecraftServer server, boolean pass, String detail) throws IOException {
        done = true;
        var result = (pass ? "PASS" : "FAIL") + " seed=" + server.overworld().getSeed() + " kind=" + KIND + " tick=" + tick + " " + detail;
        Files.writeString(Path.of("result.txt"), result + "\n");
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
