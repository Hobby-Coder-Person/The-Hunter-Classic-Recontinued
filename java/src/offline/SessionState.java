package offline;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Durable state between offline sessions: where you stood, what time it was,
 * and what the session added up to.
 *
 * This is deliberately narrow. Every field here is one the real client either
 * sends or is sent, observed in a capture - nothing is invented, and nothing
 * is inferred from a `200 {"err":0}`:
 *
 *   heartbeat  -> xpos, ypos, zpos, time_of_day, weather, pose   (every ~20 s)
 *   disconnect -> animals_killed, animals_spotted, animals_tracked,
 *                 distance_travelled, shots_fired, shots_hit     (once, at exit)
 *   connect    <- expedition.x/y/z, expedition.start_time, expedition.weather
 *
 * The round trip was verified on the offline session of 22 September 2026: the
 * snapshot's `expedition.x/y/z` was -3885/323/-7707 and the first heartbeat
 * reported exactly those coordinates; `start_time` 540 came back as
 * `time_of_day` 544 then 548. So what the emulator puts in `expedition` is
 * where the player appears, and what the heartbeat carries is where they are.
 * That is the whole mechanism.
 *
 * Positions are stored per lodge. Dropping a position recorded on one reserve
 * into another reserve's world would put the player inside terrain, so a
 * stored position is only ever restored to the lodge it was recorded at.
 *
 * What this does NOT do: inventory, ammunition, harvests or progression. Those
 * travel on channels this class has no evidence for, and guessing at them is
 * how a save system quietly corrupts a profile. See DEVELOPMENT.md item 2.
 */
final class SessionState {
    static final String FILE = "session-state.json";

    private final File file;
    private final Map<String, Object> root;
    private boolean dirty;

    /** Longest plausible gap between heartbeats before a session counts as new. */
    private static final long SESSION_GAP_MS = 5 * 60 * 1000L;

    SessionState(File dataDir) {
        this.file = new File(dataDir, FILE);
        Map<String, Object> loaded = null;
        try {
            if (file.isFile()) {
                Object parsed = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                if (parsed instanceof Map) loaded = Mods.object(parsed);
            }
        } catch (Exception unreadable) {
            // A corrupt state file must never stop the game starting; the worst
            // case is that this session begins at the snapshot's own position.
            loaded = null;
        }
        this.root = loaded != null ? loaded : new LinkedHashMap<String, Object>();
        if (!(root.get("lodges") instanceof Map)) root.put("lodges", new LinkedHashMap<String, Object>());
        if (!(root.get("totals") instanceof Map)) root.put("totals", new LinkedHashMap<String, Object>());
    }

    // ------------------------------------------------------------ recording

    /** Record position, time and weather from a heartbeat body. */
    synchronized void observeHeartbeat(String lodge, byte[] body) {
        Map<String, Object> hb = parse(body);
        if (hb == null || lodge == null) return;
        Map<String, Object> at = lodge(lodge);
        copyNumber(hb, at, "xpos", "x");
        copyNumber(hb, at, "ypos", "y");
        copyNumber(hb, at, "zpos", "z");
        copyNumber(hb, at, "time_of_day", "time_of_day");
        copyNumber(hb, at, "weather", "weather");
        copyNumber(hb, at, "pose", "pose");
        at.put("updated", java.time.Instant.now().toString());
        dirty = true;
        save();
    }

    /**
     * Accumulate the session summary the client sends as it leaves.
     *
     * These are per-session counters, so they are added to a running total
     * rather than replacing one. They are recorded, not fed back: no observed
     * connect field is known to carry them, and writing a guess into
     * `user_stats` would corrupt a real profile.
     */
    synchronized void observeDisconnect(byte[] body) {
        Map<String, Object> stats = parse(body);
        if (stats == null) return;
        Map<String, Object> totals = Mods.object(root.get("totals"));
        for (String key : new String[] { "animals_killed", "animals_spotted", "animals_tracked",
                "distance_travelled", "shots_fired", "shots_hit" }) {
            Long add = asLong(stats.get(key));
            if (add == null) continue;
            Long had = asLong(totals.get(key));
            totals.put(key, Long.valueOf((had == null ? 0L : had.longValue()) + add.longValue()));
        }
        Long sessions = asLong(root.get("sessions"));
        root.put("sessions", Long.valueOf((sessions == null ? 0L : sessions.longValue()) + 1L));
        root.put("last_disconnect", java.time.Instant.now().toString());
        dirty = true;
        save();
    }

    // ------------------------------------------------------------- applying

    /**
     * Put the stored position back into a connect snapshot.
     *
     * Returns the snapshot unchanged if there is nothing stored for this
     * lodge, if it cannot be parsed, or if the stored entry is missing a
     * coordinate - a half-applied position is worse than none.
     */
    synchronized byte[] applyTo(byte[] snapshot) {
        try {
            Object parsed = Json.parse(new String(snapshot, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map)) return snapshot;
            Map<String, Object> doc = Mods.object(parsed);
            Object expObj = doc.get("expedition");
            if (!(expObj instanceof Map)) return snapshot;
            Map<String, Object> exp = Mods.object(expObj);

            String lodge = String.valueOf(exp.get("lodge"));
            Object storedObj = Mods.object(root.get("lodges")).get(lodge);
            if (!(storedObj instanceof Map)) return snapshot;
            Map<String, Object> stored = Mods.object(storedObj);
            if (asLong(stored.get("x")) == null || asLong(stored.get("y")) == null
                    || asLong(stored.get("z")) == null) return snapshot;

            exp.put("x", stored.get("x"));
            exp.put("y", stored.get("y"));
            exp.put("z", stored.get("z"));
            if (asLong(stored.get("time_of_day")) != null) exp.put("start_time", stored.get("time_of_day"));
            if (asLong(stored.get("weather")) != null) exp.put("weather", stored.get("weather"));
            return Json.write(doc, 0).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException malformed) {
            return snapshot;
        }
    }

    /** The lodge id in a snapshot, or null. Used to key a heartbeat's position. */
    static String lodgeOf(byte[] snapshot) {
        try {
            Object parsed = Json.parse(new String(snapshot, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map)) return null;
            Object exp = Mods.object(parsed).get("expedition");
            if (!(exp instanceof Map)) return null;
            Object lodge = Mods.object(exp).get("lodge");
            return lodge == null ? null : String.valueOf(lodge);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** A one-line description for the log, or null when nothing is stored. */
    synchronized String describe(String lodge) {
        Object storedObj = lodge == null ? null : Mods.object(root.get("lodges")).get(lodge);
        if (!(storedObj instanceof Map)) return null;
        Map<String, Object> s = Mods.object(storedObj);
        if (asLong(s.get("x")) == null) return null;
        return "resuming at lodge " + lodge + " position " + s.get("x") + "," + s.get("y") + "," + s.get("z")
                + (asLong(s.get("time_of_day")) != null ? " time " + s.get("time_of_day") : "");
    }

    /** Forget everything, so the next session starts at the snapshot's own position. */
    synchronized void reset() {
        root.put("lodges", new LinkedHashMap<String, Object>());
        root.put("totals", new LinkedHashMap<String, Object>());
        root.remove("sessions");
        dirty = true;
        save();
    }

    synchronized Map<String, Object> totals() {
        return new LinkedHashMap<String, Object>(Mods.object(root.get("totals")));
    }

    // -------------------------------------------------------------- helpers

    private Map<String, Object> lodge(String lodge) {
        Map<String, Object> lodges = Mods.object(root.get("lodges"));
        Object at = lodges.get(lodge);
        if (!(at instanceof Map)) {
            at = new LinkedHashMap<String, Object>();
            lodges.put(lodge, at);
        }
        return Mods.object(at);
    }

    private void save() {
        if (!dirty) return;
        try {
            root.put("schemaVersion", Long.valueOf(1L));
            Preservation.atomic(file, Json.write(root, 1).getBytes(StandardCharsets.UTF_8));
            dirty = false;
        } catch (Exception unwritable) {
            // Keep playing. Losing a resume point is not worth ending a session.
        }
    }

    private static Map<String, Object> parse(byte[] body) {
        if (body == null || body.length == 0) return null;
        try {
            Object parsed = Json.parse(new String(body, StandardCharsets.UTF_8));
            return parsed instanceof Map ? Mods.object(parsed) : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static void copyNumber(Map<String, Object> from, Map<String, Object> to, String src, String dst) {
        Long value = asLong(from.get(src));
        if (value != null) to.put(dst, value);
    }

    /** Coordinates arrive as whole numbers in every capture; anything else is ignored. */
    private static Long asLong(Object value) {
        if (value instanceof Long) return (Long) value;
        if (value instanceof Integer) return Long.valueOf(((Integer) value).longValue());
        if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (d == Math.rint(d) && !Double.isInfinite(d)) return Long.valueOf((long) d);
        }
        return null;
    }

    /** Unused today; kept so the gap rule has one definition if it is needed. */
    static boolean sameSession(long previousMs, long nowMs) {
        return nowMs - previousMs < SESSION_GAP_MS;
    }

    static List<String> statKeys() {
        return java.util.Arrays.asList("animals_killed", "animals_spotted", "animals_tracked",
                "distance_travelled", "shots_fired", "shots_hit");
    }
}
