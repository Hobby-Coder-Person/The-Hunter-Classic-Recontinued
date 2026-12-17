package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Properties;

/**
 * The player's choices, remembered between runs in
 * data\player-settings.properties: which profile, which reserve, unlocked or
 * as captured, and the custom amounts.
 *
 * Before this the profile screen started from its defaults every time the
 * tool opened, so the served snapshot only matched what the screen showed
 * until the next Apply.
 */
final class Settings {

    static final String FILE = "player-settings.properties";

    static final String PRESET = "preset";
    static final String PRESET_UNLOCKED = "unlocked";
    static final String PRESET_AS_IS = "asis";

    private final File file;
    private final Properties props = new Properties();

    private Settings(File file) { this.file = file; }

    static Settings load(File dataDir) {
        Settings s = new Settings(new File(dataDir, FILE));
        if (s.file.isFile()) {
            try (InputStream in = Files.newInputStream(s.file.toPath())) {
                s.props.load(in);
            } catch (IOException | IllegalArgumentException ignore) { /* start from defaults */ }
        }
        return s;
    }

    boolean exists() { return file.isFile(); }

    synchronized void save() throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, FILE + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp.toPath())) {
            props.store(out, "theHunter Offline - your choices. Safe to delete; defaults come back.");
        }
        Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    synchronized String get(String key, String dflt) { return props.getProperty(key, dflt); }

    synchronized boolean has(String key) { return props.containsKey(key); }

    synchronized void set(String key, Object value) {
        if (value == null) props.remove(key);
        else props.setProperty(key, String.valueOf(value));
    }

    boolean bool(String key, boolean dflt) {
        String v = get(key, null);
        return v == null ? dflt : Boolean.parseBoolean(v.trim());
    }

    long number(String key, long dflt) {
        try {
            String v = get(key, null);
            return v == null ? dflt : Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    boolean unlocked() { return !PRESET_AS_IS.equals(get(PRESET, PRESET_UNLOCKED)); }

    /** -1 when no reserve has been chosen yet. */
    int reserve() {
        long r = number("reserve", -1);
        return r >= 0 && r < Reserves.count() ? (int) r : -1;
    }

    /** The profile options these settings describe; reserve -1 keeps the profile's own. */
    Unlocker.Options options() {
        Unlocker.Options d = new Unlocker.Options();
        Unlocker.Options o = unlocked() ? new Unlocker.Options() : Unlocker.Options.none();
        if (unlocked()) {
            o.wallet = bool("wallet", d.wallet);
            o.walletEm = clamp(number("walletEm", d.walletEm), 0, 2_000_000_000L);
            o.walletGm = clamp(number("walletGm", d.walletGm), 0, 2_000_000_000L);
            o.licenses = bool("licenses", d.licenses);
            o.boosts = bool("boosts", d.boosts);
            o.ammo = bool("ammo", d.ammo);
            o.ammoUnits = clamp(number("ammoUnits", d.ammoUnits), 1, 9_999);
            o.membership = bool("membership", d.membership);
            o.services = bool("services", d.services);
        }
        o.reserve = reserve();
        o.lan = bool("lan", false);
        o.lanHostIp = get("lanHostIp", "");
        o.lanMaxPlayers = clamp(number("lanMaxPlayers", 8), 2, 8);
        o.lanHostUserId = number("lanHostUserId", 0);
        return o;
    }

    /** Remember these options; asIs selects the "keep exactly as captured" preset. */
    void storeOptions(Unlocker.Options o, boolean asIs) {
        set(PRESET, asIs ? PRESET_AS_IS : PRESET_UNLOCKED);
        if (!asIs) {
            set("wallet", o.wallet);
            set("walletEm", o.walletEm);
            set("walletGm", o.walletGm);
            set("licenses", o.licenses);
            set("boosts", o.boosts);
            set("ammo", o.ammo);
            set("ammoUnits", o.ammoUnits);
            set("membership", o.membership);
            set("services", o.services);
        }
        set("reserve", o.reserve >= 0 ? Integer.valueOf(o.reserve) : null);
        set("lan", o.lan);
        set("lanHostIp", o.lanHostIp);
        set("lanMaxPlayers", o.lanMaxPlayers);
        set("lanHostUserId", o.lanHostUserId);
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
