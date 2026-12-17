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

/**
 * The hunters a player can go offline as.
 *
 * Two sources, and neither needs the servers once it exists:
 *
 *  - The starter hunter. Every Steam install of theHunter ships a complete
 *    connect profile in game\json_connect_results.json (a developer test
 *    account, with inventory, licences and one populated reserve). It is
 *    part of the player's own install, so anyone can play offline with it -
 *    including people who find this tool after the shutdown. A copy is kept
 *    in data\profiles\ because a Steam "verify files" or the reserve harvest
 *    can replace the game's cache file.
 *
 *  - Saved accounts: official connect responses the recorder archived under
 *    data\capture\live-profiles\, newest per account.
 *
 * Choosing one makes it the pristine original (json_connect_results.json.orig)
 * that the Unlocker builds the served profile from. The previous original is
 * backed up first unless an identical copy already exists.
 */
final class Profiles {

    static final String STARTER_ID = "starter";

    static final class Profile {
        final String id;
        final String name;
        final String detail;
        final File file;
        final boolean starter;

        Profile(String id, String name, String detail, File file, boolean starter) {
            this.id = id;
            this.name = name;
            this.detail = detail;
            this.file = file;
            this.starter = starter;
        }

        @Override public String toString() { return name + " - " + detail; }
    }

    private Profiles() { }

    static File starterCopy(File dataDir) {
        return new File(dataDir, "profiles/starter.json");
    }

    /** Keep a copy of the game's own profile; harmless to call every start. */
    static File preserveStarter(File dataDir, File gameDir) {
        File copy = starterCopy(dataDir);
        if (copy.isFile()) return copy;
        // Only the first copy is kept: the game can later overwrite its cache
        // with a player's own account, and that is not the starter.
        File shipped = gameDir == null ? null : new File(gameDir, EmuServer.SNAPSHOT);
        if (shipped == null || !shipped.isFile() || shipped.length() < 1024 || handleOf(shipped) == null) return null;
        try {
            File dir = copy.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File tmp = new File(dir, copy.getName() + ".tmp");
            Files.copy(shipped.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return copy;
        } catch (IOException e) {
            return null;
        }
    }

    /** Every profile available, starter first, then saved accounts newest first. */
    static List<Profile> list(File dataDir, File gameDir) {
        List<Profile> out = new ArrayList<Profile>();
        File starter = preserveStarter(dataDir, gameDir);
        if (starter != null) {
            out.add(new Profile(STARTER_ID, "Starter hunter",
                    "comes with the game - " + reserveText(starter), starter, true));
        }
        Map<String, File> newest = new LinkedHashMap<String, File>();
        File[] lives = new File(dataDir, "capture/live-profiles").listFiles((d, n) -> n.endsWith(".json"));
        if (lives != null) {
            for (File f : lives) {
                if (f.length() > 64L * 1024 * 1024) continue;
                try {
                    String user = EmuServer.extractUserId(Files.readAllBytes(f.toPath()));
                    if (user.equals("0")) continue;
                    File have = newest.get(user);
                    if (have == null || f.lastModified() > have.lastModified()) newest.put(user, f);
                } catch (IOException ignore) { }
            }
        }
        List<File> accounts = new ArrayList<File>(newest.values());
        accounts.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : accounts) {
            String handle = handleOf(f);
            String user = "";
            try { user = EmuServer.extractUserId(Files.readAllBytes(f.toPath())); } catch (IOException ignore) { }
            out.add(new Profile("account:" + user, handle == null ? "Your account" : handle,
                    "your own account, saved " + new SimpleDateFormat("d MMM yyyy").format(new Date(f.lastModified()))
                            + " - " + reserveText(f), f, false));
        }
        return out;
    }

    /** The profile whose bytes are the current original, or null for a custom one. */
    static Profile active(File dataDir, List<Profile> all) {
        File orig = new File(dataDir, EmuServer.SNAPSHOT + ".orig");
        if (!orig.isFile()) return null;
        try {
            String want = Preservation.sha256(Files.readAllBytes(orig.toPath()));
            for (Profile p : all) {
                if (p.file.length() == orig.length()
                        && Preservation.sha256(Files.readAllBytes(p.file.toPath())).equals(want)) return p;
            }
        } catch (IOException ignore) { }
        return null;
    }

    /** True when there is something the emulator can serve. */
    static boolean anyServable(File dataDir) {
        return new File(dataDir, EmuServer.SNAPSHOT + ".orig").isFile()
                || new File(dataDir, EmuServer.SNAPSHOT).isFile();
    }

    /**
     * Make this profile the original. The served profile is rebuilt by the
     * caller with the player's options.
     */
    static void use(File dataDir, Profile p) throws IOException {
        if (!dataDir.isDirectory() && !dataDir.mkdirs()) throw new IOException("cannot create " + dataDir);
        File orig = new File(dataDir, EmuServer.SNAPSHOT + ".orig");
        byte[] bytes = Files.readAllBytes(p.file.toPath());
        if (orig.isFile()) {
            byte[] old = Files.readAllBytes(orig.toPath());
            if (java.util.Arrays.equals(old, bytes)) return;
            File keep = new File(dataDir, EmuServer.SNAPSHOT + ".orig."
                    + new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()) + ".bak");
            Files.write(keep.toPath(), old);
        }
        File tmp = new File(dataDir, EmuServer.SNAPSHOT + ".orig.tmp");
        Files.write(tmp.toPath(), bytes);
        Files.move(tmp.toPath(), orig.toPath(), StandardCopyOption.REPLACE_EXISTING);
        // The served file must exist for the Unlocker to have something to rebuild.
        File served = new File(dataDir, EmuServer.SNAPSHOT);
        if (!served.isFile()) Files.write(served.toPath(), bytes);
    }

    // ----------------------------------------------------------------- read

    /** path|mtime|size -> handle ("" for none); each profile is about a megabyte of JSON. */
    private static final Map<String, String> HANDLES = new java.util.concurrent.ConcurrentHashMap<String, String>();

    static String handleOf(File f) {
        String key = f.getAbsolutePath() + '|' + f.lastModified() + '|' + f.length();
        String cached = HANDLES.get(key);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String handle = null;
        try {
            Object root = Json.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            Object acc = root instanceof Map ? ((Map<?, ?>) root).get("account") : null;
            Object h = acc instanceof Map ? ((Map<?, ?>) acc).get("handle") : null;
            if (h instanceof String && !((String) h).isEmpty()) handle = (String) h;
        } catch (IOException | RuntimeException e) {
            return null;                                   // unreadable now; try again next time
        }
        HANDLES.put(key, handle == null ? "" : handle);
        return handle;
    }

    private static String reserveText(File f) {
        int r = Reserves.reserveOf(f);
        return r >= 0 ? Reserves.RESERVE_NAMES[r] : "reserve unknown";
    }
}
