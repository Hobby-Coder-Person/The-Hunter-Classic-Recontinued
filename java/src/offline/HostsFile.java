package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The hosts-file redirects, done in Java instead of in scripts\hosts_*.cmd.
 *
 * Same block and the same names as the scripts, so either can undo the
 * other, but stricter about what it touches: a line is ours only when it
 * names one of our exact hostnames, sits inside our marker block, or is one
 * of the "ECHO is off." lines old script runs left behind. The scripts
 * filtered on substrings ("api.thehunter"), which would also have removed,
 * say, a telemetry block someone added for tracking.thehunter.com... or a
 * work intranet name that happened to contain one.
 *
 * {@link #rewrite} is a pure function so every case is testable without
 * touching the machine; {@link #write} is the only part that needs admin.
 */
final class HostsFile {

    enum Mode {
        /** No redirects: the game talks to the real servers. */
        OFF,
        /** Offline play: every game name points at this PC. */
        OFFLINE,
        /** Offline play plus the experimental local-mode names. */
        LOCAL,
        /** Recording: API names only, so the website, artwork and NAT stay online. */
        LIVE,
        /** Detection only - some of our names, but no complete set. */
        PARTIAL
    }

    static final String BEGIN = "# --- " + Setup.HOSTS_MARKER + " ---";
    static final String END = "# --- end " + Setup.HOSTS_MARKER + " ---";

    /** The live-capture set, kept in step with LiveReadiness.requiredHosts(). */
    static final String[] LIVE_HOSTNAMES = {
            "gameserver.thehunter.com", "api.thehunter.com", "apiv2.thehunter.com",
            "gameserver.thehunterbeta.com", "api.thehunterbeta.com", "apiv2.thehunterbeta.com",
    };

    private HostsFile() { }

    static List<String> namesFor(Mode mode) {
        List<String> out = new ArrayList<String>();
        if (mode == Mode.OFFLINE || mode == Mode.LOCAL) out.addAll(Arrays.asList(Setup.HOSTNAMES));
        if (mode == Mode.LOCAL) out.addAll(Arrays.asList(Setup.LOCAL_HOSTNAMES));
        if (mode == Mode.LIVE) out.addAll(Arrays.asList(LIVE_HOSTNAMES));
        return out;
    }

    /** Every name any mode, past or present, has written. */
    static Set<String> ourNames() {
        Set<String> s = new LinkedHashSet<String>();
        s.addAll(Arrays.asList(Setup.HOSTNAMES));
        s.addAll(Arrays.asList(Setup.LOCAL_HOSTNAMES));
        s.addAll(Arrays.asList(LIVE_HOSTNAMES));
        return s;
    }

    private static boolean ours(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        // offline.local was the toolkit's very first scheme; nothing else uses it.
        return ourNames().contains(h) || h.equals("offline.local") || h.endsWith(".offline.local");
    }

    // ------------------------------------------------------------- rewrite

    /**
     * The hosts text with our entries replaced by the block for this mode (or
     * removed, for OFF). Everything that is not ours is kept as it was,
     * including its line endings.
     */
    static String rewrite(String original, Mode mode) {
        if (mode == Mode.PARTIAL) throw new IllegalArgumentException("PARTIAL is not a target");
        String text = original == null ? "" : original;
        String nl = text.contains("\r\n") || !text.contains("\n") ? "\r\n" : "\n";

        List<String> kept = new ArrayList<String>();
        boolean inBlock = false;
        for (String line : text.split("\r?\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.contains(Setup.HOSTS_MARKER)) {
                // the BEGIN marker opens the block, the "end" marker closes it
                inBlock = !trimmed.toLowerCase(Locale.ROOT).contains("# --- end");
                continue;
            }
            if (trimmed.equalsIgnoreCase("ECHO is off.")) continue;
            String filtered = withoutOurNames(line);
            if (filtered == null) continue;                  // a line that only held our names
            if (inBlock && filtered.trim().isEmpty()) continue;
            kept.add(filtered);
        }
        // Trailing blank lines are where repeated runs used to pile up.
        while (!kept.isEmpty() && kept.get(kept.size() - 1).trim().isEmpty()) kept.remove(kept.size() - 1);

        StringBuilder out = new StringBuilder();
        for (String line : kept) out.append(line).append(nl);
        List<String> names = namesFor(mode);
        if (!names.isEmpty()) {
            if (out.length() > 0) out.append(nl);
            out.append(BEGIN).append(nl);
            for (String n : names) out.append("127.0.0.1 ").append(n).append(nl);
            out.append(END).append(nl);
        }
        return out.toString();
    }

    /**
     * The line with our hostnames taken out: the line itself when it has none,
     * null when nothing but our names was on it.
     */
    private static String withoutOurNames(String line) {
        String body = line;
        String comment = "";
        int hash = line.indexOf('#');
        if (hash >= 0) {
            body = line.substring(0, hash);
            comment = line.substring(hash);
        }
        String[] parts = body.trim().split("\\s+");
        if (parts.length < 2 || parts[0].isEmpty()) return line;     // comment, blank or junk
        List<String> keep = new ArrayList<String>();
        boolean removed = false;
        for (int i = 1; i < parts.length; i++) {
            if (ours(parts[i])) removed = true;
            else keep.add(parts[i]);
        }
        if (!removed) return line;
        if (keep.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(parts[0]);
        for (String k : keep) sb.append(' ').append(k);
        if (!comment.isEmpty()) sb.append(' ').append(comment);
        return sb.toString();
    }

    // -------------------------------------------------------------- detect

    static Mode detect(String text) {
        Set<String> mapped = mappedToLoopback(text);
        boolean any = false;
        for (String n : ourNames()) if (mapped.contains(n)) { any = true; break; }
        if (!any) return Mode.OFF;
        if (mapped.containsAll(Arrays.asList(Setup.HOSTNAMES))) {
            return mapped.containsAll(Arrays.asList(Setup.LOCAL_HOSTNAMES)) ? Mode.LOCAL : Mode.OFFLINE;
        }
        if (mapped.containsAll(Arrays.asList(LIVE_HOSTNAMES))) {
            // A live session with website or artwork names still redirected is
            // neither mode; LiveReadiness explains which line is wrong.
            for (String n : Setup.HOSTNAMES) {
                if (mapped.contains(n) && !Arrays.asList(LIVE_HOSTNAMES).contains(n)) return Mode.PARTIAL;
            }
            return Mode.LIVE;
        }
        return Mode.PARTIAL;
    }

    static Mode current() {
        return detect(Setup.readHosts());
    }

    private static Set<String> mappedToLoopback(String text) {
        Set<String> out = new LinkedHashSet<String>();
        if (text == null) return out;
        for (String raw : text.split("\r?\n")) {
            String line = raw.split("#", 2)[0].trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (!parts[0].equals("127.0.0.1") && !parts[0].equals("::1")) continue;
            for (int i = 1; i < parts.length; i++) out.add(parts[i].toLowerCase(Locale.ROOT));
        }
        return out;
    }

    // --------------------------------------------------------------- write

    /**
     * Rewrite the real (or a test) hosts file for this mode. Needs admin for
     * the real one. Keeps a backup beside it, writes in place so the file's
     * own permissions survive, and reads it back to prove the result.
     *
     * @return a short description of what changed
     */
    static String write(File hosts, Mode mode) throws IOException {
        String before = hosts.isFile()
                ? new String(Files.readAllBytes(hosts.toPath()), StandardCharsets.ISO_8859_1) : "";
        String after = rewrite(before, mode);
        if (after.equals(before)) return "hosts file already " + describe(mode);

        // Nothing that is not ours may shrink: the only lines rewrite() drops are
        // our own, so a large loss means the read went wrong. That has happened
        // with the batch scripts, and it deleted other people's entries.
        int ourBytes = 0;
        for (String n : ourNames()) ourBytes += ("127.0.0.1 " + n + "\r\n").length();
        if (after.length() + ourBytes + 400 < before.length()) {
            throw new IOException("refusing to write: the new hosts file would lose more than this"
                    + " tool's own entries. Nothing was changed.");
        }

        if (hosts.isFile()) {
            Files.copy(hosts.toPath(), new File(hosts.getParentFile(), hosts.getName() + ".thehunter.bak").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        byte[] bytes = after.getBytes(StandardCharsets.ISO_8859_1);
        boolean readOnly = false;
        try {
            Object ro = hosts.isFile() ? Files.getAttribute(hosts.toPath(), "dos:readonly") : null;
            readOnly = Boolean.TRUE.equals(ro);
            if (readOnly) Files.setAttribute(hosts.toPath(), "dos:readonly", Boolean.FALSE);
        } catch (UnsupportedOperationException | IOException notDos) { /* not a DOS filesystem */ }
        try {
            Files.write(hosts.toPath(), bytes);
        } finally {
            if (readOnly) {
                try { Files.setAttribute(hosts.toPath(), "dos:readonly", Boolean.TRUE); }
                catch (UnsupportedOperationException | IOException ignore) { }
            }
        }
        String check = new String(Files.readAllBytes(hosts.toPath()), StandardCharsets.ISO_8859_1);
        if (!check.equals(after)) {
            throw new IOException("the hosts file did not keep the change - security software may be"
                    + " protecting it. A backup is at " + hosts.getName() + ".thehunter.bak");
        }
        return "hosts file now " + describe(mode);
    }

    static String describe(Mode mode) {
        switch (mode) {
            case OFF:     return "has no theHunter redirects (online play)";
            case OFFLINE: return "redirects theHunter to this PC (offline play)";
            case LOCAL:   return "redirects theHunter to this PC, including local-mode names";
            case LIVE:    return "redirects only the API through this PC (recording)";
            default:      return "has an incomplete set of theHunter redirects";
        }
    }
}
