package com.goodcontent.pillagerscouts.diagnostics;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public final class FeatureTelemetryTest {
    @Test public void nativeOutcomeIsNotMisreportedOrExpandedIntoPrivatePayload() {
        List<String> records = new ArrayList<>();
        PlaytestLog log = new PlaytestLog("pillager_scouts", new PlaytestLog.Sink() {
            public boolean enabled(String category, String level) { return true; }
            public void write(String category, String level, String message) { records.add(message); }
        }, () -> 0L, new Properties());
        String player = "76a5c777-7950-4b31-a739-3cba4bca22eb";
        String invasion = "assault:" + player + ":147";
        String effect = invasion + ":wave:2:packet:4";
        FeatureTelemetry.packet(log, invasion, 2, 4, effect);
        if (records.size() != 1 || !records.get(0).contains("result=inserted reason=native_insertion")
                || records.get(0).contains("subject=") || records.get(0).contains("pos=")
                || records.get(0).contains("player=") || records.get(0).contains("payload=")
                || records.get(0).contains(player) || !records.get(0).contains("invasion=operation-1")
                || !records.get(0).contains("effect=effect-2")) {
            throw new AssertionError(records.toString());
        }
        FeatureTelemetry.rejected(log, PlaytestLog.Context.server("minecraft:overworld", 42), invasion, 2, effect, "no_virtual_route");
        if (records.size() != 2 || !records.get(1).contains("result=rejected reason=no_virtual_route")
                || !records.get(1).contains("invasion=operation-1") || !records.get(1).contains("wave=2")
                || !records.get(1).contains("effect=effect-2") || !records.get(1).contains("tick=42")
                || records.get(1).contains(player)
                || !records.get(1).contains("dimension=minecraft:overworld")
                || records.get(1).contains("player=") || records.get(1).contains("payload=") || records.get(1).contains("seed=")) {
            throw new AssertionError(records.toString());
        }
    }
    public static void main(String[] args) { new FeatureTelemetryTest().nativeOutcomeIsNotMisreportedOrExpandedIntoPrivatePayload(); }
}
