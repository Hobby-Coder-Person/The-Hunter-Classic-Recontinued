package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Reserve selection, and the auto_connect.json the client can start from.
 *
 * See PROTOCOL.md section 3. The client itself reads a small JSON file naming
 * the reserve to load and which environment to run as - including its own
 * "local" environment, where the in-game UI stops calling the server at all.
 *
 * None of this is invented: the field names, the reserve*100 lodge rule and
 * the server_env fallthrough were read out of theHunter.exe. What is NOT yet
 * verified is that a modern install still honours it end to end, which is why
 * the tool offers it as a choice and not as the default.
 */
public final class Reserves {

    /**
     * reserve id -> reserve name, read out of the in-game UI bundle's own
     * table ({name:"Whitehart Island",img:"reserve_0"}, ...). These are the
     * names players use; LODGE_NAMES below are the buildings on them.
     */
    public static final String[] RESERVE_NAMES = {
            "Whitehart Island",
            "Logger's Point",
            "Settler Creeks",
            "Redfeather Falls",
            "Hirschfelden",
            "Hemmeldal",
            "Rougarou Bayou",
            "Val-Des-Bois",
            "Bushrangers Run",
            "Whiterime Ridge",
            "Timbergold Trails",
            "Piccabeen Bay",
    };

    /** reserve id -> main lodge name (lodge id is always reserve * 100). */
    public static final String[] LODGE_NAMES = {
            "The Causeway",
            "Field Lodge",
            "Highland Lodge",
            "Trapper's Rest Lodge",
            "Rittersteinhütte",
            "Drängstorp",
            "Whispering Woods Lodge",
            "Maison du Néant",
            "Copper Hills",
            "Afterland Lodge",
            "Everfall Lodge",
            "Cicada Cove",
    };

    private Reserves() { }

    public static int count() { return LODGE_NAMES.length; }

    public static int lodgeFor(int reserve) { return reserve * 100; }

    public static String label(int reserve) {
        return RESERVE_NAMES[reserve] + "  -  " + LODGE_NAMES[reserve]
                + " (reserve " + reserve + ", lodge " + lodgeFor(reserve) + ")";
    }

    /** Which reserve a snapshot currently starts on, or -1 if it cannot be read. */
    public static int reserveOf(File snapshot) {
        try {
            String s = new String(Files.readAllBytes(snapshot.toPath()), StandardCharsets.UTF_8);
            int i = s.indexOf("\"expedition\"");
            if (i < 0) return -1;
            int j = s.indexOf("\"lodge\"", i);
            if (j < 0) return -1;
            int k = j + 7;
            while (k < s.length() && !Character.isDigit(s.charAt(k)) && s.charAt(k) != '-') k++;
            int e = k;
            while (e < s.length() && Character.isDigit(s.charAt(e))) e++;
            int lodge = Integer.parseInt(s.substring(k, e));
            int reserve = lodge / 100;
            return (reserve >= 0 && reserve < count()) ? reserve : -1;
        } catch (RuntimeException | IOException e) {
            return -1;
        }
    }

    /**
     * Which reserves this snapshot actually carries animal populations for.
     *
     * A snapshot only ever contains the populations of the reserve you were
     * standing on when you captured it (plus the dog breeds, at reserve -1).
     * Point the expedition at any other reserve and the map loads, but nothing
     * lives there. This is the single biggest limitation of a single capture,
     * and the reason to take one snapshot per reserve before the servers close.
     *
     * The ids returned are engine reserve ids, i.e. populations[].reserve - 1
     * (see PROTOCOL.md section 3).
     */
    public static java.util.Set<Integer> populatedReserves(File snapshot) {
        java.util.Set<Integer> out = new java.util.TreeSet<Integer>();
        try {
            Object root = Json.parse(new String(Files.readAllBytes(snapshot.toPath()),
                    StandardCharsets.UTF_8));
            if (!(root instanceof java.util.Map)) return out;
            Object pops = ((java.util.Map<?, ?>) root).get("populations");
            if (!(pops instanceof java.util.List)) return out;
            for (Object o : (java.util.List<?>) pops) {
                if (!(o instanceof java.util.Map)) continue;
                Object r = ((java.util.Map<?, ?>) o).get("reserve");
                if (!(r instanceof Number)) continue;
                int engine = ((Number) r).intValue() - 1;
                if (engine >= 0 && engine < count()) out.add(Integer.valueOf(engine));
            }
        } catch (RuntimeException | IOException e) {
            // an unreadable snapshot is reported elsewhere; no populations here
        }
        return out;
    }

    /**
     * Write the game's auto_connect.json.
     *
     * @param local true selects the client's own local environment, in which
     *              the in-game UI skips its server calls entirely
     */
    public static String writeAutoConnect(File gameDir, int reserve, boolean local)
            throws IOException {
        if (!gameDir.isDirectory()) throw new IOException("not a folder: " + gameDir);
        File f = new File(gameDir, "auto_connect.json");
        if (f.isFile()) {
            Files.copy(f.toPath(), new File(gameDir, "auto_connect.json.bak").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        String json = "{\n"
                + "  \"reserve\": " + reserve + ",\n"
                + "  \"location\": " + lodgeFor(reserve) + ",\n"
                + "  \"server_env\": \"" + (local ? "local" : "live") + "\"\n"
                + "}\n";
        Files.write(f.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return f.getAbsolutePath() + "  (" + label(reserve)
                + (local ? ", local mode" : ", live mode") + ")";
    }

    /**
     * Point the served snapshot's expedition at a different reserve.
     *
     * Only the lodge is changed. The stored x/y/z is left alone deliberately:
     * it is a position on the reserve you captured, and there is no way to
     * invent a safe one for a reserve we have never stood on. If the game
     * spawns you somewhere strange, use the auto_connect route instead, which
     * lets the client build the expedition itself.
     */
    public static String setReserve(File snapshot, int reserve) throws IOException {
        if (reserve < 0 || reserve >= count()) throw new IOException("no such reserve: " + reserve);
        Object root = Json.parse(new String(Files.readAllBytes(snapshot.toPath()),
                StandardCharsets.UTF_8));
        if (!(root instanceof java.util.Map)) throw new IOException("unexpected snapshot structure");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> d = (java.util.Map<String, Object>) root;
        Object exp = d.get("expedition");
        if (!(exp instanceof java.util.Map)) throw new IOException("snapshot has no expedition block");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> e = (java.util.Map<String, Object>) exp;
        e.put("lodge", Long.valueOf(lodgeFor(reserve)));

        File tmp = new File(snapshot.getParentFile(), snapshot.getName() + ".tmp");
        Files.write(tmp.toPath(), Json.write(d, 1).getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp.toPath(), snapshot.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException notAtomic) {
            Files.move(tmp.toPath(), snapshot.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return "expedition now starts at " + label(reserve);
    }
}
