package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Applies the "unlock everything" options to a connect-results snapshot
 * (data/json_connect_results.json).
 *
 * Every run rebuilds the served snapshot from the pristine capture
 * (json_connect_results.json.orig), never from the previously edited file. So
 * the edits are a view of the capture rather than a pile of changes: unticking
 * an option really removes it, and {@link #restore()} always gets the captured
 * profile back byte for byte.
 */
public final class Unlocker {

    /** User-configurable options, all defaults matching "unlock everything". */
    public static final class Options {
        public boolean wallet      = true;
        public long    walletEm    = 99_999_999L;
        public long    walletGm    = 99_999_999L;
        public boolean licenses    = true;
        public boolean boosts      = true;
        public boolean ammo        = true;
        public long    ammoUnits   = 999L;
        public boolean membership  = true;
        /** Unlimited ammo/fuel subscriptions. Best-effort: see applyServices. */
        public boolean services    = false;

        /** Reserve to start on, or -1 to leave the captured expedition alone. */
        public int     reserve     = -1;

        /** LAN multiplayer: see applyNetwork. Off leaves the block untouched. */
        public boolean lan         = false;
        public String  lanHostIp   = "";
        public long    lanMaxPlayers = 8L;
        /** 0 means "this profile is the host". */
        public long    lanHostUserId = 0L;

        /** Skills and weapon XP are deliberately left exactly as earned. */

        /** The "keep my profile exactly as captured" preset. */
        public static Options none() {
            Options o = new Options();
            o.wallet = o.licenses = o.boosts = o.ammo = o.membership = o.services = false;
            o.reserve = -1;
            o.lan = false;
            return o;
        }

        public boolean anything() {
            return wallet || licenses || boosts || ammo || membership || services
                    || reserve >= 0 || lan;
        }
    }

    /** Ten years from now, in unix seconds - an "expiry" the player will not reach. */
    private static long farFuture() {
        return System.currentTimeMillis() / 1000L + 86_400L * 3650L;
    }

    private final File snapshot;
    private final File pristine;
    private final File modsDir;

    public Unlocker(File snapshot) {
        this(snapshot, null);
    }

    public Unlocker(File snapshot, File modsDir) {
        this.snapshot = snapshot;
        this.pristine = new File(snapshot.getParentFile(), snapshot.getName() + ".orig");
        this.modsDir = modsDir;
    }

    public File pristineFile() { return pristine; }

    /**
     * Make sure a pristine copy exists, creating it from the current snapshot
     * the first time. Returns false when there is no snapshot at all.
     */
    public boolean ensurePristine() throws IOException {
        if (pristine.isFile() && pristine.length() > 0) return true;
        if (!snapshot.isFile() || snapshot.length() == 0) return false;
        Files.copy(snapshot.toPath(), pristine.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    /** Put the captured profile back exactly as it was downloaded. */
    public String restore() throws IOException {
        if (!pristine.isFile()) throw new IOException("no pristine copy to restore: " + pristine);
        writeAtomically(Files.readAllBytes(pristine.toPath()));
        return "profile restored to the captured original";
    }

    public String apply(Options o) throws IOException {
        return build(o, false);
    }

    /** Runs the same reserve/options/mod pipeline without creating or replacing files. */
    public String preview(Options o) throws IOException {
        return build(o, true);
    }

    private String build(Options o, boolean preview) throws IOException {
        if (preview ? !snapshot.isFile() && !pristine.isFile() : !ensurePristine()) {
            throw new IOException("no snapshot to edit: " + snapshot
                    + "\n\nCapture your profile first (see the README).");
        }
        // "keep exactly as captured" with no mods enabled really means the
        // captured bytes - not a rewrite that happens to be equivalent.
        List<Mods.Mod> mods = modsDir == null ? new ArrayList<Mods.Mod>() : Mods.discover(modsDir);
        boolean anyMods = !Mods.ordered(mods).isEmpty();
        if (!o.anything() && !anyMods) {
            return preview ? "No enabled mods or profile options; captured original would be restored." : restore();
        }

        // Always start from the capture, so options are a view and not a pile-up.
        File source = pristine.isFile() ? pristine : snapshot;
        String src = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
        Object root = Json.parse(src);
        if (!(root instanceof Map)) throw new IOException("unexpected snapshot structure");

        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) root;
        List<String> done = new ArrayList<String>();
        List<String> missing = new ArrayList<String>();

        if (o.wallet) {
            Map<String, Object> w = map(d.get("wallet"));
            if (w == null) missing.add("wallet");
            else {
                w.put("em", o.walletEm);
                w.put("gm", o.walletGm);
                done.add("wallet " + o.walletEm + " em$ / " + o.walletGm + " gm$");
            }
        }

        if (o.licenses) {
            List<Object> sl = list(d.get("spawn_licenses"));
            if (sl == null) missing.add("spawn_licenses");
            else {
                for (int i = 0; i < sl.size(); i++) sl.set(i, Long.valueOf(1));
                done.add(sl.size() + " species licensed");
            }
        }

        if (o.boosts) {
            Map<String, Object> b = map(d.get("boost"));
            List<Object> packs = b == null ? null : list(b.get("boost"));
            if (packs == null) missing.add("boost");
            else {
                int n = 0;
                for (Object pack : packs) {
                    Map<String, Object> p = map(pack);
                    if (p != null) { p.put("own", Boolean.TRUE); n++; }
                }
                done.add(n + " boost packs owned");
            }
        }

        if (o.membership) {
            Map<String, Object> acc = map(d.get("account"));
            if (acc == null) missing.add("account");
            else {
                acc.put("membership", Long.valueOf(2));
                done.add("full membership");
            }
        }

        if (o.ammo) {
            Map<String, Object> inv = map(d.get("inventory"));
            List<Object> items = inv == null ? null : list(inv.get("items"));
            if (items == null) missing.add("inventory.items");
            else {
                int topped = 0;
                for (Object it : items) {
                    Map<String, Object> item = map(it);
                    if (item != null && item.get("units") != null) {
                        item.put("units", o.ammoUnits);
                        topped++;
                    }
                }
                done.add(topped + " stacks topped up to " + o.ammoUnits);
            }
        }

        if (o.services) {
            int n = applyServices(d);
            if (n < 0) missing.add("inventory.active_services");
            else done.add(n + " subscriptions activated");
        }

        if (o.reserve >= 0) {
            // If that reserve was harvested while the servers were up, bring
            // its whole world with it - animals, map locations, spawn table.
            // Otherwise all we can do is point the expedition at it, and the
            // map will load empty.
            String swapped = Harvest.applyReserve(d, snapshot.getParentFile(), o.reserve);
            Map<String, Object> exp = map(d.get("expedition"));
            if (exp == null) missing.add("expedition");
            else {
                if (swapped == null) exp.put("lodge", Long.valueOf(Reserves.lodgeFor(o.reserve)));
                done.add(swapped != null
                        ? "starts at " + Reserves.RESERVE_NAMES[o.reserve] + ", " + swapped
                        : "starts at " + Reserves.RESERVE_NAMES[o.reserve]
                          + " (no harvested data - the map will be empty)");
            }
        }

        if (o.lan) {
            String r = applyNetwork(d, o);
            if (r == null) missing.add("network");
            else done.add(r);
        }

        // Mods go on last, so they can override anything above them and so a
        // broken mod can never reach the captured original.
        done.addAll(Mods.apply(d, mods));

        byte[] result = Json.write(d, 1).getBytes(StandardCharsets.UTF_8);
        if (!preview) writeAtomically(result);

        StringBuilder report = new StringBuilder();
        for (int i = 0; i < done.size(); i++) {
            if (i > 0) report.append('\n');
            report.append(done.get(i));
        }
        if (!missing.isEmpty()) {
            report.append(report.length() > 0 ? ".  " : "");
            report.append("not present in this snapshot: ").append(String.join(", ", missing));
        }
        return report.length() == 0 ? "nothing to do" : report.toString();
    }

    /**
     * Unlimited ammo / fuel / streak protection were timed subscriptions in the
     * store ("3 Days", "12 Months"...), so the numbers in active_services are
     * almost certainly expiry timestamps, with 0 meaning "not subscribed". We
     * write a date ten years out, which reads as "active" whether the client
     * compares it against the clock or just tests it for non-zero.
     *
     * @return how many services were set, or -1 if the snapshot has no such block
     */
    private static int applyServices(Map<String, Object> d) {
        Map<String, Object> inv = map(d.get("inventory"));
        Map<String, Object> svc = inv == null ? null : map(inv.get("active_services"));
        if (svc == null) return -1;
        long until = farFuture();
        int n = 0;
        for (Map.Entry<String, Object> e : svc.entrySet()) {
            e.setValue(Long.valueOf(until));
            n++;
        }
        return n;
    }

    /**
     * Turn the snapshot's network block into a LAN session.
     *
     * The client parses this block at 0x009E3995 (PROTOCOL.md): it reads
     * `singleplayer` as a bool and stores its negation, then `host` (a user
     * id), `max_players` and the `clients` array. A live solo session had
     * singleplayer=true and RakNet came up with "Max connections: 0" - so
     * these are the fields that decide whether the peer accepts anyone.
     *
     * Both machines need a profile pointing at the same host:
     *   host PC     - hostUserId 0, so the block names its own account
     *   joining PC  - hostUserId set to the host's user id, ip to the host's
     *
     * Untested. RakNet listens on UDP 32303 and the hunt itself has always run
     * peer to peer, so there is reason to think it can work on a LAN without
     * the punchthrough server; there is no proof yet.
     *
     * @return a description, or null if the snapshot has no network block
     */
    private static String applyNetwork(Map<String, Object> d, Options o) {
        Map<String, Object> net = map(d.get("network"));
        if (net == null) return null;
        long self = asLong(net.get("user_id"), 0L);
        long host = o.lanHostUserId != 0L ? o.lanHostUserId : self;
        net.put("singleplayer", Boolean.FALSE);
        net.put("max_players", Long.valueOf(Math.max(2L, o.lanMaxPlayers)));
        net.put("host", Long.valueOf(host));
        if (o.lanHostIp != null && !o.lanHostIp.trim().isEmpty()) {
            net.put("ip", o.lanHostIp.trim());
        }
        boolean hosting = (host == self);
        return "LAN " + (hosting ? "host" : "joining " + net.get("ip"))
                + ", up to " + net.get("max_players") + " players";
    }

    private static long asLong(Object o, long dflt) {
        return (o instanceof Number) ? ((Number) o).longValue() : dflt;
    }

    /**
     * Write through a temporary file, so a crash or a half-written save can
     * never leave the server holding a truncated profile.
     */
    private void writeAtomically(byte[] bytes) throws IOException {
        File tmp = new File(snapshot.getParentFile(), snapshot.getName() + ".tmp");
        Files.write(tmp.toPath(), bytes);
        try {
            Files.move(tmp.toPath(), snapshot.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp.toPath(), snapshot.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return (o instanceof Map) ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) {
        return (o instanceof List) ? (List<Object>) o : null;
    }
}
