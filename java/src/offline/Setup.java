package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything the tool needs to know about the machine it is running on:
 * where the game lives, whether the hosts entries and the CA are in place,
 * whether the ports are free, and whether there is a profile to serve.
 *
 * Kept apart from the UI so the same checks can run headless (--check).
 */
public final class Setup {

    private Setup() { }

    /** The hostnames the game resolves. All of them must point at this PC. */
    public static final String[] HOSTNAMES = {
            "gameserver.thehunter.com",
            "apiv2.thehunter.com",
            "api.thehunter.com",
            "www.thehunter.com",
            "static.thehunter.com",
            "avatar.thehunter.com",
            "map.thehunter.com",
            "punchthrough.thehunter.com",
            "gameserver.thehunterbeta.com",
            "apiv2.thehunterbeta.com",
            "static.thehunterbeta.com",
            "avatar.thehunterbeta.com",
            "map.thehunterbeta.com",
    };

    /**
     * The domain used for the client's own local environment.
     *
     * theHunter.exe decides which environment it is in by searching the connect
     * URL's host for "thehunter" (PROTOCOL.md section 2). A domain without that
     * substring drops it into the local environment, where the in-game UI stops
     * calling the server. These names are optional - live mode is the verified
     * path - so they are checked but never blocking.
     */
    public static final String LOCAL_DOMAIN = "huntoffline.test";

    public static final String[] LOCAL_HOSTNAMES = {
            "gameserver." + LOCAL_DOMAIN,
            "apiv2." + LOCAL_DOMAIN,
            "api." + LOCAL_DOMAIN,
            "www." + LOCAL_DOMAIN,
            "static." + LOCAL_DOMAIN,
            "avatar." + LOCAL_DOMAIN,
            "map." + LOCAL_DOMAIN,
    };

    public static final String HOSTS_MARKER = "theHunter offline emulator";
    public static final String CA_NAME = "theHunter Offline CA";

    /**
     * The toolkit folder that holds certs\, data\, mods\ and logs\.
     *
     * -Doffline.home wins (the elevated helper is started with it); then the
     * packaged .exe's own folder, which jpackage reports in jpackage.app-path -
     * a shortcut or a "Run as" can start it from any working directory; then
     * the working directory, which is what java\run.cmd sets up.
     */
    public static File home() {
        String explicit = System.getProperty("offline.home");
        if (explicit != null && !explicit.isEmpty()) return new File(explicit).getAbsoluteFile();
        String app = System.getProperty("jpackage.app-path");
        if (app != null && !app.isEmpty()) {
            File dir = new File(app).getAbsoluteFile().getParentFile();
            if (dir != null) return dir;
        }
        return new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
    }

    // --------------------------------------------------------------- checks

    /** One line of the readiness report. */
    public static final class Check {
        public final String name;
        public final boolean ok;
        public final String detail;
        /** True when the game simply will not start until this is fixed. */
        public final boolean blocking;

        public Check(String name, boolean ok, String detail, boolean blocking) {
            this.name = name;
            this.ok = ok;
            this.detail = detail;
            this.blocking = blocking;
        }

        @Override public String toString() {
            return (ok ? "[ OK ] " : (blocking ? "[FAIL] " : "[warn] ")) + name + " - " + detail;
        }
    }

    public static List<Check> checkAll(File baseDir, File gameExe) {
        return checkAll(baseDir, gameExe, false);
    }

    /**
     * @param emulatorRunning true when this tool already holds 80/443 - otherwise
     *                        the port check reports our own server as a conflict
     */
    public static List<Check> checkAll(File baseDir, File gameExe, boolean emulatorRunning) {
        List<Check> out = new ArrayList<Check>();

        File snap = new File(new File(baseDir, "data"), EmuServer.SNAPSHOT);
        out.add(new Check("Profile snapshot",
                snap.isFile() && snap.length() > 1024,
                snap.isFile() ? describeSnapshot(snap)
                              : "missing - capture it before the servers close (data\\" + EmuServer.SNAPSHOT + ")",
                true));

        String[] miss = missingHostnames();
        out.add(new Check("Hosts redirect",
                miss.length == 0,
                miss.length == 0 ? "all " + HOSTNAMES.length + " names point at 127.0.0.1"
                                 : miss.length + " missing (" + miss[0]
                                   + (miss.length > 1 ? ", ..." : "") + ") - press \"Set up this PC\"",
                true));

        File caCrt = new File(baseDir, "certs/ca.crt");
        boolean ca = caInstalled(caCrt);
        out.add(new Check("Local CA certificate", ca,
                ca ? "the CA in certs\\ is the one Windows trusts"
                   : "certs\\ca.crt is NOT trusted by Windows yet - press \"Set up this PC\"",
                true));

        File p12 = new File(baseDir, "certs/server.p12");
        String certDetail = "not created yet - \"Set up this PC\" creates it";
        boolean certOk = false;
        if (p12.isFile()) {
            long days = certDaysLeft(new File(baseDir, "certs/ca.crt"));
            certOk = days < 0 || days > 30;
            certDetail = days < 0 ? "present" : days > 0
                    ? "valid for another " + days + " days (" + (days / 365) + " years)"
                    : "EXPIRED - press \"Repair setup\" to make new certificates";
        }
        out.add(new Check("Server certificate", certOk, certDetail, true));

        boolean free = emulatorRunning || portsFree();
        String portDetail;
        if (emulatorRunning) {
            portDetail = "in use by this tool's emulator - that is what they are for";
        } else if (free) {
            portDetail = "free";
        } else {
            String who = whoHasPort(80);
            portDetail = "in use by " + (who == null ? "another program" : who)
                    + " - the emulator cannot start";
        }
        out.add(new Check("Ports 80 and 443", free, portDetail, true));

        boolean game = gameExe != null && gameExe.isFile();
        out.add(new Check("Game executable", game,
                game ? gameExe.getAbsolutePath() : "theHunter.exe not found - point the tool at it",
                true));

        boolean steam = steamRunning();
        out.add(new Check("Steam", steam,
                steam ? "running" : "not running - the game checks ownership through Steam",
                false));

        boolean localHosts = localHostsReady();
        out.add(new Check("Local-mode names (optional)", localHosts,
                localHosts ? "*." + LOCAL_DOMAIN + " redirected - experimental local mode available"
                           : "not present - only needed for the experimental local mode",
                false));

        return out;
    }

    // ------------------------------------------------------------ snapshots

    /** A one-line human description of whose profile this is and how old it is. */
    public static String describeSnapshot(File snap) {
        try {
            byte[] head = readHead(snap, 4096);
            String s = new String(head, StandardCharsets.UTF_8);
            String handle = firstGroup(s, "\"handle\"\\s*:\\s*\"([^\"]*)\"");
            String user = firstGroup(s, "\"user_id\"\\s*:\\s*(\\d+)");
            String when = new SimpleDateFormat("yyyy-MM-dd").format(new Date(snap.lastModified()));
            StringBuilder sb = new StringBuilder();
            sb.append(handle == null ? "unknown hunter" : handle);
            if (user != null) sb.append(" (id ").append(user).append(')');
            sb.append(", ").append(snap.length() / 1024).append(" KB, ").append(when);
            return sb.toString();
        } catch (IOException e) {
            return "unreadable: " + e.getMessage();
        }
    }

    /**
     * Copy the game's freshly downloaded account state into the toolkit.
     * The previous snapshot, if any, is kept with a timestamp - losing a good
     * capture to a bad one is unrecoverable after the servers close.
     */
    public static String captureSnapshot(File gameDir, File dataDir) throws IOException {
        File src = new File(gameDir, EmuServer.SNAPSHOT);
        if (!src.isFile()) {
            throw new IOException("the game has not cached a profile yet:\n" + src
                    + "\n\nStart the game normally (Steam > Play), reach the main menu,"
                    + " quit, then capture again.");
        }
        if (src.length() < 1024) {
            throw new IOException("the cached profile looks empty (" + src.length()
                    + " bytes) - start the game online once more and try again.");
        }
        String body = new String(readHead(src, 8192), StandardCharsets.UTF_8);
        if (firstGroup(body, "\"handle\"\\s*:\\s*\"([^\"]*)\"") == null) {
            throw new IOException("that file does not look like an account snapshot"
                    + " (no \"handle\" in the first 8 KB).");
        }

        if (!dataDir.isDirectory() && !dataDir.mkdirs()) {
            throw new IOException("cannot create " + dataDir);
        }
        File dst = new File(dataDir, EmuServer.SNAPSHOT);
        if (dst.isFile()) {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            File keep = new File(dataDir, EmuServer.SNAPSHOT + "." + stamp + ".bak");
            Files.copy(dst.toPath(), keep.toPath());
        }
        Files.copy(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        // The capture becomes the new pristine original that edits build on.
        File orig = new File(dataDir, EmuServer.SNAPSHOT + ".orig");
        Files.copy(src.toPath(), orig.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        return "captured " + (src.length() / 1024) + " KB - " + describeSnapshot(dst);
    }

    // ---------------------------------------------------------------- hosts

    public static File hostsFile() {
        String root = System.getenv("SystemRoot");
        if (root == null || root.isEmpty()) root = "C:\\Windows";
        return new File(root, "System32\\drivers\\etc\\hosts");
    }

    public static String readHosts() {
        try {
            return new String(Files.readAllBytes(hostsFile().toPath()), StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            return null;
        }
    }

    /** True when the optional local-mode names are redirected here too. */
    public static boolean localHostsReady() {
        return missingFrom(LOCAL_HOSTNAMES).length == 0;
    }

    /** Hostnames the game needs that are not redirected to this PC yet. */
    public static String[] missingHostnames() {
        return missingFrom(HOSTNAMES);
    }

    private static String[] missingFrom(String[] wanted) {
        String hosts = readHosts();
        if (hosts == null) return wanted.clone();
        Set<String> mapped = new LinkedHashSet<String>();
        for (String raw : hosts.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;
            if (!parts[0].equals("127.0.0.1") && !parts[0].equals("::1")) continue;
            for (int i = 1; i < parts.length; i++) {
                if (parts[i].startsWith("#")) break;
                mapped.add(parts[i].toLowerCase());
            }
        }
        List<String> missing = new ArrayList<String>();
        for (String n : wanted) if (!mapped.contains(n)) missing.add(n);
        return missing.toArray(new String[0]);
    }

    public static boolean hostsActive() {
        return missingHostnames().length == 0;
    }

    // ------------------------------------------------------------ CA / cert

    /**
     * Is the CA in certs\ the one Windows actually trusts?
     *
     * Matching on the subject name is not enough: regenerating the CA produces
     * a new key under the same name, so a stale copy in the store looks like a
     * hit while nothing it signs will validate. Compare fingerprints instead,
     * and fall back to the name only when the file cannot be read.
     */
    public static boolean caInstalled() {
        return caInstalled(new File(".", "certs/ca.crt"));
    }

    /** Trusted in either root store: the machine one (current setup) or the user one (older installs). */
    public static boolean caInstalled(File caCrt) {
        return SystemSetup.caTrusted(caCrt);
    }

    /** SHA-1 fingerprint of a certificate file, lowercase hex, no separators. */
    public static String sha1Of(File crt) {
        if (crt == null || !crt.isFile()) return null;
        try (InputStream in = Files.newInputStream(crt.toPath())) {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
            byte[] d = java.security.MessageDigest.getInstance("SHA-1").digest(c.getEncoded());
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Does the server certificate carry this name in its SANs?
     *
     * Local mode uses a different domain, so a certificate generated before
     * that domain existed will be rejected by the client. Worth catching
     * before the game starts rather than after it fails to connect.
     */
    public static boolean certCovers(File baseDir, String domain) {
        File p12 = new File(baseDir, "certs/server.p12");
        if (!p12.isFile()) return false;
        try (InputStream in = Files.newInputStream(p12.toPath())) {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
            ks.load(in, "offline".toCharArray());
            java.util.Enumeration<String> aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                java.security.cert.Certificate c = ks.getCertificate(aliases.nextElement());
                if (!(c instanceof java.security.cert.X509Certificate)) continue;
                java.util.Collection<List<?>> sans =
                        ((java.security.cert.X509Certificate) c).getSubjectAlternativeNames();
                if (sans == null) continue;
                for (List<?> san : sans) {
                    if (san.size() < 2) continue;
                    String name = String.valueOf(san.get(1)).toLowerCase();
                    if (name.equals(domain) || name.equals("*." + domain)) return true;
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    /** Days until the CA expires, or -1 when it cannot be read. */
    public static long certDaysLeft(File caCrt) {
        if (!caCrt.isFile()) return -1;
        try (InputStream in = Files.newInputStream(caCrt.toPath())) {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
            long ms = c.getNotAfter().getTime() - System.currentTimeMillis();
            return Math.max(0, ms / 86_400_000L);
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- ports

    public static boolean portsFree() {
        return portFree(80) && portFree(443);
    }

    public static boolean portFree(int port) {
        ServerSocket s = null;
        try {
            s = new ServerSocket();
            s.setReuseAddress(false);
            s.bind(new InetSocketAddress(port), 1);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (IOException ignore) { }
        }
    }

    /** Best-effort "what is holding port 80", for the error message. */
    public static String whoHasPort(int port) {
        String netstat = exec(5000, "netstat", "-ano", "-p", "TCP");
        if (netstat == null) return null;
        Pattern listen = Pattern.compile("^\\s*TCP\\s+\\S+:" + port + "\\s+\\S+\\s+LISTENING\\s+(\\d+)",
                Pattern.MULTILINE);
        Matcher m = listen.matcher(netstat);
        if (!m.find()) return null;
        String pid = m.group(1);
        String tasks = exec(5000, "tasklist", "/FI", "PID eq " + pid, "/NH", "/FO", "CSV");
        if (tasks != null) {
            Matcher t = Pattern.compile("^\"([^\"]+)\"").matcher(tasks.trim());
            if (t.find()) return t.group(1) + " (pid " + pid + ")";
        }
        return "pid " + pid;
    }

    /** This PC's LAN address, for telling a second machine where to connect. */
    public static String lanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (java.net.SocketException ignore) { }
        return "";
    }

    // ----------------------------------------------------------- game/steam

    public static boolean steamRunning() {
        String out = exec(5000, "tasklist", "/FI", "IMAGENAME eq steam.exe", "/NH");
        return out != null && out.toLowerCase().contains("steam.exe");
    }

    /**
     * Find theHunter.exe: next to the toolkit first, then through Steam's own
     * library list, then the usual drive letters.
     */
    public static File findGameExe(File baseDir) {
        List<File> tries = new ArrayList<File>();
        tries.add(new File(baseDir, "../game/theHunter.exe"));
        tries.add(new File(baseDir, "game/theHunter.exe"));
        for (File lib : steamLibraries()) {
            tries.add(new File(lib, "steamapps/common/theHunter/game/theHunter.exe"));
        }
        String[] guesses = {
                "C:/Program Files (x86)/Steam/steamapps/common/theHunter/game/theHunter.exe",
                "C:/SteamLibrary/steamapps/common/theHunter/game/theHunter.exe",
                "D:/SteamLibrary/steamapps/common/theHunter/game/theHunter.exe",
                "E:/SteamLibrary/steamapps/common/theHunter/game/theHunter.exe",
        };
        for (String g : guesses) tries.add(new File(g));

        for (File f : tries) {
            if (f.isFile()) {
                try { return f.getCanonicalFile(); } catch (IOException e) { return f.getAbsoluteFile(); }
            }
        }
        return null;
    }

    /** Steam's install root plus every extra library folder it knows about. */
    public static List<File> steamLibraries() {
        List<File> out = new ArrayList<File>();
        File steam = steamRoot();
        if (steam == null) return out;
        out.add(steam);
        File vdf = new File(steam, "steamapps/libraryfolders.vdf");
        if (!vdf.isFile()) vdf = new File(steam, "config/libraryfolders.vdf");
        if (vdf.isFile()) {
            try {
                String text = new String(Files.readAllBytes(vdf.toPath()), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("\"path\"\\s*\"([^\"]+)\"").matcher(text);
                while (m.find()) {
                    File f = new File(m.group(1).replace("\\\\", "\\"));
                    if (f.isDirectory()) out.add(f);
                }
            } catch (IOException ignore) { }
        }
        return out;
    }

    public static File steamRoot() {
        String out = exec(4000, "reg", "query", "HKCU\\Software\\Valve\\Steam", "/v", "SteamPath");
        String path = out == null ? null : firstGroup(out, "SteamPath\\s+REG_SZ\\s+(.+)");
        if (path != null) {
            File f = new File(path.trim().replace('/', '\\'));
            if (f.isDirectory()) return f;
        }
        for (String guess : new String[] {
                "C:\\Program Files (x86)\\Steam", "C:\\Program Files\\Steam" }) {
            File f = new File(guess);
            if (f.isDirectory()) return f;
        }
        return null;
    }

    // ----------------------------------------------------------------- util

    private static byte[] readHead(File f, int max) throws IOException {
        byte[] buf = new byte[max];
        try (InputStream in = Files.newInputStream(f.toPath())) {
            int n = 0, r;
            while (n < max && (r = in.read(buf, n, max - n)) != -1) n += r;
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        }
    }

    private static String firstGroup(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /** Run a command and return its output, or null if it could not be run. */
    public static String exec(long timeoutMs, String... cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + timeoutMs;
            InputStream in = p.getInputStream();
            int r;
            while ((r = in.read(buf)) != -1) {
                bos.write(buf, 0, r);
                if (System.currentTimeMillis() > deadline) break;
            }
            return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }
}
