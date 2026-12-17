package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import com.sun.net.httpserver.HttpServer;

/**
 * Tests for the player-facing layer: certificate generation, the hosts-file
 * rewrite, remembered settings, profile selection, mod switches and the
 * elevation command line. Synthetic files in a temp folder only - no game,
 * no network beyond loopback, no change to this PC's hosts file or
 * certificate stores.
 */
public final class PlayerTests {
    private static int passed;
    private interface Check { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("hunter-player-tests-");
        try {
            test("generated certificates chain to the CA and cover every game name", () -> certificates(temp));
            test("emulator serves the generated identity; client trusting only ca.crt verifies game hosts, TLS 1.0-1.3", () -> tls(temp));
            test("regenerating keeps the previous pair as .bak and never writes a CA key", () -> regenerate(temp));
            test("hosts rewrite adds one block, keeps foreign lines and is idempotent", HostsTests::addAndRepeat);
            test("hosts rewrite removes only exact names, including legacy script output", HostsTests::removeLegacy);
            test("hosts rewrite switches between offline, live and off cleanly", HostsTests::switchModes);
            test("hosts write refuses a result that loses foreign entries; keeps a backup", () -> HostsTests.writeFile(temp));
            test("settings round-trip and clamp out-of-range values", () -> settings(temp));
            test("profiles list starter and newest capture per account; use() backs up", () -> profiles(temp));
            test("mod switch edits only enabled, keeps comments and BOM, falls back safely", () -> mods(temp));
            test("[key!=value] selects absent and different values only", PlayerTests::notEqualSelector);
            test("graphics become the game's own switches; netlog settings are read back", () -> graphics(temp));
            test("hunt start time and weather reach connect; heartbeat position feeds the assist", () -> huntStart(temp));
            test("2026102801+ www/v1 protocol: JWT refresh, hunter_gameclient RPCs and /client UI", () -> v1Protocol(temp));
            test("trainer menu install/uninstall restores gui_manager.py byte for byte", () -> trainer(temp));
            test("backup holds data and mods, never certificates or scratch files", () -> backup(temp));
            test("shipped mods add no fields, spare dogs and loners, change only ammunition", () -> shippedMods(temp));
            test("elevation command line quotes paths with spaces and quotes", PlayerTests::quoting);
            test("icon file is a valid multi-size ICO", PlayerTests::icon);
            test("launch argument selects live or local environment by host name", PlayerTests::connect);
            System.out.println("PASS: " + passed + " player regression groups");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(temp)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
            }
        }
    }

    // ---------------------------------------------------------- certificates

    private static void certificates(Path temp) throws Exception {
        File certs = temp.resolve("base/certs").toFile();
        String msg = CertGen.generate(certs);
        check(msg.contains("not kept"), "description should say the CA key was not kept: " + msg);
        X509Certificate ca = pemCert(new File(certs, "ca.crt"));
        check(ca.getSubjectX500Principal().getName().contains(Setup.CA_NAME), "CA subject");
        check(ca.getBasicConstraints() == 1, "CA pathlen should be 1, was " + ca.getBasicConstraints());
        boolean[] ku = ca.getKeyUsage();
        check(ku != null && ku[5] && ku[6] && !ku[0], "CA key usage should be keyCertSign+cRLSign");
        ca.verify(ca.getPublicKey());

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(new File(certs, "server.p12").toPath())) {
            ks.load(in, CertGen.PASSWORD.toCharArray());
        }
        Certificate[] chain = ks.getCertificateChain(CertGen.SERVER_ALIAS);
        check(chain != null && chain.length == 2, "server chain should be [server, CA]");
        X509Certificate server = (X509Certificate) chain[0];
        server.verify(ca.getPublicKey());
        check(chain[1].equals(ca), "chain CA differs from ca.crt");
        check(server.getBasicConstraints() == -1, "server cert must not be a CA");
        check(server.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"), "serverAuth EKU missing");
        List<String> names = new ArrayList<String>();
        Collection<List<?>> sans = server.getSubjectAlternativeNames();
        for (List<?> san : sans) names.add(String.valueOf(san.get(1)));
        for (String n : CertGen.DNS_NAMES) check(names.contains(n), "SAN missing " + n);
        check(names.contains("127.0.0.1"), "SAN missing 127.0.0.1");
        long years = (server.getNotAfter().getTime() - System.currentTimeMillis()) / (365L * 86_400_000L);
        check(years >= 99, "validity should be about 100 years, was " + years);
        check(server.getNotBefore().getTime() < System.currentTimeMillis(), "not yet valid");
        check(Setup.certCovers(certs.getParentFile(), "thehunter.com"), "certCovers thehunter.com");
        check(Setup.certCovers(certs.getParentFile(), Setup.LOCAL_DOMAIN), "certCovers local domain");
        check(CertGen.present(certs), "present()");
        check(Setup.sha1Of(new File(certs, "ca.crt")) != null, "sha1Of ca.crt");
    }

    private static void tls(Path temp) throws Exception {
        File base = temp.resolve("base").toFile();
        String oldHttp = System.getProperty("offline.httpPort"), oldHttps = System.getProperty("offline.httpsPort");
        String oldLegacy = System.getProperty("offline.legacyTls");
        System.setProperty("offline.httpPort", "0");
        System.setProperty("offline.httpsPort", "0");
        System.setProperty("offline.legacyTls", "true");
        EmuServer server = new EmuServer(base, new File(base, "logs/requests.log"));
        server.setCapture(false);
        try {
            server.start();
            check(server.loadedCertCovers("thehunter.com") && server.loadedCertCovers(Setup.LOCAL_DOMAIN),
                    "server loaded a certificate without the game names: " + server.loadedCertNames());
            Field https = EmuServer.class.getDeclaredField("https");
            https.setAccessible(true);
            int port = ((HttpServer) https.get(server)).getAddress().getPort();

            // Trust exactly what Windows is asked to trust: ca.crt, nothing else.
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("ca", pemCert(new File(base, "certs/ca.crt")));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);

            // A reply at all means the handshake and hostname check passed for that name.
            for (String host : new String[] { "gameserver.thehunter.com", "static.thehunterbeta.com",
                    "gameserver." + Setup.LOCAL_DOMAIN, "localhost" }) {
                String reply = exchange(ctx, host, port, null);
                check(reply.startsWith("HTTP/1.1 "), "HTTPS to " + host + " failed: " + reply);
            }
            for (String host : new String[] { "api.thehunter.com", "apiv2.thehunterbeta.com", "api." + Setup.LOCAL_DOMAIN }) {
                String reply = exchange(ctx, host, port, null);
                check(reply.startsWith("HTTP/1.1 200") && reply.contains("\"err\":0"), "API over HTTPS to " + host + ": " + reply);
            }
            for (String version : new String[] { "TLSv1", "TLSv1.1", "TLSv1.2" }) {
                String reply = exchange(ctx, "api.thehunter.com", port, version);
                check(reply.contains("\"err\":0"), version + " handshake failed: " + reply);
            }
            // The in-game UI (origin http://webgui) saves inventory moves with XHR.
            // Official reply: 200, literal null, Access-Control-Allow-Origin: *.
            Field http = EmuServer.class.getDeclaredField("http");
            http.setAccessible(true);
            int plainPort = ((HttpServer) http.get(server)).getAddress().getPort();
            try (Socket s = new Socket("127.0.0.1", plainPort)) {
                s.setSoTimeout(10000);
                String form = "mapping=%5B%5D&clonedItems=%5B%5D";
                s.getOutputStream().write(("POST /v1/Inventory/move_multiple2 HTTP/1.1\r\nHost: api.thehunter.com\r\n"
                        + "Origin: http://webgui\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: "
                        + form.length() + "\r\nConnection: close\r\n\r\n" + form).getBytes(StandardCharsets.US_ASCII));
                String reply = new String(Preservation.readBounded(s.getInputStream(), 65536), StandardCharsets.UTF_8);
                check(reply.startsWith("HTTP/1.1 200") && reply.toLowerCase().contains("access-control-allow-origin: *")
                        && reply.endsWith("\r\n\r\nnull"), "inventory move reply is not the official shape:\n" + reply);
            }
            boolean rejected;
            try {
                exchange(ctx, "www.example.com", port, null);
                rejected = false;
            } catch (IOException expected) {
                rejected = true;
            }
            check(rejected, "a name outside the certificate was accepted");
        } finally {
            server.stop();
            restore("offline.httpPort", oldHttp);
            restore("offline.httpsPort", oldHttps);
            restore("offline.legacyTls", oldLegacy);
        }
    }

    /** One request with SNI and hostname verification for host, over loopback. */
    private static String exchange(SSLContext ctx, String host, int port, String version) throws IOException {
        Socket plain = new Socket("127.0.0.1", port);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true)) {
            if (version != null) {
                s.setEnabledProtocols(new String[] { version });
                if (!version.equals("TLSv1.2")) s.setEnabledCipherSuites(new String[] { "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA" });
            }
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(p);
            s.setSoTimeout(10000);
            s.getOutputStream().write(("POST /v2/ScenarioFlow HTTP/1.1\r\nHost: " + host
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(Preservation.readBounded(s.getInputStream(), 65536), StandardCharsets.UTF_8);
        }
    }

    private static void regenerate(Path temp) throws Exception {
        File certs = temp.resolve("regen/certs").toFile();
        CertGen.generate(certs);
        byte[] firstCa = Files.readAllBytes(new File(certs, "ca.crt").toPath());
        CertGen.generate(certs);
        check(Arrays.equals(firstCa, Files.readAllBytes(new File(certs, "ca.crt.bak").toPath())), "ca.crt.bak is not the old CA");
        check(!Arrays.equals(firstCa, Files.readAllBytes(new File(certs, "ca.crt").toPath())), "CA was not replaced");
        check(new File(certs, "server.p12.bak").isFile(), "server.p12.bak missing");
        for (String name : certs.list()) {
            check(!name.endsWith(".key") && !name.endsWith(".tmp") && !name.equals("ca.p12"),
                    "unexpected file left in certs: " + name);
        }
        // The keystore holds exactly one private key: the server's.
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(new File(certs, "server.p12").toPath())) {
            ks.load(in, CertGen.PASSWORD.toCharArray());
        }
        int keys = 0;
        for (String alias : java.util.Collections.list(ks.aliases())) if (ks.isKeyEntry(alias)) keys++;
        check(keys == 1, "keystore should hold one private key, holds " + keys);
    }

    // ------------------------------------------------------------- hosts

    static final class HostsTests {
        static final String FOREIGN = "# Copyright (c) Microsoft\r\n#\r\n127.0.0.1 localhost\r\n"
                + "0.0.0.0 tracking.thehunter.com\r\n10.0.0.5 intranet.api.thehunter.example\r\n";

        static void addAndRepeat() {
            String once = HostsFile.rewrite(FOREIGN, HostsFile.Mode.OFFLINE);
            check(once.startsWith(FOREIGN), "foreign lines changed:\n" + once);
            check(HostsFile.detect(once) == HostsFile.Mode.OFFLINE, "not detected as OFFLINE");
            check(count(once, HostsFile.BEGIN) == 1 && count(once, HostsFile.END) == 1, "one block expected");
            for (String n : Setup.HOSTNAMES) check(once.contains("127.0.0.1 " + n + "\r\n"), "missing " + n);
            check(!once.contains("\n\n") || once.contains("\r\n\r\n"), "line endings mixed");
            check(!once.replace("\r\n", "").contains("\n"), "bare LF written into a CRLF file");
            String twice = HostsFile.rewrite(once, HostsFile.Mode.OFFLINE);
            check(twice.equals(once), "second run changed the file");
            check(HostsFile.rewrite(once, HostsFile.Mode.OFF).equals(FOREIGN), "OFF did not restore the original");
        }

        static void removeLegacy() {
            // What hosts_on.cmd wrote, plus the "ECHO is off." bug and a merged line.
            String legacy = FOREIGN + "ECHO is off.\r\n\r\n# --- theHunter offline emulator ---\r\n"
                    + "127.0.0.1 gameserver.thehunter.com\r\n127.0.0.1 api.thehunter.com\r\n"
                    + "# --- end theHunter offline emulator ---\r\nECHO is off.\r\n"
                    + "127.0.0.1 static.thehunter.com myapp.local # added by hand\r\n";
            String off = HostsFile.rewrite(legacy, HostsFile.Mode.OFF);
            check(off.contains("127.0.0.1 myapp.local # added by hand"), "shared line lost its foreign name:\n" + off);
            check(!off.contains("static.thehunter.com"), "our name kept on a shared line");
            check(!off.contains("ECHO is off"), "ECHO lines kept");
            check(off.contains("0.0.0.0 tracking.thehunter.com"), "unrelated thehunter.com entry removed");
            check(off.contains("intranet.api.thehunter.example"), "substring match removed a foreign name");
            check(HostsFile.detect(off) == HostsFile.Mode.OFF, "still detected as redirected");
            check(HostsFile.detect(legacy) == HostsFile.Mode.PARTIAL, "legacy partial block not PARTIAL");
            check(HostsFile.detect(HostsFile.rewrite("", HostsFile.Mode.OFFLINE)) == HostsFile.Mode.OFFLINE, "empty file");
        }

        static void switchModes() {
            String live = HostsFile.rewrite(HostsFile.rewrite(FOREIGN, HostsFile.Mode.OFFLINE), HostsFile.Mode.LIVE);
            check(HostsFile.detect(live) == HostsFile.Mode.LIVE, "LIVE not detected");
            check(!live.contains("static.thehunter.com") && !live.contains("punchthrough"), "offline-only names left in LIVE");
            check(LiveReadiness.missingRedirects(live).isEmpty(), "LiveReadiness rejects the LIVE block: "
                    + LiveReadiness.missingRedirects(live));
            String local = HostsFile.rewrite(live, HostsFile.Mode.LOCAL);
            check(HostsFile.detect(local) == HostsFile.Mode.LOCAL, "LOCAL not detected");
            check(HostsFile.rewrite(local, HostsFile.Mode.OFF).equals(FOREIGN), "OFF after LOCAL");
            String lf = HostsFile.rewrite("127.0.0.1 localhost\n", HostsFile.Mode.OFFLINE);
            check(!lf.contains("\r"), "an LF file gained CRLF");
        }

        static void writeFile(Path temp) throws Exception {
            File hosts = temp.resolve("hosts").toFile();
            Files.write(hosts.toPath(), FOREIGN.getBytes(StandardCharsets.ISO_8859_1));
            String r = HostsFile.write(hosts, HostsFile.Mode.OFFLINE);
            check(r.contains("offline"), r);
            check(new File(temp.toFile(), "hosts.thehunter.bak").isFile(), "backup missing");
            check(HostsFile.write(hosts, HostsFile.Mode.OFFLINE).contains("already"), "rewrite not idempotent");
            HostsFile.write(hosts, HostsFile.Mode.OFF);
            check(new String(Files.readAllBytes(hosts.toPath()), StandardCharsets.ISO_8859_1).equals(FOREIGN),
                    "write OFF did not restore the file");
        }

        private static int count(String s, String what) {
            int n = 0;
            for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) n++;
            return n;
        }
    }

    // ---------------------------------------------------------- settings

    private static void settings(Path temp) throws Exception {
        File data = temp.resolve("settings").toFile();
        Settings s = Settings.load(data);
        check(!s.exists() && s.unlocked() && s.reserve() == -1, "defaults");
        Unlocker.Options o = new Unlocker.Options();
        o.walletEm = 5;
        o.ammoUnits = 77;
        o.boosts = false;
        o.reserve = 3;
        s.storeOptions(o, false);
        s.set("resume", false);
        s.save();
        Settings t = Settings.load(data);
        Unlocker.Options r = t.options();
        check(r.walletEm == 5 && r.ammoUnits == 77 && !r.boosts && r.reserve == 3 && r.wallet, "round trip");
        check(!t.bool("resume", true), "resume flag");
        t.set("ammoUnits", 1_000_000);
        t.set("reserve", 99);
        check(t.options().ammoUnits == 9_999 && t.options().reserve == -1, "values not clamped");
        t.storeOptions(Unlocker.Options.none(), true);
        check(!t.unlocked() && !t.options().wallet && !t.options().anything(), "as-is preset");
    }

    // ---------------------------------------------------------- profiles

    private static void profiles(Path temp) throws Exception {
        File data = temp.resolve("prof/data").toFile();
        File game = temp.resolve("prof/game").toFile();
        File lives = new File(data, "capture/live-profiles");
        game.mkdirs();
        lives.mkdirs();
        Files.write(new File(game, EmuServer.SNAPSHOT).toPath(), profile("hunter_test", 7654321, 900, 10));
        File older = new File(lives, "a.json");
        File newer = new File(lives, "b.json");
        Files.write(older.toPath(), profile("Hunter", 12345678, 1, 1));
        Files.write(newer.toPath(), profile("Hunter", 12345678, 300, 4));
        Files.write(new File(lives, "c.json").toPath(), profile("Friend", 111, 500, 6));
        older.setLastModified(System.currentTimeMillis() - 100_000);
        new File(lives, "c.json").setLastModified(System.currentTimeMillis() - 200_000);

        List<Profiles.Profile> all = Profiles.list(data, game);
        check(all.size() == 3, "expected starter + two accounts, got " + all);
        check(all.get(0).starter && all.get(0).name.equals("Starter hunter"), "starter first");
        check(all.get(1).name.equals("Hunter") && all.get(1).file.equals(newer), "newest capture per account");
        check(all.get(1).detail.contains(Reserves.RESERVE_NAMES[3]), "detail names the reserve: " + all.get(1).detail);
        check(all.get(2).name.equals("Friend"), "second account");
        check(Profiles.starterCopy(data).isFile(), "starter not preserved");

        // A later game cache with someone's own account must not replace the starter.
        Files.write(new File(game, EmuServer.SNAPSHOT).toPath(), profile("Hunter", 12345678, 300, 4));
        check("hunter_test".equals(Profiles.handleOf(Profiles.list(data, game).get(0).file)), "starter overwritten");
        // ...and it is still there when the game folder is gone.
        check(Profiles.list(data, null).get(0).starter, "starter lost without game dir");

        check(Profiles.active(data, all) == null, "no original yet");
        Profiles.use(data, all.get(0));
        check(Profiles.active(data, all).starter, "starter not active");
        check(new File(data, EmuServer.SNAPSHOT).isFile(), "served file not created");
        Profiles.use(data, all.get(1));
        check(Profiles.active(data, all).id.equals(all.get(1).id), "account not active");
        File[] backups = data.listFiles((d, n) -> n.startsWith(EmuServer.SNAPSHOT + ".orig.") && n.endsWith(".bak"));
        check(backups != null && backups.length == 1, "previous original not backed up");
        Profiles.use(data, all.get(1));
        backups = data.listFiles((d, n) -> n.startsWith(EmuServer.SNAPSHOT + ".orig.") && n.endsWith(".bak"));
        check(backups.length == 1, "re-selecting the same profile made another backup");

        // The served profile builds from the chosen original with the player's options.
        Unlocker.Options o = new Unlocker.Options();
        o.walletEm = 42;
        new Unlocker(new File(data, EmuServer.SNAPSHOT), null).apply(o);
        Map<String, Object> served = Mods.object(Json.parse(new String(Files.readAllBytes(
                new File(data, EmuServer.SNAPSHOT).toPath()), StandardCharsets.UTF_8)));
        check(Long.valueOf(42).equals(Mods.object(served.get("wallet")).get("em")), "options not applied");
        check("Hunter".equals(Mods.object(served.get("account")).get("handle")), "wrong profile served");
    }

    private static byte[] profile(String handle, long user, int lodge, int populationReserve) {
        return ("{\"account\":{\"handle\":\"" + handle + "\",\"user_id\":" + user + ",\"membership\":1},"
                + "\"wallet\":{\"em\":1,\"gm\":2},\"spawn_licenses\":[0,0],"
                + "\"boost\":{\"boost\":[{\"own\":false}]},"
                + "\"inventory\":{\"items\":[{\"units\":3},{\"id\":1}]},"
                + "\"expedition\":{\"lodge\":" + lodge + ",\"x\":1,\"y\":2,\"z\":3},"
                + "\"populations\":[{\"reserve\":" + populationReserve + ",\"animal\":\"moose\"}],"
                + "\"locations\":[],\"spawn\":[],"
                // Real profiles are about a megabyte; anything under 1 KB is treated as an empty cache.
                + "\"filler\":\"" + new String(new char[1200]).replace('\0', 'x') + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    // -------------------------------------------------------------- mods

    private static void mods(Path temp) throws Exception {
        File dir = temp.resolve("mods/a").toFile();
        dir.mkdirs();
        File m = new File(dir, "mod.json");
        String src = "\uFEFF{\n  \"name\": \"A\",\n  \"enabled\": false,\n\n  \"_comment\": [\"keep\",\"this\"],\n"
                + "  \"patches\": [{\"path\": \"x\", \"value\": {\"enabled\": true}}]\n}\n";
        Files.write(m.toPath(), src.getBytes(StandardCharsets.UTF_8));
        Mods.setEnabled(m, true);
        String after = new String(Files.readAllBytes(m.toPath()), StandardCharsets.UTF_8);
        check(after.equals(src.replace("\"enabled\": false", "\"enabled\": true")), "edit was not minimal:\n" + after);
        check(Mods.discover(dir.getParentFile()).get(0).enabled, "mod not enabled");
        Mods.setEnabled(m, false);
        check(new String(Files.readAllBytes(m.toPath()), StandardCharsets.UTF_8).equals(src), "round trip changed the file");

        // A nested "enabled" before the top-level one: the textual edit would hit
        // the wrong key, so it must fall back to a clean rewrite.
        File n = new File(temp.resolve("mods/b").toFile(), "mod.json");
        n.getParentFile().mkdirs();
        Files.write(n.toPath(), ("{\"patches\":[{\"path\":\"x\",\"value\":{\"enabled\":false}}],\"enabled\":false}")
                .getBytes(StandardCharsets.UTF_8));
        Mods.setEnabled(n, true);
        Map<String, Object> nb = Mods.object(Json.parse(new String(Files.readAllBytes(n.toPath()), StandardCharsets.UTF_8)));
        check(Boolean.TRUE.equals(nb.get("enabled")), "top-level not enabled");
        Map<String, Object> patch = Mods.object(((List<?>) nb.get("patches")).get(0));
        check(Boolean.FALSE.equals(Mods.object(patch.get("value")).get("enabled")), "nested value was changed");

        // No "enabled" at all: inserted.
        File o = new File(temp.resolve("mods/c").toFile(), "mod.json");
        o.getParentFile().mkdirs();
        Files.write(o.toPath(), "{\r\n  \"patches\": []\r\n}\r\n".getBytes(StandardCharsets.UTF_8));
        Mods.setEnabled(o, false);
        String oc = new String(Files.readAllBytes(o.toPath()), StandardCharsets.UTF_8);
        check(oc.startsWith("{\r\n  \"enabled\": false,") && oc.contains("\"patches\": []"), "insert failed:\n" + oc);
    }

    private static void notEqualSelector() throws Exception {
        Map<String, Object> root = Mods.object(Json.parse(
                "{\"a\":[{\"r\":-1,\"v\":1},{\"r\":10,\"v\":1},{\"v\":1},{\"r\":\"-1\",\"v\":1}]}"));
        File dir = Files.createTempDirectory("ne-mod").toFile();
        Files.write(new File(dir, "m.json").toPath(),
                "{\"patches\":[{\"op\":\"scale\",\"path\":\"a[r!=-1].v\",\"value\":2}]}".getBytes(StandardCharsets.UTF_8));
        Mods.apply(root, Mods.discover(dir));
        // Values compare as text, so the string "-1" is excluded just like the number -1.
        check(Json.write(root, 0).equals(Json.write(Json.parse(
                "{\"a\":[{\"r\":-1,\"v\":1},{\"r\":10,\"v\":2},{\"v\":2},{\"r\":\"-1\",\"v\":1}]}"), 0)),
                "wrong elements selected: " + Json.write(root, 0));
        new File(dir, "m.json").delete();
        dir.delete();
    }

    /**
     * The mods in the toolkit's mods\ folder, applied to a profile shaped like
     * the real one. Guards against the 1.0.0 bugs: wildcard "set" creating
     * fields on every item, dogs and solitary species being rescaled.
     */
    private static void shippedMods(Path temp) throws Exception {
        File shipped = null;
        for (String c : new String[] { "mods", "../mods", "../../mods" }) {
            File f = new File(c);
            if (new File(f, "trainer-ballistics/mod.json").isFile()) { shipped = f; break; }
        }
        if (shipped == null) {
            System.out.println("  (skipped shipped-mod check: mods folder not found from " + new File(".").getAbsolutePath() + ")");
            return;
        }
        String profile = "{\"global\":{\"hearing\":[100,100],\"smell\":[100,100],\"vision\":[100,100]},"
                + "\"species\":[{\"variant_id\":1,\"ai\":{\"hearing_threat_incr\":100,\"vision_threat_incr\":300}}],"
                + "\"items_locale\":[{\"item_id\":5,\"name\":\".243 Bolt Action Rifle\",\"variationName\":\"Wood\"},"
                + "{\"item_id\":10,\"name\":\".243 ammo\",\"variationName\":null}],"
                + "\"inventory\":{\"items\":[{\"guid\":\"1\",\"item_id\":5}],\"infos\":["
                + "{\"item_id\":5,\"cat\":1,\"define\":\"WIN_BOLT_ACTION_RIFLE\",\"name\":\".243 Bolt Action Rifle\",\"variationName\":\"Wood\",\"description\":\"d\",\"weight\":3000,\"fitItems\":[2,3,10]},"
                + "{\"item_id\":10,\"cat\":3,\"define\":\"WIN_BULLETS\",\"ammo_velocity\":922,\"max_bullet_spread\":0.0005,\"drag_coefficient\":0.28822,"
                + "\"velocity_falloff\":0,\"ammo_max_range\":5000,\"max_flight_time\":5,\"wounding_factor\":28,\"penetration_factor\":22,\"penetration_loss_per_organ_hit\":100},"
                + "{\"item_id\":40,\"cat\":3,\"define\":\"HUNTING_ARROW\",\"wounding_factor\":2500,\"penetration_factor\":150,\"velocity_falloff\":0},"
                + "{\"item_id\":7,\"cat\":5,\"define\":\"BINOCULARS\",\"weight\":800},"
                + "{\"item_id\":8,\"cat\":8,\"define\":\"BEAR_BAIT_BARREL\",\"spookPenaltyTime\":1020}]},"
                + "\"populations\":["
                + "{\"animal\":\"moose\",\"reserve\":10,\"spawn_license\":1,\"endangered\":false,\"random_groups\":null,"
                + "\"groups\":[{\"males\":44,\"females\":75,\"hearing_sense_scale\":null,\"smell_sense_scale\":null,\"vision_sense_scale\":null}]},"
                + "{\"animal\":\"polar_bear\",\"reserve\":10,\"random_groups\":{\"min_group_size\":0,\"average_group_size\":0,\"max_group_size\":0,\"males\":1,\"females\":1,\"max_males_in_group\":0,\"max_females_in_group\":0},"
                + "\"groups\":[{\"males\":7,\"females\":8,\"hearing_sense_scale\":null,\"smell_sense_scale\":null,\"vision_sense_scale\":null}]},"
                + "{\"animal\":\"dog_labrador\",\"reserve\":-1,\"random_groups\":null,"
                + "\"groups\":[{\"males\":8,\"females\":8,\"hearing_sense_scale\":null,\"smell_sense_scale\":null,\"vision_sense_scale\":null}]}]}";

        // Copies, so the toolkit's own enabled flags are neither relied on nor changed.
        File copy = temp.resolve("shipped-mods").toFile();
        for (String set : new String[] { "trainers", "spawn-example" }) {
            deleteTree(copy);
            copy.mkdirs();
            for (File m : shipped.listFiles(File::isDirectory)) {
                File src = new File(m, "mod.json");
                if (!src.isFile()) continue;
                File dst = new File(copy, m.getName());
                dst.mkdirs();
                Files.copy(src.toPath(), new File(dst, "mod.json").toPath());
                boolean on = set.equals("trainers") ? !m.getName().equals("example-spawn-rates")
                                                     : m.getName().equals("example-spawn-rates");
                Mods.setEnabled(new File(dst, "mod.json"), on);
            }
            Map<String, Object> before = Mods.object(Json.parse(profile));
            Map<String, Object> after = Mods.object(Json.parse(profile));
            Mods.apply(after, Mods.discover(copy));
            List<String> added = new ArrayList<String>();
            newKeys(before, after, "$", added);
            check(added.isEmpty(), set + ": mods created fields that were not there: " + added);

            List<?> pops = (List<?>) after.get("populations");
            Map<String, Object> dog = Mods.object(pops.get(2));
            check(Json.write(dog, 0).equals(Json.write(((List<?>) before.get("populations")).get(2), 0)),
                    set + ": the dog breed was changed");
            if (set.equals("spawn-example")) {
                Map<String, Object> moose = Mods.object(((List<?>) Mods.object(pops.get(0)).get("groups")).get(0));
                check(Long.valueOf(88).equals(moose.get("males")), "example did not double moose");
                continue;
            }
            Map<String, Object> bear = Mods.object(Mods.object(pops.get(1)).get("random_groups"));
            check(Long.valueOf(0).equals(bear.get("max_group_size")) && Long.valueOf(0).equals(bear.get("average_group_size")),
                    "polar bear herd size moved off 0: " + bear);
            Map<String, Object> moose = Mods.object(((List<?>) Mods.object(pops.get(0)).get("groups")).get(0));
            check(Long.valueOf(132).equals(moose.get("males")) && Long.valueOf(0).equals(moose.get("hearing_sense_scale")),
                    "moose not tripled / senses not zeroed: " + moose);

            List<?> infos = (List<?>) Mods.object(after.get("inventory")).get("infos");
            List<?> infos0 = (List<?>) Mods.object(before.get("inventory")).get("infos");
            Map<String, Object> rifle = Mods.object(infos.get(0)), ammo = Mods.object(infos.get(1)), arrow = Mods.object(infos.get(2));
            check("The Kept Rifle".equals(rifle.get("name")) && ((List<?>) rifle.get("fitItems")).contains(Long.valueOf(889)),
                    "rifle not rebuilt: " + rifle);
            Map<String, Object> locale = Mods.object(((List<?>) after.get("items_locale")).get(0));
            check("The Kept Rifle".equals(locale.get("name")), "on-screen name (items_locale) not changed");
            check(((Number) ammo.get("max_bullet_spread")).doubleValue() == 0
                    && Long.valueOf(84).equals(ammo.get("wounding_factor")) && Long.valueOf(2305).equals(ammo.get("ammo_velocity")),
                    "bullet not tuned: " + ammo);
            check(Long.valueOf(7500).equals(arrow.get("wounding_factor")), "arrow should be stronger, not reset to 100: " + arrow);
            for (int i = 3; i < infos.size(); i++) {
                check(Json.write(infos.get(i), 0).equals(Json.write(infos0.get(i), 0)),
                        "a non-ammunition item changed: " + Json.write(infos.get(i), 0));
            }
            Map<String, Object> g = Mods.object(after.get("global"));
            check(Long.valueOf(0).equals(((List<?>) g.get("hearing")).get(1)), "global senses not zeroed");
        }
    }

    private static void graphics(Path temp) throws Exception {
        File data = temp.resolve("gfx/data").toFile();
        Settings s = Settings.load(data);
        check(GfxOptions.switches(s).isEmpty(), "defaults must pass no switches");
        s.set("hunt.spawnDist", 2);
        check(GfxOptions.switches(s).equals(Arrays.asList("/animal_spawn_dist=2")), "spawn only: " + GfxOptions.switches(s));
        s.set("hunt.spawnDist", 7);
        check(GfxOptions.switches(s).isEmpty(), "out-of-range spawn distance passed through");
        s.set("gfx.custom", true);
        s.set("gfx.fullscreen", false);
        s.set("gfx.width", 2560);
        s.set("gfx.height", 1440);
        s.set("gfx.msaa", 4);
        s.set("gfx.aniso", 5);
        s.set("gfx.texture", 2);
        s.set("gfx.shadow", 1);
        s.set("gfx.scene", 0);
        s.set("gfx.vsync", false);
        check(GfxOptions.switches(s).equals(Arrays.asList("/windowed", "/width=2560", "/height=1440", "/vsync=0",
                "/msaa=4", "/anisotropic=5", "/texturequality=2", "/shadowquality=1", "/scenecomplexity=0")),
                "custom switches: " + GfxOptions.switches(s));
        s.set("gfx.width", 9);
        s.set("gfx.msaa", 3);
        List<String> sw = GfxOptions.switches(s);
        check(!sw.contains("/width=9") && sw.contains("/msaa=0"), "invalid values were not dropped: " + sw);
        for (String bad : new String[] { "/msaa=4&calc", "/connect:hunt://x", "msaa=4", "/msaa=-1", "/a b" }) {
            check(!GameLauncher.safeSwitch(bad), "unsafe switch accepted: " + bad);
        }
        check(GameLauncher.safeSwitch("/texturequality=2") && GameLauncher.safeSwitch("/windowed"), "good switch refused");

        File game = temp.resolve("gfx/game").toFile();
        game.mkdirs();
        Files.write(new File(game, "1_20260101_0000.netlog").toPath(), ("10:07:02.196\tfullscreen:false. w:1920 h1080,"
                + " msaa:0, aniso:1, vsync:true, shadow:2, scene:1, texture2, \r\n").getBytes(StandardCharsets.ISO_8859_1));
        GfxOptions.Current c = GfxOptions.current(game);
        check(Boolean.FALSE.equals(c.fullscreen) && c.width == 1920 && c.height == 1080 && c.msaa == 0 && c.aniso == 1
                && Boolean.TRUE.equals(c.vsync) && c.shadow == 2 && c.scene == 1 && c.texture == 2, "netlog not parsed");
    }

    private static void huntStart(Path temp) throws Exception {
        File base = temp.resolve("hunt").toFile();
        new File(base, "data").mkdirs();
        CertGen.generate(new File(base, "certs"));
        Files.write(new File(base, "data/" + EmuServer.SNAPSHOT).toPath(), profile("hunter_test", 7654321, 900, 10));
        String oldHttp = System.getProperty("offline.httpPort"), oldHttps = System.getProperty("offline.httpsPort");
        System.setProperty("offline.httpPort", "0");
        System.setProperty("offline.httpsPort", "0");
        EmuServer server = new EmuServer(base, new File(base, "logs/requests.log"));
        server.setCapture(false);
        server.setResume(false);
        try {
            server.start();
            Field http = EmuServer.class.getDeclaredField("http");
            http.setAccessible(true);
            int port = ((HttpServer) http.get(server)).getAddress().getPort();
            Map<String, Object> exp = Mods.object(Mods.object(Json.parse(body(post(port, "/json/rgc-01-00/Hunter_GameClient/connect", "{}"))))
                    .get("expedition"));
            check(!exp.containsKey("start_time"), "a start time appeared without being chosen");
            server.setHuntStart(330, 0);
            exp = Mods.object(Mods.object(Json.parse(body(post(port, "/json/rgc-01-00/Hunter_GameClient/connect", "{}"))))
                    .get("expedition"));
            check(Long.valueOf(330).equals(exp.get("start_time")) && Long.valueOf(0).equals(exp.get("weather")),
                    "chosen time/weather not served: " + exp);
            check(Long.valueOf(900).equals(exp.get("lodge")), "lodge changed");
            post(port, "/json/rgc-01-00/Hunter_GameClient/heartbeat",
                    "{\"xpos\":-3874,\"ypos\":337,\"zpos\":-7683,\"time_of_day\":541,\"weather\":0}");
            String line = new String(Files.readAllBytes(server.assistPositionFile().toPath()), StandardCharsets.US_ASCII).trim();
            String[] parts = line.split(" ");
            check(parts.length == 4 && Double.parseDouble(parts[0]) == -3874 && Double.parseDouble(parts[1]) == 337
                    && Double.parseDouble(parts[2]) == -7683
                    && Math.abs(Long.parseLong(parts[3]) - System.currentTimeMillis()) < 60000, "assist position file: " + line);
            check(!server.isLive(), "offline server reported live");
        } finally {
            server.stop();
            restore("offline.httpPort", oldHttp);
            restore("offline.httpsPort", oldHttps);
        }
    }

    private static String post(int port, String path, String json) throws IOException {
        return request(port, "POST", "gameserver.thehunter.com", path, json);
    }

    private static String request(int port, String method, String host, String path, String json) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(10000);
            byte[] b = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
            s.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            if (b.length > 0) s.getOutputStream().write(b);
            return new String(Preservation.readBounded(s.getInputStream(), 4 << 20), StandardCharsets.UTF_8);
        }
    }

    private static void v1Protocol(Path temp) throws Exception {
        File base = temp.resolve("v1proto").toFile();
        CertGen.generate(new File(base, "certs"));
        new File(base, "data").mkdirs();
        Files.write(new File(base, "data/" + EmuServer.SNAPSHOT).toPath(), profile("v1hunter", 8765432, 400, 10));
        String oldHttp = System.getProperty("offline.httpPort"), oldHttps = System.getProperty("offline.httpsPort");
        System.setProperty("offline.httpPort", "0");
        System.setProperty("offline.httpsPort", "0");
        EmuServer server = new EmuServer(base, new File(base, "logs/requests.log"));
        server.setCapture(false);
        server.setResume(false);
        try {
            server.start();
            Field http = EmuServer.class.getDeclaredField("http");
            http.setAccessible(true);
            int port = ((HttpServer) http.get(server)).getAddress().getPort();

            // 1. POST /auth/jwt/refresh on www.thehunter.com returns a client-validatable JWT pair
            String refreshRaw = request(port, "POST", "www.thehunter.com", "/auth/jwt/refresh",
                    "{\"application_token\":\"hunterclientefdh\"}");
            check(refreshRaw.startsWith("HTTP/1.1 200"), "refresh status: " + refreshRaw);
            Map<String, Object> tok = Mods.object(Json.parse(body(refreshRaw)));
            String access = String.valueOf(tok.get("access_token"));
            String refresh = String.valueOf(tok.get("refresh_token"));
            check(!refresh.isEmpty() && !"null".equals(refresh), "missing refresh_token");
            String[] segs = access.split("\\.");
            check(segs.length == 3, "JWT must have 3 segments: " + access);
            check(segs[1].matches("[A-Za-z0-9+/]+"), "JWT payload must use standard base64 for C++ decoder: " + segs[1]);
            String payloadJson = new String(java.util.Base64.getDecoder().decode(segs[1]), StandardCharsets.UTF_8);
            Map<String, Object> claims = Mods.object(Json.parse(payloadJson));
            long exp = ((Number) claims.get("exp")).longValue();
            long now = System.currentTimeMillis() / 1000L;
            check(exp - 300 > now && exp < Integer.MAX_VALUE, "JWT exp out of valid 32-bit window: " + exp);
            check("8765432".equals(claims.get("thehunter_classic_id")), "wrong user id in JWT: " + claims);

            // 2. POST /v1/json/hunter_gameclient/connect + heartbeat on www.thehunter.com
            server.setHuntStart(420, 0);
            String connRaw = request(port, "POST", "www.thehunter.com", "/v1/json/hunter_gameclient/connect", "{}");
            Map<String, Object> conn = Mods.object(Json.parse(body(connRaw)));
            Map<String, Object> expBlock = Mods.object(conn.get("expedition"));
            check(Long.valueOf(400).equals(expBlock.get("lodge")), "wrong lodge on v1 connect: " + expBlock);
            check(Long.valueOf(420).equals(expBlock.get("start_time")), "hunt start time missing on v1 connect: " + expBlock);

            request(port, "POST", "www.thehunter.com", "/v1/json/hunter_gameclient/heartbeat",
                    "{\"xpos\":-1200,\"ypos\":120,\"zpos\":-3400,\"time_of_day\":425,\"weather\":0}");
            String posLine = new String(Files.readAllBytes(server.assistPositionFile().toPath()), StandardCharsets.US_ASCII).trim();
            check(posLine.startsWith("-1200.0 120.0 -3400.0 "), "assist position not updated from v1 heartbeat: " + posLine);

            // 3. GET /client serves the offline HTML SPA; /favicon.ico returns 404
            String clientRaw = request(port, "GET", "www.thehunter.com", "/client", null);
            check(clientRaw.startsWith("HTTP/1.1 200") && clientRaw.toLowerCase().contains("text/html"),
                    "client UI must be HTML: " + clientRaw.substring(0, Math.min(200, clientRaw.length())));
            String clientBody = body(clientRaw);
            check(clientBody.contains("window.ewcallback") && clientBody.contains("resumeGame")
                    && clientBody.contains("exitConfirmKill") && clientBody.contains("mv.icons")
                    && clientBody.contains("call('fastTravel',id,0)") && clientBody.contains("parseInt(arg,10)-1"),
                    "client UI missing expected bridge calls");
            String favRaw = request(port, "GET", "www.thehunter.com", "/favicon.ico", null);
            check(favRaw.startsWith("HTTP/1.1 404"), "favicon should be 404, not JSON: " + favRaw);
        } finally {
            server.stop();
            restore("offline.httpPort", oldHttp);
            restore("offline.httpsPort", oldHttps);
        }
    }

    private static String body(String reply) {
        return reply.substring(reply.indexOf("\r\n\r\n") + 4);
    }

    private static void trainer(Path temp) throws Exception {
        File base = temp.resolve("tr/app").toFile();
        File src = new File(base, "trainer/py/trainer");
        new File(src, "features").mkdirs();
        new File(src, "__pycache__").mkdirs();
        new File(src, "gui_capture").mkdirs();
        Files.write(new File(src, "__init__.py").toPath(), "def install():\n    pass\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(src, "features/aim.py").toPath(), "x = 1\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(src, "config.json").toPath(), "{\"dev\":1}".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(src, "trainer.log").toPath(), "dev machine log".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(src, "__pycache__/a.pyc").toPath(), new byte[] { 1 });
        Files.write(new File(src, "menu.pyc").toPath(), new byte[] { 1 });
        File game = temp.resolve("tr/game").toFile();
        File py = new File(game, "py");
        py.mkdirs();
        byte[] original = "import hunter\r\nclass GuiManager:\r\n    pass\r\n\r\n".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(py, "gui_manager.py").toPath(), original);

        check(TrainerInstall.available(base) && !TrainerInstall.installed(game), "initial state");
        TrainerInstall.install(base, game);
        check(TrainerInstall.installed(game), "not installed");
        File t = new File(py, "trainer");
        check(new File(t, "features/aim.py").isFile(), "package not copied");
        for (String n : new String[] { "config.json", "trainer.log", "__pycache__", "gui_capture", "menu.pyc" }) {
            check(!new File(t, n).exists(), "runtime artefact copied: " + n);
        }
        String hooked = new String(Files.readAllBytes(new File(py, "gui_manager.py").toPath()), StandardCharsets.UTF_8);
        check(hooked.endsWith(TrainerInstall.BLOCK) && hooked.contains("    import trainer\n    trainer.install()\n"),
                "hook block wrong:\n" + hooked);
        check(Arrays.equals(original, Files.readAllBytes(new File(py, "gui_manager.py.orig").toPath())), "backup is not pristine");

        // the player's own settings survive a reinstall and an uninstall
        Files.write(new File(t, "config.json").toPath(), "{\"mine\":1}".getBytes(StandardCharsets.UTF_8));
        TrainerInstall.install(base, game);
        check(new String(Files.readAllBytes(new File(t, "config.json").toPath()), StandardCharsets.UTF_8).contains("mine"),
                "reinstall lost the player's config");
        check(new String(Files.readAllBytes(new File(py, "gui_manager.py").toPath()), StandardCharsets.UTF_8)
                .split(java.util.regex.Pattern.quote(TrainerInstall.BEGIN), -1).length == 2, "hook added twice");
        TrainerInstall.uninstall(game);
        check(Arrays.equals(original, Files.readAllBytes(new File(py, "gui_manager.py").toPath())), "uninstall not byte-exact");
        check(!new File(py, "gui_manager.py.orig").exists() && !TrainerInstall.installed(game), "uninstall left state");
        check(new File(t, "config.json").isFile() && !new File(t, "features").exists(), "uninstall kept/removed the wrong files");
    }

    private static void backup(Path temp) throws Exception {
        File base = temp.resolve("bk").toFile();
        for (String f : new String[] { "data/json_connect_results.json", "data/reserves/reserve_0.json",
                "data/capture/live-work/request-1/body.bin", "data/x.tmp", "mods/m/mod.json", "certs/ca.crt", "logs/requests.log" }) {
            File file = new File(base, f);
            file.getParentFile().mkdirs();
            Files.write(file.toPath(), f.getBytes(StandardCharsets.UTF_8));
        }
        File zip = temp.resolve("backup.zip").toFile();
        String r = Backup.write(base, zip);
        List<String> names = new ArrayList<String>();
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(zip)) {
            for (java.util.zip.ZipEntry e : java.util.Collections.list(z.entries())) names.add(e.getName());
        }
        check(names.containsAll(Arrays.asList("data/json_connect_results.json", "data/reserves/reserve_0.json",
                "mods/m/mod.json", "BACKUP-README.txt")), "backup missing files: " + names);
        for (String n : names) {
            check(!n.startsWith("certs/") && !n.startsWith("logs/") && !n.contains("live-work") && !n.endsWith(".tmp"),
                    "backup included " + n);
        }
        check(r.startsWith("3 files") && !new File(zip.getPath() + ".part").exists(), "report/partial: " + r);
    }

    /** Paths present in after but not in before. */
    private static void newKeys(Object before, Object after, String path, List<String> out) {
        if (before instanceof Map && after instanceof Map) {
            Map<?, ?> b = (Map<?, ?>) before, a = (Map<?, ?>) after;
            for (Object k : a.keySet()) {
                if (!b.containsKey(k)) out.add(path + "." + k);
                else newKeys(b.get(k), a.get(k), path + "." + k, out);
            }
        } else if (before instanceof List && after instanceof List) {
            List<?> b = (List<?>) before, a = (List<?>) after;
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) newKeys(b.get(i), a.get(i), path + "[" + i + "]", out);
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    // ------------------------------------------------------------- misc

    private static void quoting() {
        check(SystemSetup.windowsQuote("plain").equals("plain"), "plain");
        check(SystemSetup.windowsQuote("").equals("\"\""), "empty");
        check(SystemSetup.windowsQuote("C:\\Program Files\\x.exe").equals("\"C:\\Program Files\\x.exe\""), "spaces");
        check(SystemSetup.windowsQuote("C:\\dir with space\\").equals("\"C:\\dir with space\\\\\""), "trailing slash");
        check(SystemSetup.windowsQuote("say \"hi\"").equals("\"say \\\"hi\\\"\""), "quotes");
        check(SystemSetup.psQuote("it's").equals("'it''s'"), "powershell quote");
    }

    private static void icon() throws Exception {
        byte[] ico = Brand.ico(new int[] { 16, 32, 256 });
        ByteBuffer b = ByteBuffer.wrap(ico).order(ByteOrder.LITTLE_ENDIAN);
        check(b.getShort(0) == 0 && b.getShort(2) == 1 && b.getShort(4) == 3, "ICO header");
        int size = b.getInt(6 + 32 + 8), offset = b.getInt(6 + 32 + 12);
        check(ico[6 + 32] == 0 && offset + size == ico.length, "256px entry");
        check((ico[offset] & 255) == 0x89 && ico[offset + 1] == 'P', "entry is not a PNG");
    }

    private static void connect() {
        String live = GameLauncher.connectArgument(false), local = GameLauncher.connectArgument(true);
        check(live.startsWith("/connect:hunt://gameserver.thehunter.com/" + EmuServer.SESSION_ID), live);
        check(live.endsWith("/refresh_token/" + EmuServer.REFRESH_TOK + "/"), "trailing slash prevents quote bleed: " + live);
        check(local.contains("gameserver." + Setup.LOCAL_DOMAIN + "/") && !local.contains("thehunter."), local);
    }

    // ---------------------------------------------------------- harness

    private static X509Certificate pemCert(File f) throws Exception {
        try (InputStream in = Files.newInputStream(f.toPath())) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static void test(String name, Check c) throws Exception {
        try {
            c.run();
        } catch (Throwable t) {
            System.out.println("FAIL " + name);
            throw t instanceof Exception ? (Exception) t : new RuntimeException(t);
        }
        passed++;
        System.out.println("PASS " + name);
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}
