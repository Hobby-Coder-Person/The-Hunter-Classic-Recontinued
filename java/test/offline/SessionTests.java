package offline;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;

/**
 * Regression tests for between-session state.
 *
 * The shapes here are the ones captured from the real client on 22 September
 * 2026 - a heartbeat carrying xpos/ypos/zpos/time_of_day/weather, a disconnect
 * carrying the session counters, and a snapshot whose expedition block is
 * where the player appears. Everything runs on synthetic copies of those; no
 * game, no network and no real profile is involved.
 */
public final class SessionTests {
    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("hunter-session-tests-");
        int passed = 0;
        try {
            passed += recordsAndRestores(temp);
            passed += refusesAnotherLodge(temp);
            passed += accumulatesStats(temp);
            passed += survivesBadInput(temp);
            System.out.println("PASS: " + passed + " session-state regression groups");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(temp)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
            }
        }
    }

    /** The verified round trip: heartbeat position comes back in expedition. */
    private static int recordsAndRestores(Path temp) throws Exception {
        File data = dir(temp, "round-trip");
        byte[] snap = snapshot(900, -3885, 323, -7707, 540, 0);
        check("900".equals(SessionState.lodgeOf(snap)), "Lodge not read from the snapshot");

        SessionState state = new SessionState(data);
        check(state.describe("900") == null, "Described a position before any heartbeat");
        check(java.util.Arrays.equals(snap, state.applyTo(snap)), "Snapshot altered with nothing stored");

        state.observeHeartbeat("900", heartbeat(-4043, 423, -7594, 548, 2));
        check(state.describe("900") != null, "Heartbeat position not recorded");

        byte[] applied = state.applyTo(snap);
        Map<String,Object> exp = expedition(applied);
        check(num(exp.get("x")) == -4043 && num(exp.get("y")) == 423 && num(exp.get("z")) == -7594,
                "Position not restored into expedition: " + exp);
        check(num(exp.get("start_time")) == 548, "time_of_day not restored as start_time: " + exp);
        check(num(exp.get("weather")) == 2, "Weather not restored: " + exp);
        // Everything else in the snapshot has to survive the rewrite untouched.
        check(num(exp.get("lodge")) == 900 && num(exp.get("dir_x")) == -816,
                "Unrelated expedition fields lost: " + exp);
        check(Mods.object(Json.parse(new String(applied, StandardCharsets.UTF_8))).get("account") != null,
                "Unrelated top-level blocks lost from the snapshot");

        // The state has to survive a restart, which is the entire point.
        SessionState reloaded = new SessionState(data);
        Map<String,Object> again = expedition(reloaded.applyTo(snap));
        check(num(again.get("x")) == -4043, "Position not persisted across a restart");

        reloaded.reset();
        check(java.util.Arrays.equals(snap, new SessionState(data).applyTo(snap)),
                "reset() did not return the player to the snapshot's own position");
        return 1;
    }

    /**
     * A position recorded on one reserve must never be applied to another.
     * Restoring it would drop the player into terrain somewhere else entirely.
     */
    private static int refusesAnotherLodge(Path temp) throws Exception {
        File data = dir(temp, "wrong-lodge");
        SessionState state = new SessionState(data);
        state.observeHeartbeat("900", heartbeat(-4043, 423, -7594, 548, 0));

        byte[] elsewhere = snapshot(1, 5000, 100, 6000, 300, 0);
        check(java.util.Arrays.equals(elsewhere, state.applyTo(elsewhere)),
                "A position from lodge 900 was applied to lodge 1");
        check(state.describe("1") == null, "Claimed a stored position for a lodge never visited");

        // ...and the right lodge still works, so the guard is not just refusing everything.
        byte[] home = snapshot(900, -3885, 323, -7707, 540, 0);
        check(num(expedition(state.applyTo(home)).get("x")) == -4043, "Correct lodge no longer restores");
        return 1;
    }

    /** Disconnect counters are per session, so they add up rather than replace. */
    private static int accumulatesStats(Path temp) throws Exception {
        File data = dir(temp, "stats");
        SessionState state = new SessionState(data);
        state.observeDisconnect(disconnect(2, 5, 3, 480, 9, 4));
        state.observeDisconnect(disconnect(1, 2, 0, 1000, 3, 1));

        Map<String,Object> totals = new SessionState(data).totals();
        check(num(totals.get("animals_killed")) == 3, "Kills not accumulated: " + totals);
        check(num(totals.get("distance_travelled")) == 1480, "Distance not accumulated: " + totals);
        check(num(totals.get("shots_fired")) == 12 && num(totals.get("shots_hit")) == 5,
                "Shot counters not accumulated: " + totals);

        // Recorded only. No observed connect field carries these back, so writing
        // a guess into the served profile would be inventing protocol.
        byte[] snap = snapshot(900, -3885, 323, -7707, 540, 0);
        check(java.util.Arrays.equals(snap, state.applyTo(snap)),
                "Session statistics were written back into the snapshot");
        return 1;
    }

    /** Nothing here may stop a session starting, whatever it is handed. */
    private static int survivesBadInput(Path temp) throws Exception {
        File data = dir(temp, "bad-input");
        byte[] snap = snapshot(900, -3885, 323, -7707, 540, 0);

        SessionState state = new SessionState(data);
        state.observeHeartbeat("900", "{not json".getBytes(StandardCharsets.UTF_8));
        state.observeHeartbeat("900", new byte[0]);
        state.observeHeartbeat(null, heartbeat(1, 2, 3, 4, 0));
        state.observeDisconnect("[]".getBytes(StandardCharsets.UTF_8));
        check(java.util.Arrays.equals(snap, state.applyTo(snap)), "Garbage input produced a stored position");

        // A heartbeat missing a coordinate must not half-apply.
        state.observeHeartbeat("900", "{\"xpos\":10,\"time_of_day\":600}".getBytes(StandardCharsets.UTF_8));
        check(java.util.Arrays.equals(snap, state.applyTo(snap)),
                "A position with no y/z was applied anyway");

        // A corrupt state file on disk must be survivable, not fatal.
        Files.write(new File(data, SessionState.FILE).toPath(), "{ truncated".getBytes(StandardCharsets.UTF_8));
        SessionState recovered = new SessionState(data);
        check(java.util.Arrays.equals(snap, recovered.applyTo(snap)), "Corrupt state file was trusted");
        recovered.observeHeartbeat("900", heartbeat(7, 8, 9, 100, 0));
        check(num(expedition(recovered.applyTo(snap)).get("x")) == 7, "Could not recover after a corrupt file");

        // Snapshots the emulator cannot parse are passed through untouched.
        byte[] junk = "not a snapshot".getBytes(StandardCharsets.UTF_8);
        check(java.util.Arrays.equals(junk, recovered.applyTo(junk)), "Unparseable snapshot was rewritten");
        check(SessionState.lodgeOf(junk) == null, "Invented a lodge for an unparseable snapshot");
        return 1;
    }

    // ------------------------------------------------------------- fixtures

    /** The captured shape, trimmed to what this class touches plus a bystander. */
    private static byte[] snapshot(int lodge, int x, int y, int z, int startTime, int weather) {
        return ("{\"account\":{\"handle\":\"hunter_test\"},"
                + "\"expedition\":{\"dir_x\":-816,\"dir_y\":0,\"dir_z\":-572,\"disruptive\":0,"
                + "\"end_time\":0,\"expedition_id\":28361277,\"lodge\":" + lodge + ",\"mode\":0,"
                + "\"start_time\":" + startTime + ",\"tutorial\":-1,\"tutorial_data\":[],"
                + "\"weather\":" + weather + ",\"x\":" + x + ",\"y\":" + y + ",\"z\":" + z + "},"
                + "\"err\":0}").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] heartbeat(int x, int y, int z, int timeOfDay, int weather) {
        return ("{\"ping_to_host\":0,\"player_positions\":[{\"handle\":\"hunter_test\",\"x\":" + x
                + ",\"y\":" + y + ",\"z\":" + z + "}],\"pose\":0,\"time_of_day\":" + timeOfDay
                + ",\"weather\":" + weather + ",\"xpos\":" + x + ",\"ypos\":" + y + ",\"zpos\":" + z + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] disconnect(int killed, int spotted, int tracked, int distance, int fired, int hit) {
        return ("{\"animals_killed\":" + killed + ",\"animals_spotted\":" + spotted
                + ",\"animals_tracked\":" + tracked + ",\"distance_travelled\":" + distance
                + ",\"shots_fired\":" + fired + ",\"shots_hit\":" + hit + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String,Object> expedition(byte[] snapshot) {
        return Mods.object(Mods.object(Json.parse(new String(snapshot, StandardCharsets.UTF_8))).get("expedition"));
    }

    private static long num(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : Long.MIN_VALUE;
    }

    private static File dir(Path temp, String name) throws Exception {
        File d = temp.resolve(name).toFile();
        Files.createDirectories(d.toPath());
        return d;
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
