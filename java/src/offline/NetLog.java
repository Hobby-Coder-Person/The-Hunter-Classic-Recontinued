package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Reads the game engine's own .netlog and merges it with the HTTP capture
 * journal into one time-ordered timeline.
 *
 * The window titled "theHunter" talks over three transports: its embedded CEF
 * and its native WinHTTP both reach the recorder over HTTPS, but the hunt
 * itself is RakNet over UDP 32303 and never does. Until a packet capture is
 * decoded, the netlog is the only record of that third stream - it names every
 * message the engine handled, without the bytes.
 *
 * Timestamps in a netlog are UTC: the first line states the local time and the
 * timezone bias applied to reach the printed clock, and the file name carries
 * the UTC start date. Only the time of day is printed per line, so the date is
 * carried forward and rolled over whenever the clock goes backwards. That puts
 * netlog entries on the same scale as the journal's ISO instants.
 */
final class NetLog {
    private static final Pattern ENTRY = Pattern.compile("^(\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})\\t(.*)$", Pattern.DOTALL);
    private static final Pattern NAME = Pattern.compile("^(\\d+)_(\\d{4})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})\\.netlog$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4 = Pattern.compile("\\b(\\d{1,3}(?:\\.\\d{1,3}){3})\\b");

    /** Lines that repeat thousands of times per hunt and say nothing new. */
    private static final Pattern BULK = Pattern.compile(
            "^(Animal selected for spawn:|Guid:|Animal type id:|GroupId:|Number of groups:"
            + "|Number of populations:|SpawnRemoteWaterfowl|DumpWaterfowlAIGroups"
            + "|-?\\d+(\\.\\d+)? (MB )?(free|peek|allocated))");

    private final boolean redact;
    private final Map<String, String> aliases = new LinkedHashMap<String, String>();

    NetLog(boolean redact) { this.redact = redact; }

    /** One parsed line: an instant, a classification and the extracted fields. */
    static final class Event implements Comparable<Event> {
        final java.time.Instant at;
        final String source, kind, text;
        final Map<String, Object> fields = new LinkedHashMap<String, Object>();

        Event(java.time.Instant at, String source, String kind, String text) {
            this.at = at; this.source = source; this.kind = kind; this.text = text;
        }

        public int compareTo(Event other) {
            int byTime = at.compareTo(other.at);
            return byTime != 0 ? byTime : source.compareTo(other.source);
        }

        Map<String, Object> json() {
            Map<String, Object> record = new LinkedHashMap<String, Object>();
            record.put("t", at.toString());
            record.put("src", source);
            record.put("kind", kind);
            record.putAll(fields);
            record.put("text", text);
            return record;
        }
    }

    // -------------------------------------------------------------- parsing

    List<Event> readNetlog(File file) throws IOException {
        java.time.LocalDate date = startDate(file.getName());
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.ISO_8859_1);
        if (redact) collectHandles(lines);
        List<Event> events = new ArrayList<Event>();
        java.time.LocalTime previous = null;
        StringBuilder pending = null;
        java.time.Instant pendingAt = null;
        for (String raw : lines) {
            Matcher m = ENTRY.matcher(raw);
            if (!m.matches()) {
                // A continuation of the entry above: the version block and the
                // waterfowl dumps both wrap onto untimestamped lines.
                if (pending != null && !raw.trim().isEmpty()) pending.append('\n').append(raw.trim());
                continue;
            }
            if (pending != null) events.add(classify(pendingAt, pending.toString()));
            java.time.LocalTime now = java.time.LocalTime.of(
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)) * 1000000);
            if (previous != null && now.isBefore(previous)) date = date.plusDays(1);
            previous = now;
            pendingAt = java.time.LocalDateTime.of(date, now).toInstant(java.time.ZoneOffset.UTC);
            pending = new StringBuilder(m.group(5).trim());
        }
        if (pending != null) events.add(classify(pendingAt, pending.toString()));
        return events;
    }

    /** The UTC start date from "pid_yyyyMMdd_HHmm.netlog". */
    static java.time.LocalDate startDate(String fileName) throws IOException {
        Matcher m = NAME.matcher(fileName);
        if (!m.matches()) throw new IOException("Not a netlog file name: " + fileName);
        return java.time.LocalDate.of(Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)));
    }

    private Event classify(java.time.Instant at, String text) {
        Event e = new Event(at, "netlog", kindOf(text), redact ? redactText(text) : text);
        put(e, "^Raknet startup on port (\\d+)\\. Max connections: (\\d+)\\. Timeout\\(s\\): (\\d+)", text, "port", "maxConnections", "timeoutSeconds");
        put(e, "^FindFirstFreePort port: (\\d+)", text, "port");
        put(e, "^Connecting IP: (\\S+) port: (\\d+)", text, "host", "port");
        put(e, "^NATPunchthrough (\\S+) - remote guid: (\\d+) remote ip: (\\S+)\\|(\\d+)", text, "result", "remoteGuid", "remoteIp", "remotePort");
        put(e, "^ID_CONNECTION_REQUEST_ACCEPTED from: (\\S+)\\|(\\d+) GUID: (\\d+)", text, "remoteIp", "remotePort", "remoteGuid");
        put(e, "^ID_DISCONNECTION_NOTIFICATION from: (\\S+)\\|(\\d+) GUID: (\\d+)", text, "remoteIp", "remotePort", "remoteGuid");
        put(e, "^Dropped message of type (\\d+), size (\\d+)", text, "messageType", "size");
        put(e, "^Reserve: (\\d+), Time of day: (\\S+), Weather time: (\\S+)", text, "reserve", "timeOfDay", "weatherTime");
        put(e, "^(?:CReserve::InitializeSystem - Reserve|Loading reserve) (\\d+)", text, "reserve");
        put(e, "^Host Ip: (\\S+)\\|(\\d+)", text, "hostIp", "hostPort");
        put(e, "^My Ip: (\\S+)", text, "myIp");
        put(e, "^PlayerName: (.+)$", text, "playerName");
        put(e, "^GUID: (\\d+)", text, "guid");
        put(e, "^Game host guid: (\\d+)", text, "hostGuid");
        put(e, "^DerializeConstruction Name: (\\S+) Color: (\\S+), (\\S+), (\\S+) GroupIndex: (\\d+)", text, "peerName", "colorR", "colorG", "colorB", "groupIndex");
        put(e, "^DerializeConstruction from connection GUID: (\\d+)", text, "remoteGuid");
        put(e, "^(C\\w+)::On(Enter|Exit)\\(\\)", text, "state", "transition");
        put(e, "^LoadBrowserSite: (\\S+)", text, "site");
        if (e.kind.equals("raknet.message")) {
            Matcher id = Pattern.compile("^(ID_[A-Z0-9_]+)(?:\\s*\\(\\s*(.*?)\\s*\\))?").matcher(text);
            if (id.find()) {
                e.fields.put("id", id.group(1));
                if (id.group(2) != null) e.fields.put("args", id.group(2));
            }
        }
        if (redact) {
            for (Map.Entry<String, Object> f : e.fields.entrySet()) {
                if (f.getValue() instanceof String) f.setValue(redactText((String) f.getValue()));
            }
        }
        return e;
    }

    private void put(Event e, String pattern, String text, String... names) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        if (!m.find()) return;
        for (int i = 0; i < names.length && i < m.groupCount(); i++) {
            String v = m.group(i + 1);
            if (v == null) continue;
            e.fields.put(names[i], v.matches("\\d{1,18}") ? (Object) Long.valueOf(v) : v);
        }
    }

    static String kindOf(String text) {
        if (text.startsWith("ID_CONNECTION_REQUEST_ACCEPTED")) return "raknet.connected";
        if (text.startsWith("ID_DISCONNECTION_NOTIFICATION")) return "raknet.disconnected";
        if (text.startsWith("ID_")) return "raknet.message";
        if (text.startsWith("Dropped message of type")) return "raknet.dropped";
        if (text.startsWith("Raknet startup") || text.startsWith("FindFirstFreePort")) return "raknet.startup";
        if (text.startsWith("NATPunchthrough") || text.contains("NATPunchthrough Server")
                || text.contains("NATPunchthrough server")) return "punchthrough";
        if (text.startsWith("Connecting IP:")) return "raknet.connecting";
        if (text.startsWith("UPNP") || text.startsWith("List of UPNP") || text.contains("UPnP device")) return "upnp";
        if (text.matches("(?s)^C\\w+::On(Enter|Exit)\\(\\).*")) return "state";
        if (text.startsWith("PlayerName:") || text.startsWith("Host Ip:") || text.startsWith("My Ip:")
                || text.startsWith("GUID:") || text.equals("Client") || text.equals("Host")) return "session";
        if (text.startsWith("Reserve:") || text.startsWith("Loading reserve") || text.startsWith("CReserve::")) return "world";
        if (text.startsWith("DerializeConstruction")) return "peer";
        if (text.startsWith("WINHTTP")) return "winhttp";
        if (text.startsWith("LoadBrowserSite:")) return "browser";
        if (BULK.matcher(text).find()) return "bulk";
        return "log";
    }

    // ------------------------------------------------------------ redaction

    /**
     * Every player handle in the file, found before anything is rewritten.
     * A handle is only recognisable where the engine labels one, but once known
     * it has to be replaced everywhere - including inside an HTTP path - so the
     * whole file is scanned up front rather than line by line.
     */
    private void collectHandles(List<String> lines) {
        Pattern named = Pattern.compile(
                "(?:PlayerName: |DerializeConstruction Name: |^Player )(\\S+?)(?: SetColor| Color:|\\s*$)");
        for (String line : lines) {
            Matcher m = named.matcher(line.replaceFirst("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\t", "").trim());
            if (m.find() && m.group(1).length() > 1) alias("player", m.group(1));
        }
    }

    private String redactText(String text) {
        String result = text;
        // Longest first: one handle can be a prefix of another.
        List<String> handles = new ArrayList<String>();
        for (String key : aliases.keySet()) if (key.startsWith("player:")) handles.add(key.substring(7));
        Collections.sort(handles, new Comparator<String>() {
            public int compare(String a, String b) { return b.length() - a.length(); }
        });
        for (String handle : handles) {
            result = result.replace(handle, aliases.get("player:" + handle));
        }
        Matcher m = IPV4.matcher(result);
        StringBuffer out = new StringBuffer();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(alias("ip", m.group(1))));
        m.appendTail(out);
        return out.toString();
    }

    /** A stable placeholder per distinct value, so relationships survive. */
    private String alias(String kind, String value) {
        String key = kind + ":" + value;
        String known = aliases.get(key);
        if (known != null) return known;
        int n = 1;
        for (String existing : aliases.keySet()) if (existing.startsWith(kind + ":")) n++;
        String placeholder = "<" + kind + "-" + n + ">";
        aliases.put(key, placeholder);
        return placeholder;
    }

    // -------------------------------------------------------------- journal

    List<Event> readJournal(File file) throws IOException {
        List<Event> events = new ArrayList<Event>();
        BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                Map<String, Object> record;
                try { record = Mods.object(Json.parse(line)); }
                catch (RuntimeException malformed) { continue; }
                Object when = record.get("t");
                if (!(when instanceof String)) continue;
                java.time.Instant at;
                try { at = java.time.Instant.parse((String) when); }
                catch (RuntimeException badTime) { continue; }
                String text = (str(record.get("method")) + " " + str(record.get("host")) + str(record.get("path"))).trim();
                Event e = new Event(at, "http", "http", redact ? redactText(text) : text);
                copy(e, record, "method", "host", "path", "responseStatus",
                        "clientPid", "clientProcess", "peer", "source", "bytes");
                events.add(e);
            }
        } finally {
            in.close();
        }
        return events;
    }

    private static void copy(Event e, Map<String, Object> record, String... keys) {
        for (String key : keys) if (record.get(key) != null) e.fields.put(key, record.get(key));
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    // --------------------------------------------------------------- report

    /** A plain-language summary of one merged timeline. */
    static String summarise(List<Event> events, File netlog, File journal) {
        StringBuilder out = new StringBuilder();
        Map<String, Integer> kinds = new TreeMap<String, Integer>();
        Map<String, Integer> messages = new TreeMap<String, Integer>();
        Map<String, Integer> dropped = new TreeMap<String, Integer>();
        Map<String, Integer> processes = new TreeMap<String, Integer>();
        List<Event> session = new ArrayList<Event>();
        int http = 0;
        for (Event e : events) {
            increment(kinds, e.kind);
            if (e.kind.equals("raknet.message")) increment(messages, String.valueOf(e.fields.get("id")));
            if (e.kind.equals("raknet.dropped")) {
                increment(dropped, "type " + e.fields.get("messageType") + ", size " + e.fields.get("size"));
            }
            if (e.source.equals("http")) {
                http++;
                Object who = e.fields.get("clientProcess");
                increment(processes, who == null ? "(unattributed)" : String.valueOf(who));
            }
            if (e.kind.equals("session") || e.kind.equals("raknet.startup") || e.kind.equals("punchthrough")
                    || e.kind.equals("raknet.connected") || e.kind.equals("raknet.disconnected")
                    || e.kind.equals("raknet.connecting") || e.kind.equals("peer")) session.add(e);
        }
        out.append("netlog : ").append(netlog == null ? "(none)" : netlog.getName()).append('\n');
        out.append("journal: ").append(journal == null ? "(none)" : journal.getName()).append('\n');
        if (!events.isEmpty()) {
            out.append("window : ").append(events.get(0).at).append("  ..  ")
               .append(events.get(events.size() - 1).at).append('\n');
        }
        out.append("events : ").append(events.size()).append(" total, ").append(http).append(" HTTP\n");

        out.append("\nMultiplayer session\n");
        if (session.isEmpty()) out.append("  none - no peer connection in this netlog.\n");
        for (Event e : session) {
            out.append("  ").append(e.at).append("  ").append(e.text.replace('\n', ' ')).append('\n');
        }

        out.append("\nHTTP requests by window\n");
        for (Map.Entry<String, Integer> e : processes.entrySet()) {
            out.append(String.format("  %6d  %s%n", e.getValue(), e.getKey()));
        }

        out.append("\nRakNet messages the engine handled (UDP 32303 - no bytes captured)\n");
        if (messages.isEmpty()) out.append("  none\n");
        for (Map.Entry<String, Integer> e : sortedByCount(messages)) {
            out.append(String.format("  %6d  %s%n", e.getValue(), e.getKey()));
        }

        if (!dropped.isEmpty()) {
            out.append("\nRakNet messages the engine dropped - unidentified, decode these first\n");
            for (Map.Entry<String, Integer> e : sortedByCount(dropped)) {
                out.append(String.format("  %6d  %s%n", e.getValue(), e.getKey()));
            }
        }

        out.append("\nEvent kinds\n");
        for (Map.Entry<String, Integer> e : sortedByCount(kinds)) {
            out.append(String.format("  %6d  %s%n", e.getValue(), e.getKey()));
        }
        return out.toString();
    }

    private static void increment(Map<String, Integer> counts, String key) {
        Integer had = counts.get(key);
        counts.put(key, had == null ? 1 : had + 1);
    }

    private static List<Map.Entry<String, Integer>> sortedByCount(Map<String, Integer> counts) {
        List<Map.Entry<String, Integer>> list = new ArrayList<Map.Entry<String, Integer>>(counts.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                int byCount = b.getValue().compareTo(a.getValue());
                return byCount != 0 ? byCount : a.getKey().compareTo(b.getKey());
            }
        });
        return list;
    }

    // --------------------------------------------------------------- newest

    static File newest(File dir, final String suffix, final String prefix) {
        File[] files = dir == null ? null : dir.listFiles(new FilenameFilter() {
            public boolean accept(File d, String name) {
                String lower = name.toLowerCase(Locale.ROOT);
                return lower.endsWith(suffix) && (prefix == null || lower.startsWith(prefix));
            }
        });
        File best = null;
        if (files != null) for (File f : files) if (best == null || f.lastModified() > best.lastModified()) best = f;
        return best;
    }

    // ------------------------------------------------------------------ build

    /** What one merge produced, for a caller that is not a command line. */
    static final class Result {
        final List<Event> events; final File netlog, journal, out; final String summary;
        Result(List<Event> events, File netlog, File journal, File out, String summary) {
            this.events=events; this.netlog=netlog; this.journal=journal; this.out=out; this.summary=summary;
        }
    }

    /**
     * Merge one netlog and one journal and write the timeline. Either source
     * may be null; both being null is the caller's mistake to report.
     */
    static Result build(File netlog, File journal, File out, boolean all, boolean redact) throws IOException {
        NetLog reader = new NetLog(redact);
        List<Event> events = new ArrayList<Event>();
        // The netlog is read first on purpose: it is where player handles are
        // named, and redaction can only scrub a handle it has already seen.
        if (netlog != null && netlog.isFile()) {
            for (Event e : reader.readNetlog(netlog)) if (all || !e.kind.equals("bulk")) events.add(e);
        }
        if (journal != null && journal.isFile()) events.addAll(reader.readJournal(journal));
        Collections.sort(events);

        StringBuilder ndjson = new StringBuilder();
        for (Event e : events) ndjson.append(Json.write(e.json(), 0)).append('\n');
        Preservation.atomic(out, ndjson.toString().getBytes(StandardCharsets.UTF_8));
        return new Result(events, netlog, journal, out, summarise(events, netlog, journal));
    }

    /** The default output name for a timeline written now. */
    static File defaultOutput(File base) {
        return new File(new File(base, "data/capture"),
                "timeline-" + java.time.LocalDateTime.now().toString().replace(':', '-') + ".ndjson");
    }

    // ----------------------------------------------------------------- main

    static int run(File base, String[] args) throws IOException {
        File netlog = null, journal = null, out = null;
        boolean all = false, redact = false;
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--all")) all = true;
            else if (a.equals("--redact")) redact = true;
            else if (a.equals("--netlog") && i + 1 < args.length) netlog = new File(args[++i]);
            else if (a.equals("--journal") && i + 1 < args.length) journal = new File(args[++i]);
            else if (a.equals("--out") && i + 1 < args.length) out = new File(args[++i]);
            else { System.err.println("Unknown option: " + a); return 2; }
        }
        if (netlog == null) netlog = newest(new File(base, "../game"), ".netlog", null);
        if (journal == null) journal = newest(new File(base, "data/capture"), ".ndjson", "session-");
        if (netlog == null && journal == null) {
            System.err.println("Nothing to read: no .netlog in ..\\game and no session journal in data\\capture.");
            return 1;
        }

        if (out == null) out = defaultOutput(base);
        Result result = build(netlog, journal, out, all, redact);
        System.out.println(result.summary);
        System.out.println("timeline written to " + result.out.getPath());
        if (!redact) {
            System.out.println("It contains real addresses and player handles. Use --redact before sharing it.");
        }
        return 0;
    }
}
