package com.goodcontent.pillagerscouts.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BoundedTelemetryP2Test {
    private static final Pattern PAIR = Pattern.compile(" +([a-zA-Z0-9_.:-]+)=(\"(?:\\\\.|[^\"\\\\])*\"|[^\"\\s]+)");

    @Test void totalsKeepDottedTuplesAndLongCommonPrefixesSeparate() {
        var sink = new Capture();
        var log = new PlaytestLog("test_mod", sink, () -> 0, new Properties());
        String prefix = "a".repeat(112);
        log.event("a.b", "c", "server", "ok", "d", null);
        log.event("a", "b.c", "server", "ok", "d", null);
        log.event("walls", "build", "server", "ok", prefix + "first", null);
        log.event("walls", "build", "server", "ok", prefix + "second", null);
        log.event("walls", "build", "server", "ok", prefix + "second", null);
        log.reset("server");
        var summary = parse(sink.messages.get(sink.messages.size()-1));
        assertEquals("4", summary.get("keys"));
        assertEquals("a.b", summary.get("count.0.category"));
        assertEquals("b.c", summary.get("count.1.event"));
        assertEquals(prefix + "first", summary.get("count.2.reason"));
        assertEquals(prefix + "second", summary.get("count.3.reason"));
        assertEquals("1", summary.get("count.2.n"));
        assertEquals("2", summary.get("count.3.n"));
    }

    @Test void quotedTruncationLeavesOnlyCompleteFields() {
        var sink = new Capture();
        var log = new PlaytestLog("test_mod", sink, () -> 0, new Properties());
        log.event("walls", "build", "server", "ok", "unit", () ->
                PlaytestLog.fields("earlier", "with \"quoted\" word and \\", "oversized", "space \"slash\\".repeat(1000)));
        var message = sink.messages.get(0);
        assertTrue(message.length() <= PlaytestLog.MAX_RECORD);
        var fields = parse(message);
        assertEquals("true", fields.get("truncated"));
        assertTrue(fields.get("earlier").startsWith("\""));
        assertFalse(fields.containsKey("oversized"));
    }

    @Test void clientLogoutDoesNotOwnTheSharedServerLogWindow() throws Exception {
        var lifecycle = java.nio.file.Path.of("src/main/java/com/goodcontent/pillagerscouts/PlaytestDiagnostics.java");
        assertFalse(java.nio.file.Files.readString(lifecycle).contains("ClientPlayerNetworkEvent"));
        var sink = new Capture();
        var log = new PlaytestLog("test_mod", sink, () -> 0, new Properties());
        log.event("status", "production", "server", "ok", "event", null);
        log.reset("server");
        log.reset("server");
        var summaries = sink.messages.stream().filter(m -> m.contains("event=logging.summary")).toList();
        assertEquals(1, summaries.size());
        assertEquals("server", parse(summaries.get(0)).get("side"));
    }

    private static Map<String, String> parse(String record) {
        assertTrue(record.startsWith("BC_PLAYTEST"));
        var matcher = PAIR.matcher(record);
        var fields = new LinkedHashMap<String, String>();
        int offset = "BC_PLAYTEST".length();
        while (offset < record.length()) {
            assertTrue(matcher.region(offset, record.length()).lookingAt(), "Malformed field at " + offset);
            assertNull(fields.put(matcher.group(1), matcher.group(2)), "Duplicate log field");
            offset = matcher.end();
        }
        return fields;
    }

    private static final class Capture implements PlaytestLog.Sink {
        final List<String> messages = new ArrayList<>();
        public boolean enabled(String category, String level) { return true; }
        public void write(String category, String level, String message) { messages.add(message); }
    }
}
