package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Regression tests for the capture-attribution work: journal schema 3, the
 * loopback TCP table that says which window sent a request, and the netlog
 * reader that puts UDP gameplay events on the journal's timescale.
 *
 * Everything here runs on synthetic input. No game, no network, no real
 * capture and no official server is involved.
 */
public final class CaptureTests {
    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("hunter-capture-tests-");
        int passed = 0;
        try {
            passed += journalSchema(temp);
            passed += headerFiltering();
            passed += tcpTable();
            passed += processList();
            passed += netlogParsing(temp);
            passed += netlogDayRollover(temp);
            passed += timelineMerge(temp);
            passed += consoleStatus(temp);
            passed += batchFilesAreCrlf();
            System.out.println("PASS: " + passed + " capture/attribution regression groups");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(temp)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
            }
        }
    }

    /** Schema 3 keeps every schema 2 field and adds the attribution ones. */
    private static int journalSchema(Path temp) throws Exception {
        File journal = temp.resolve("schema.ndjson").toFile();
        Map<String,List<String>> request = new LinkedHashMap<String,List<String>>();
        request.put("X-Hun-Session", Arrays.asList("abc123"));
        request.put("User-Agent", Arrays.asList("Mozilla/5.0 CEF"));
        Map<String,List<String>> response = new LinkedHashMap<String,List<String>>();
        response.put("Content-Type", Arrays.asList("application/json"));

        byte[] body = { (byte) 255, 0, 13, 10 };
        CaptureJournal.append(journal, "POST", "api.thehunter.com", "/v1/Launch/join", "abc123",
                body, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), "live",
                request, response, "127.0.0.1:54321", Integer.valueOf(4242), "theHunter.exe");

        Map<String,Object> record = Mods.object(Json.parse(read(journal).trim()));
        check(((Number) record.get("schemaVersion")).intValue() == 3, "Schema version not bumped");
        check(Arrays.equals(body, Base64.getDecoder().decode((String) record.get("bodyBase64"))), "Binary request corrupted");
        check(record.get("body") == null, "Invalid UTF8 treated as text");
        check("127.0.0.1:54321".equals(record.get("peer")), "Peer address lost");
        check(((Number) record.get("clientPid")).intValue() == 4242, "Client PID lost");
        check("theHunter.exe".equals(record.get("clientProcess")), "Client process lost");

        Map<String,Object> headers = Mods.object(record.get("requestHeaders"));
        check(headers.containsKey("X-Hun-Session"), "Session header dropped");
        // The whole point of capturing headers is replay: the token must survive.
        check(((List<?>) headers.get("X-Hun-Session")).get(0).equals("abc123"), "Session token not preserved verbatim");
        check(Mods.object(record.get("responseHeaders")).containsKey("Content-Type"), "Response header dropped");

        // A schema 2 caller still works and simply omits the new fields.
        CaptureJournal.append(journal, "GET", "api.thehunter.com", "/v1/Me/me", null,
                new byte[0], 200, "application/json", new byte[0], "emulator");
        List<String> lines = Files.readAllLines(journal.toPath(), StandardCharsets.UTF_8);
        check(lines.size() == 2, "Second record lost");
        Map<String,Object> plain = Mods.object(Json.parse(lines.get(1)));
        check(plain.get("requestHeaders") == null && plain.get("clientPid") == null, "Unknown attribution written as a value");
        return 1;
    }

    /** Header names arrive from the network and must not become JSON keys unchecked. */
    private static int headerFiltering() {
        Map<String,List<String>> raw = new LinkedHashMap<String,List<String>>();
        raw.put("Good-Header", Arrays.asList("1"));
        raw.put("bad header", Arrays.asList("2"));
        raw.put("worse\":{", Arrays.asList("3"));
        raw.put("Null-Valued", null);
        Map<String,Object> cleaned = CaptureJournal.headers(raw);
        check(cleaned.size() == 1 && cleaned.containsKey("good-header"), "Header filtering or case-insensitivity wrong");
        check(CaptureJournal.headers(null) == null, "Absent headers became an empty object");
        return 1;
    }

    /** netstat columns, on a localized Windows and with IPv6 rows. */
    private static int tcpTable() {
        List<String> output = Arrays.asList(
                "",
                "Aktive Verbindungen",
                "  Proto  Lokale Adresse     Remoteadresse      Status           PID",
                "  TCP    127.0.0.1:54321    127.0.0.1:443      HERGESTELLT      4242",
                "  TCP    127.0.0.1:443      127.0.0.1:54321    HERGESTELLT      99",
                "  TCP    [::1]:54999        [::1]:443          ESTABLISHED      777",
                "  TCP    0.0.0.0:443        0.0.0.0:0          ABHÖREN          99",
                "  UDP    0.0.0.0:32303      *:*                                 5555",
                "  garbage line");
        Map<Integer,Integer> table = ClientAttribution.tcpTable(output, 99);
        check(table.get(54321) != null && table.get(54321) == 4242, "Loopback client port not attributed");
        check(table.get(54999) != null && table.get(54999) == 777, "IPv6 loopback row not parsed");
        check(!table.containsKey(443), "The recorder's own sockets were attributed to a game window");
        check(!table.containsKey(32303), "A UDP row was read as TCP");
        check(ClientAttribution.parseTcpLine("  garbage line") == null, "Garbage accepted as a row");
        check(ClientAttribution.portOf("127.0.0.1:54321") == 54321, "IPv4 port not read");
        check(ClientAttribution.portOf("[::1]:54999") == 54999, "IPv6 port not read");
        check(ClientAttribution.portOf("nonsense") == -1, "Portless address accepted");
        return 1;
    }

    /** tasklist CSV, including an image name containing a comma. */
    private static int processList() {
        List<String> row = ClientAttribution.csv("\"theHunter.exe\",\"4242\",\"Console\",\"1\",\"123,456 K\"");
        check(row.size() == 5, "CSV field count wrong: " + row);
        check(row.get(0).equals("theHunter.exe") && row.get(1).equals("4242"), "CSV fields wrong: " + row);
        check(row.get(4).equals("123,456 K"), "Quoted comma split the field");
        check(ClientAttribution.csv("\"a\"\"b\",\"1\"").get(0).equals("a\"b"), "Escaped quote not unescaped");
        return 1;
    }

    /** The netlog reader's classification and field extraction. */
    private static int netlogParsing(Path temp) throws Exception {
        File log = temp.resolve("4242_20260919_2354.netlog").toFile();
        write(log, join(
                "23:54:11.214\tLog initialized at local time: TZ() 09:54:11.212 + Bias(-600)min = UTC",
                "23:54:11.215\t{",
                "\t\"game_version\": 2026081804",
                "}",
                "23:54:21.643\tPlayerName: SomeHunter",
                "23:54:21.643\tHost Ip: 198.51.100.7|32303",
                "23:54:29.114\tRaknet startup on port 32303. Max connections: 2. Timeout(s): 30",
                "23:54:29.139\tConnecting IP: punchthrough.thehunter.com port: 9090",
                "23:54:31.674\tNATPunchthrough SUCCEEDED - remote guid: 123456789012345678 remote ip: 198.51.100.7|32303",
                "23:54:31.887\tID_CONNECTION_REQUEST_ACCEPTED from: 198.51.100.7|32303 GUID: 123456789012345678 (uint: 1000000001)",
                "23:54:31.954\tReserve: 6, Time of day: 13.94, Weather time: 276297.06",
                "23:55:00.000\tID_GAME_ANIMAL_RESET_SPOOK_TYPE ( 62 - 606 ) ",
                "23:55:01.000\tDropped message of type 187, size 85",
                "23:55:02.000\tAnimal selected for spawn:    guid:1, Status:ROAMING"));

        List<NetLog.Event> events = new NetLog(false).readNetlog(log);
        Map<String,NetLog.Event> byKind = new LinkedHashMap<String,NetLog.Event>();
        for (NetLog.Event e : events) if (!byKind.containsKey(e.kind)) byKind.put(e.kind, e);

        check(events.size() == 12, "Wrong event count: " + events.size());
        // The untimestamped version block folds into the entry above it.
        check(events.get(1).text.contains("game_version"), "Continuation line lost");

        NetLog.Event startup = byKind.get("raknet.startup");
        check(startup != null && ((Number) startup.fields.get("maxConnections")).intValue() == 2,
                "Max connections not extracted - this is what separates a hunt from singleplayer");
        check(((Number) startup.fields.get("port")).intValue() == 32303, "RakNet port not extracted");

        NetLog.Event punch = byKind.get("punchthrough");
        check(punch != null && "SUCCEEDED".equals(punch.fields.get("result")), "Punchthrough result not extracted");
        check("198.51.100.7".equals(punch.fields.get("remoteIp")), "Peer address not extracted");

        NetLog.Event dropped = byKind.get("raknet.dropped");
        check(dropped != null && ((Number) dropped.fields.get("messageType")).intValue() == 187, "Dropped type not extracted");
        check(((Number) dropped.fields.get("size")).intValue() == 85, "Dropped size not extracted");

        NetLog.Event world = byKind.get("world");
        check(world != null && ((Number) world.fields.get("reserve")).intValue() == 6, "Reserve not extracted");

        NetLog.Event message = byKind.get("raknet.message");
        check(message != null && "ID_GAME_ANIMAL_RESET_SPOOK_TYPE".equals(message.fields.get("id")), "Message id not extracted");
        check("62 - 606".equals(message.fields.get("args")), "Message arguments not extracted");

        check(byKind.containsKey("bulk"), "Per-frame spam not classified as bulk");
        check(byKind.get("raknet.connected") != null, "Peer connection not classified");

        // Timestamps are UTC and the date comes from the file name.
        check(events.get(0).at.toString().startsWith("2026-09-19T23:54:11.214"), "Netlog instant wrong: " + events.get(0).at);

        // Redaction keeps distinct values distinct, and covers handles as well
        // as addresses - a handle identifies a real person more than an IP does.
        NetLog redactor = new NetLog(true);
        List<NetLog.Event> redacted = redactor.readNetlog(log);
        StringBuilder rendered = new StringBuilder();
        for (NetLog.Event e : redacted) rendered.append(Json.write(e.json(), 0)).append('\n');
        String text = rendered.toString();
        check(!text.contains("198.51.100.7"), "Redaction left a real address in the timeline");
        check(!text.contains("SomeHunter"), "Redaction left a player handle in the timeline");
        check(text.contains("<player-1>"), "Handle not replaced by a stable placeholder");
        for (NetLog.Event e : redacted) {
            if (e.kind.equals("punchthrough")) check("<ip-1>".equals(e.fields.get("remoteIp")), "Redacted field not aliased: " + e.fields);
        }
        // Handles found in the netlog must also be scrubbed from journal records.
        File handleJournal = temp.resolve("session-handle.ndjson").toFile();
        Files.write(handleJournal.toPath(), (Json.write(pathRecord("/v1/Public_user/getByHostname?handle=SomeHunter"), 0) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        List<NetLog.Event> fromJournal = redactor.readJournal(handleJournal);
        check(!fromJournal.get(0).text.contains("SomeHunter"), "Handle survived in an HTTP path: " + fromJournal.get(0).text);
        return 1;
    }

    private static Map<String,Object> pathRecord(String path) {
        Map<String,Object> record = new LinkedHashMap<String,Object>();
        record.put("t", "2026-09-19T23:55:03.000Z");
        record.put("method", "GET");
        record.put("host", "api.thehunter.com");
        record.put("path", path);
        return record;
    }

    /** Only a time of day is logged, so a hunt across midnight must not go backwards. */
    private static int netlogDayRollover(Path temp) throws Exception {
        File log = temp.resolve("4242_20260919_2359.netlog").toFile();
        write(log, join("23:59:59.000\tPlayerName: Before", "00:00:01.000\tPlayerName: After"));
        List<NetLog.Event> events = new NetLog(false).readNetlog(log);
        check(events.get(0).at.toString().startsWith("2026-09-19T23:59:59"), "First instant wrong");
        check(events.get(1).at.toString().startsWith("2026-09-20T00:00:01"), "Midnight rollover not applied: " + events.get(1).at);
        check(events.get(0).at.isBefore(events.get(1).at), "Timeline went backwards across midnight");
        try { NetLog.startDate("not-a-netlog.txt"); throw new AssertionError("Bad netlog name accepted"); }
        catch (IOException expected) { /* the date has to come from somewhere */ }
        return 1;
    }

    /** The merge interleaves both sources in time order and counts attribution. */
    private static int timelineMerge(Path temp) throws Exception {
        File log = temp.resolve("4242_20260920_0010.netlog").toFile();
        write(log, join("00:10:05.000\tID_GAME_ON_ANIMAL_HIT", "00:10:07.000\tID_GAME_PLAYER_SPAWN"));

        File journal = temp.resolve("session-merge.ndjson").toFile();
        Map<String,List<String>> headers = new LinkedHashMap<String,List<String>>();
        headers.put("User-Agent", Arrays.asList("CEF"));
        appendAt(journal, "2026-09-20T00:10:06.000Z", "theHunter.exe");
        appendAt(journal, "2026-09-20T00:10:08.000Z", null);

        NetLog reader = new NetLog(false);
        List<NetLog.Event> events = new ArrayList<NetLog.Event>(reader.readNetlog(log));
        events.addAll(reader.readJournal(journal));
        Collections.sort(events);

        check(events.size() == 4, "Merged event count wrong: " + events.size());
        check(events.get(0).source.equals("netlog") && events.get(1).source.equals("http")
                && events.get(2).source.equals("netlog") && events.get(3).source.equals("http"),
                "Sources not interleaved by time: " + sources(events));

        String report = NetLog.summarise(events, log, journal);
        check(report.contains("ID_GAME_ON_ANIMAL_HIT"), "Handled messages missing from the report");
        check(report.contains("theHunter.exe"), "Attributed window missing from the report");
        check(report.contains("(unattributed)"), "Unattributed requests silently counted as attributed");
        return 1;
    }

    /**
     * The capture console's status block. It runs headless here: the point is
     * what the window claims, and the one claim that matters is the warning
     * for a hunt whose peer traffic nothing is recording.
     */
    private static int consoleStatus(Path temp) throws Exception {
        CaptureConsole.Status s = new CaptureConsole.Status();
        s.recorderMode = null;
        s.engine = false;
        String idle = CaptureConsole.statusText(s);
        check(idle.contains("HTTP recorder") && idle.contains("not running"), "Stopped recorder not reported");
        check(idle.contains("[   ] UDP capture"), "Absent UDP capture not reported as off");
        check(!idle.contains("going unrecorded"), "Warned about an unrecorded hunt with no hunt running");

        // A hunt running with no packet capture is the case that silently
        // loses the only copy of the data, so it has to be called out.
        s.engine = true;
        String hunting = CaptureConsole.statusText(s);
        check(hunting.contains("UDP 32303 is live now"), "Running game window not reported");
        check(hunting.contains("A hunt is running and its peer traffic is going unrecorded."),
                "No warning for an unrecorded hunt:\n" + hunting);

        // Once a capture is running the warning must go away again.
        File etl = temp.resolve("udp-test.etl").toFile();
        Files.write(etl.toPath(), new byte[2 * 1048576]);
        s.etl = etl;
        s.recorderMode = "live";
        String covered = CaptureConsole.statusText(s);
        check(covered.contains("[on ] UDP capture") && covered.contains("udp-test.etl (2.0 MB)"),
                "Running capture not reported with its size:\n" + covered);
        check(!covered.contains("going unrecorded"), "Warned although a capture is running");
        check(covered.contains("running, live mode"), "Live recorder mode not reported");

        // The marker file capture_udp.cmd writes is the only unelevated way to
        // know pktmon is running, so an absent or empty one must read as "off".
        File base = temp.resolve("console-base").toFile();
        File data = new File(base, "data");
        File marker = new File(data, "capture/udp/current.txt");
        check(CaptureConsole.currentEtl(base, data) == null, "Missing marker read as a running capture");
        Files.createDirectories(marker.toPath().getParent());
        Files.write(marker.toPath(), "   \n".getBytes(StandardCharsets.ISO_8859_1));
        check(CaptureConsole.currentEtl(base, data) == null, "Blank marker read as a running capture");
        Files.write(marker.toPath(), "data\\capture\\udp\\udp-1.etl\n".getBytes(StandardCharsets.ISO_8859_1));
        File resolved = CaptureConsole.currentEtl(base, data);
        check(resolved != null && resolved.getName().equals("udp-1.etl"),
                "Marker path not resolved against the toolkit root: " + resolved);

        // Nothing is listening on a port the recorder does not hold.
        check(CaptureConsole.recorderMode() == null || CaptureConsole.recorderMode().length() > 0,
                "Recorder probe returned an empty mode");
        return 1;
    }

    /**
     * Every .cmd file must use CRLF.
     *
     * cmd.exe reads a batch file by byte offset, so with bare LF endings a
     * `goto` resumes at the wrong place and silently swallows the first
     * command after the label. That is not theoretical: hosts_on.cmd lost its
     * `gameserver.thehunter.com` line this way, and nothing failed loudly -
     * the redirect was simply absent and traffic bypassed the recorder.
     */
    private static int batchFilesAreCrlf() throws Exception {
        File root = toolkitRoot();
        if (root == null) {
            System.out.println("  (skipped .cmd line-ending check: toolkit root not found from "
                    + System.getProperty("user.dir") + ")");
            return 0;
        }
        List<File> offenders = new ArrayList<File>();
        int checked = 0;
        for (String dir : new String[] { "scripts", "java", "certs" }) {
            File[] files = new File(root, dir).listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.getName().toLowerCase(Locale.ROOT).endsWith(".cmd")) continue;
                checked++;
                byte[] bytes = Files.readAllBytes(f.toPath());
                if (bareLineFeeds(bytes) > 0) offenders.add(f);
            }
        }
        check(checked > 0, "No .cmd files found under " + root + " - the check would pass vacuously");
        check(offenders.isEmpty(), "Batch files with bare LF endings (cmd's goto will misbehave): " + offenders);
        return 1;
    }

    private static int bareLineFeeds(byte[] bytes) {
        int bare = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\n' && (i == 0 || bytes[i - 1] != '\r')) bare++;
        }
        return bare;
    }

    /** Walk up from the working directory looking for the toolkit layout. */
    private static File toolkitRoot() {
        File dir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (int up = 0; up < 4 && dir != null; up++, dir = dir.getParentFile()) {
            if (new File(dir, "scripts").isDirectory() && new File(dir, "java").isDirectory()) return dir;
        }
        return null;
    }

    // ------------------------------------------------------------- helpers

    private static void appendAt(File journal, String instant, String process) throws IOException {
        // CaptureJournal stamps "now", so a fixed-time record is built directly.
        Map<String,Object> record = new LinkedHashMap<String,Object>();
        record.put("schemaVersion", 3L);
        record.put("t", instant);
        record.put("method", "POST");
        record.put("host", "api.thehunter.com");
        record.put("path", "/v1/Network/list");
        record.put("responseStatus", 200L);
        record.put("clientProcess", process);
        Files.write(journal.toPath(), (Json.write(record, 0) + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String sources(List<NetLog.Event> events) {
        StringBuilder sb = new StringBuilder();
        for (NetLog.Event e : events) sb.append(e.source).append('@').append(e.at).append(' ');
        return sb.toString();
    }

    private static String join(String... lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) sb.append(line).append('\n');
        return sb.toString();
    }

    private static void write(File file, String text) throws IOException {
        Files.write(file.toPath(), text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
