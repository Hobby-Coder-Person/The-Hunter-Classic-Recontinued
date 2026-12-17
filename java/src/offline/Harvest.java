package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Harvesting the reserves, while the official servers are still up.
 *
 * A connect snapshot only ever carries the reserve you were standing on: its
 * populations, its map locations, its spawn table. Every other reserve loads
 * as an empty map. There is exactly one way to fix that and it expires on
 * 11 November 2026 - go to each reserve online, let the real server send that
 * reserve's data, and keep it.
 *
 * This class does the keeping. One file per reserve under data\reserves\,
 * each holding the blocks that differ per reserve, and a merge that swaps the
 * right one into the served snapshot when you pick a reserve to play.
 */
public final class Harvest {

    /** The snapshot blocks that are per-reserve rather than per-account. */
    static final String[] PER_RESERVE = { "populations", "locations", "spawn", "expedition" };

    private Harvest() { }

    public static File reservesDir(File dataDir) {
        return new File(dataDir, "reserves");
    }

    public static File packFor(File dataDir, int reserve) {
        return new File(reservesDir(dataDir), "reserve_" + reserve + ".json");
    }

    // -------------------------------------------------------------- capture

    /**
     * Take whatever reserve the game last downloaded and file it.
     *
     * Reads the game's own cache rather than anything of ours, so it works
     * after an ordinary online session: travel to a reserve, quit, press the
     * button.
     *
     * @return a description of what was filed
     */
    public static String captureCurrent(File gameDir, File dataDir) throws IOException {
        File src = new File(gameDir, EmuServer.SNAPSHOT);
        return captureSnapshot(src,dataDir);
    }

    /** Capture an explicitly supplied, validated live connect response or cached snapshot. */
    public static String captureSnapshot(File src, File dataDir) throws IOException {
        if (!src.isFile()) {
            throw new IOException("the game has no cached profile at\n" + src
                    + "\n\nPlay online once, reach the reserve, then quit.");
        }
        Object root = Json.parse(new String(Files.readAllBytes(src.toPath()),
                StandardCharsets.UTF_8));
        if (!(root instanceof Map)) throw new IOException("unexpected snapshot structure");
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) root;

        int reserve = reserveOf(d);
        if (reserve < 0) {
            throw new IOException("could not tell which reserve this snapshot is from"
                    + " (no expedition.lodge and no populations).");
        }

        Map<String, Object> pack = new LinkedHashMap<String, Object>();
        pack.put("reserve", Long.valueOf(reserve));
        pack.put("reserveName", Reserves.RESERVE_NAMES[reserve]);
        pack.put("lodge", Long.valueOf(lodgeOf(d, reserve)));
        pack.put("capturedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        pack.put("sourceBytes", Long.valueOf(src.length()));
        int blocks = 0;
        for (String key : PER_RESERVE) {
            Object v = d.get(key);
            if (v != null) { pack.put(key, v); blocks++; }
        }

        File dir = reservesDir(dataDir);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File out = packFor(dataDir, reserve);
        if (out.isFile()) {
            Files.copy(out.toPath(), new File(dir, out.getName() + ".bak").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        Files.write(out.toPath(), Json.write(pack, 1).getBytes(StandardCharsets.UTF_8));

        int pops = countPopulations(d);
        return Reserves.RESERVE_NAMES[reserve] + " (reserve " + reserve + "): "
                + blocks + " blocks, " + pops + " populations -> " + out.getName();
    }

    /** Engine reserve id for a snapshot, from its lodge or its populations. */
    static int reserveOf(Map<String, Object> d) {
        Object exp = d.get("expedition");
        if (exp instanceof Map) {
            Object lodge = ((Map<?, ?>) exp).get("lodge");
            if (lodge instanceof Number) {
                int r = ((Number) lodge).intValue() / 100;
                if (r >= 0 && r < Reserves.count()) return r;
            }
        }
        Object pops = d.get("populations");
        if (pops instanceof List) {
            for (Object o : (List<?>) pops) {
                if (!(o instanceof Map)) continue;
                Object r = ((Map<?, ?>) o).get("reserve");
                if (r instanceof Number) {
                    int engine = ((Number) r).intValue() - 1;
                    if (engine >= 0 && engine < Reserves.count()) return engine;
                }
            }
        }
        return -1;
    }

    /** Preserve a secondary lodge together with its captured spawn coordinates. */
    static int lodgeOf(Map<String, Object> d, int reserve) {
        Object exp = d.get("expedition");
        if (exp instanceof Map) {
            Object lodge = ((Map<?, ?>) exp).get("lodge");
            if (lodge instanceof Number) {
                long id = ((Number) lodge).longValue();
                if (id >= 0 && id / 100 == reserve && ((Number) lodge).doubleValue() == id) return (int) id;
            }
        }
        return Reserves.lodgeFor(reserve);
    }

    public static String startLabel(File dataDir, int reserve) {
        try {
            Map<String,Object> pack = Mods.object(Json.parse(new String(Files.readAllBytes(packFor(dataDir,reserve).toPath()), StandardCharsets.UTF_8)));
            if (reserveOf(pack) != reserve) return Reserves.label(reserve);
            int lodge = lodgeOf(pack, reserve);
            String name = lodge == Reserves.lodgeFor(reserve) ? Reserves.LODGE_NAMES[reserve]
                    : lodge == 1 ? "South Cliff Lodge" : "captured lodge " + lodge;
            return Reserves.RESERVE_NAMES[reserve] + " - " + name + " (saved world)";
        } catch (IOException | RuntimeException e) { return Reserves.label(reserve); }
    }

    private static int countPopulations(Map<String, Object> d) {
        Object pops = d.get("populations");
        return (pops instanceof List) ? ((List<?>) pops).size() : 0;
    }

    // --------------------------------------------------------------- status

    /** reserve id -> one-line description, for everything captured so far. */
    public static Map<Integer, String> captured(File dataDir) {
        Map<Integer, String> out = new TreeMap<Integer, String>();
        File dir = reservesDir(dataDir);
        File[] files = dir.listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.getName().startsWith("reserve_") || !f.getName().endsWith(".json")) continue;
            try {
                Object root = Json.parse(new String(Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8));
                if (!(root instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) root;
                Object r = m.get("reserve");
                if (!(r instanceof Number)) continue;
                int id = ((Number) r).intValue();
                Object pops = m.get("populations");
                int n = (pops instanceof List) ? ((List<?>) pops).size() : 0;
                out.put(Integer.valueOf(id), n + " populations, captured "
                        + String.valueOf(m.get("capturedAt")));
            } catch (RuntimeException | IOException ignore) { }
        }
        return out;
    }

    // ---------------------------------------------------------------- merge

    /**
     * Swap a captured reserve's blocks into the snapshot document.
     *
     * Called from the Unlocker while it is building the served file, so the
     * reserve you pick brings its own animals, map locations and spawn table
     * with it instead of loading an empty map.
     *
     * @return a description, or null when nothing was captured for that reserve
     */
    @SuppressWarnings("unchecked")
    public static String applyReserve(Map<String, Object> d, File dataDir, int reserve) {
        File pack = packFor(dataDir, reserve);
        if (!pack.isFile()) return null;
        try {
            Object root = Json.parse(new String(Files.readAllBytes(pack.toPath()),
                    StandardCharsets.UTF_8));
            if (!(root instanceof Map)) return null;
            Map<String, Object> p = (Map<String, Object>) root;
            if (reserveOf(p) != reserve) return null;
            List<String> swapped = new ArrayList<String>();
            for (String key : PER_RESERVE) {
                Object v = p.get(key);
                if (v == null) continue;
                if (key.equals("expedition")) {
                    // The UI selects a reserve, not a lodge. Keep the captured
                    // lodge and position together (South Cliff is lodge 1, not 0).
                    if (v instanceof Map) {
                        ((Map<String, Object>) v).put("lodge",
                                Long.valueOf(lodgeOf(p, reserve)));
                    }
                }
                d.put(key, v);
                swapped.add(key);
            }
            if (swapped.isEmpty()) return null;
            return "loaded " + Reserves.RESERVE_NAMES[reserve] + " data ("
                    + String.join(", ", swapped) + ")";
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ automation

    /** Progress callback for the automated run. */
    public interface Progress {
        void onStep(String line);
        boolean cancelled();
    }

    /**
     * Drive the game once per reserve: point auto_connect.json at it, launch,
     * wait for the netlog to say the reserve loaded, file the result, close.
     *
     * This needs the REAL servers, so the hosts redirect must be off. It uses
     * the client's own auto_connect mechanism (PROTOCOL.md section 3) with
     * server_env "live". If the live API declines dev_start, the game will
     * not reach a reserve and each step times out - in that case fall back to
     * travelling there yourself and pressing "Capture current reserve".
     *
     * @return how many reserves were captured
     */
    public static int runAll(File gameExe, File dataDir, int[] reserves,
                             int perReserveSeconds, Progress progress) {
        File gameDir = gameExe.getParentFile();
        int captured = 0;
        for (int reserve : reserves) {
            if (progress.cancelled()) break;
            progress.onStep("--- " + Reserves.RESERVE_NAMES[reserve]
                    + " (reserve " + reserve + ") ---");
            try {
                clearCaches(gameDir, progress);
                writeAutoConnect(gameDir, reserve);
                long startedAt = System.currentTimeMillis();
                launch(gameExe, progress);

                boolean loaded = waitForReserve(gameDir, reserve, startedAt,
                        perReserveSeconds, progress);
                if (loaded) {
                    // the caches are written as the client receives them; give
                    // the last of them a moment to land
                    sleep(4000);
                    progress.onStep("  " + captureCurrent(gameDir, dataDir));
                    captured++;
                } else {
                    progress.onStep("  timed out - the game never reported loading reserve "
                            + reserve);
                }
            } catch (IOException e) {
                progress.onStep("  failed: " + e.getMessage());
            } finally {
                closeGame(progress);
                sleep(3000);
            }
        }
        return captured;
    }

    private static void clearCaches(File gameDir, Progress progress) {
        File[] files = gameDir.listFiles();
        if (files == null) return;
        int n = 0;
        for (File f : files) {
            String name = f.getName();
            if (name.startsWith("json_") && name.endsWith(".json")) {
                if (f.delete()) n++;
            }
        }
        File jwt = new File(gameDir, "jwt.json");
        if (jwt.isFile() && jwt.delete()) n++;
        progress.onStep("  cleared " + n + " cached json files so the download is fresh");
    }

    static void writeAutoConnect(File gameDir, int reserve) throws IOException {
        Reserves.writeAutoConnect(gameDir, reserve, false);   // false = live servers
    }

    private static void launch(File gameExe, Progress progress) throws IOException {
        new ProcessBuilder("cmd", "/c", "start", "", "\"" + gameExe.getAbsolutePath() + "\"",
                "\"/auto_connect\"", "\"/steam\"")
                .directory(gameExe.getParentFile())
                .start();
        progress.onStep("  launched with /auto_connect");
    }

    /** Watch the netlogs this launch writes for "Loading reserve N". */
    private static boolean waitForReserve(File gameDir, int reserve, long startedAt,
                                          int seconds, Progress progress) {
        String want = "Loading reserve " + reserve;
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (progress.cancelled()) return false;
            File[] logs = gameDir.listFiles((d, n) -> n.toLowerCase().endsWith(".netlog"));
            if (logs != null) {
                for (File log : logs) {
                    if (log.lastModified() + 5000 < startedAt) continue;
                    try {
                        String text = new String(Files.readAllBytes(log.toPath()),
                                StandardCharsets.ISO_8859_1);
                        if (text.contains(want)) {
                            progress.onStep("  reserve " + reserve + " loaded");
                            return true;
                        }
                    } catch (IOException ignore) { }
                }
            }
            sleep(2000);
        }
        return false;
    }

    static void closeGame(Progress progress) {
        // ask nicely first; the client flushes its json caches on a clean exit
        Setup.exec(8000, "taskkill", "/IM", "theHunter.exe");
        sleep(4000);
        String still = Setup.exec(5000, "tasklist", "/FI", "IMAGENAME eq theHunter.exe", "/NH");
        if (still != null && still.toLowerCase().contains("thehunter.exe")) {
            Setup.exec(8000, "taskkill", "/IM", "theHunter.exe", "/F");
            progress.onStep("  had to force-close the game");
        } else {
            progress.onStep("  game closed");
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
