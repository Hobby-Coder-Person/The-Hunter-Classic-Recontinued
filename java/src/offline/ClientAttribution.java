package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Best-effort answer to "which window sent this request?".
 *
 * The launcher and the game window embed the same libcef.dll build, so their
 * User-Agent strings are identical and no header can tell them apart. The
 * connection can: every process uses its own ephemeral source ports, so the
 * loopback TCP table maps a request's source port to an owning PID.
 *
 * The table is refreshed on a daemon thread and read from memory, so a request
 * is never delayed by a netstat. A miss is normal - a connection that opened
 * and closed between two refreshes was never in a snapshot - so every field
 * this produces is advisory, and nothing here may throw into the request path.
 */
final class ClientAttribution {
    private static final long REFRESH_MS = 1000;
    private static final int TOOL_TIMEOUT_SECONDS = 10;
    /** Remembered "we looked and it was already gone", so we stop looking. */
    private static final String UNKNOWN = "";

    private final AtomicReference<Map<Integer,Integer>> portToPid =
            new AtomicReference<Map<Integer,Integer>>(Collections.<Integer,Integer>emptyMap());
    private final ConcurrentMap<Integer,String> names = new ConcurrentHashMap<Integer,String>();
    private final int ownPid = ownPid();
    private volatile boolean running;

    /** Start refreshing, unless this is not Windows. */
    synchronized void start() {
        if (running || !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try { refresh(); }
                    catch (Exception unavailable) { /* advisory only; keep the previous snapshot */ }
                    try { Thread.sleep(REFRESH_MS); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
                }
            }
        }, "client-attribution");
        t.setDaemon(true);
        t.start();
    }

    synchronized void stop() { running = false; }

    /** The PID that owns loopback source port {@code port}, or null if unknown. */
    Integer pidFor(int port) { return portToPid.get().get(port); }

    /**
     * The image name for a PID, or null if it has not been seen yet. A pure
     * memory read: resolving a name costs a tasklist, and that belongs on the
     * refresh thread, not in front of a request the game is waiting on.
     */
    String processFor(Integer pid) {
        String name = pid == null ? null : names.get(pid);
        return UNKNOWN.equals(name) ? null : name;
    }

    /**
     * One pass: rebuild the port table, then name any PID in it we have not
     * named before. Both tools run here so the request path only reads maps.
     */
    private void refresh() throws IOException {
        Map<Integer,Integer> table = tcpTable(run("netstat.exe", "-ano", "-p", "tcp"), ownPid);
        portToPid.set(table);
        boolean unknown = false;
        for (Integer pid : table.values()) if (!names.containsKey(pid)) { unknown = true; break; }
        if (!unknown) return;
        Map<Integer,String> found = readProcessNames();
        for (Integer pid : table.values()) {
            String name = found.get(pid);
            // Remember the miss too, so a process that has already exited does
            // not make every later refresh run tasklist again.
            names.putIfAbsent(pid, name == null ? UNKNOWN : name);
        }
    }

    static Map<Integer,Integer> tcpTable(List<String> netstatOutput, int excludePid) {
        Map<Integer,Integer> result = new HashMap<Integer,Integer>();
        for (String line : netstatOutput) {
            int[] row = parseTcpLine(line);
            if (row != null && row[1] != excludePid) result.put(row[0], row[1]);
        }
        return result;
    }

    /**
     * One netstat row as {local port, pid}, or null if the line is not one.
     * Only the column positions are relied on - the header and the state names
     * are translated on a localized Windows, the five columns are not.
     */
    static int[] parseTcpLine(String line) {
        String[] parts = line.trim().split("\\s+");
        // proto  local  foreign  state  pid   (a listener has no foreign peer
        // of interest but still fills all five columns)
        if (parts.length < 5 || !parts[0].equalsIgnoreCase("TCP")) return null;
        int pid = parseInt(parts[parts.length - 1]);
        int port = portOf(parts[1]);
        return pid < 0 || port < 0 ? null : new int[] { port, pid };
    }

    private Map<Integer,String> readProcessNames() throws IOException {
        Map<Integer,String> result = new HashMap<Integer,String>();
        for (String line : run("tasklist.exe", "/NH", "/FO", "CSV")) {
            // "image.exe","1234","Console","1","12,345 K"
            List<String> fields = csv(line);
            if (fields.size() < 2) continue;
            int pid = parseInt(fields.get(1));
            if (pid >= 0 && !fields.get(0).isEmpty()) result.put(pid, fields.get(0));
        }
        return result;
    }

    /** Split one CSV line of quoted fields. tasklist always quotes every field. */
    static List<String> csv(String line) {
        List<String> fields = new ArrayList<String>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false, any = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') { field.append('"'); i++; }
                else { quoted = !quoted; any = true; }
            } else if (c == ',' && !quoted) { fields.add(field.toString()); field.setLength(0); any = true; }
            else field.append(c);
        }
        if (any || field.length() > 0) fields.add(field.toString());
        return fields;
    }

    /** The port from "127.0.0.1:54321" or "[::1]:54321"; -1 if there is none. */
    static int portOf(String address) {
        int colon = address.lastIndexOf(':');
        return colon < 0 ? -1 : parseInt(address.substring(colon + 1));
    }

    private static int parseInt(String s) {
        try { int v = Integer.parseInt(s.trim()); return v < 0 ? -1 : v; }
        catch (RuntimeException notANumber) { return -1; }
    }

    private static int ownPid() {
        // Java 8 has no ProcessHandle; the RuntimeMXBean name is "<pid>@<host>".
        String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        return at <= 0 ? -1 : parseInt(name.substring(0, at));
    }

    /** Run a fixed Windows tool with fixed arguments; no request text goes in. */
    private static List<String> run(String exe, String... args) throws IOException {
        List<String> cmd = new ArrayList<String>();
        cmd.add(exe);
        cmd.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            byte[] out = Preservation.readBounded(p.getInputStream(), 8 * 1024 * 1024);
            if (!p.waitFor(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException(exe + " timed out");
            }
            return Arrays.asList(new String(out, StandardCharsets.ISO_8859_1).split("\\r?\\n"));
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } finally {
            p.destroy();
        }
    }
}
