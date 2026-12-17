package offline;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Emulates gameserver/apiv2/api/static hosts on 127.0.0.1 (HTTP :80, HTTPS :443).
 *
 * Pair with a hosts-file redirect of the thehunter.com hostnames to 127.0.0.1
 * and certs/ca.crt trusted in the Windows certificate store.
 *
 * Response resolution order for every request:
 *   1. data/responses/HOST/PATH  - a verbatim file, when one exists
 *   2. the built-in route table  - what the live servers used to answer
 *   3. a host-appropriate default - snapshot / {"err":0} / 404
 *
 * Step 1 is how this emulator gets extended without touching code: if someone
 * captures a real response for a call we answer badly, they drop the body into
 * data/responses/ and it is served from then on. Calls we do not recognise are
 * written to data/capture/ with their request bodies, so the gaps are at least
 * visible.
 */
public final class EmuServer {

    /** Local session identities generated anew for each tool process. */
    public static final String SESSION_ID  = newToken();
    public static final String ACCESS_TOK  = newToken();
    public static final String REFRESH_TOK = newToken();

    private static String newToken() {
        byte[] bytes = new byte[20];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder token = new StringBuilder(40);
        for (byte b : bytes) token.append(String.format("%02x", b & 255));
        return token.toString();
    }

    /** The snapshot the emulator serves on connect: the player's whole account. */
    public static final String SNAPSHOT = "json_connect_results.json";

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final byte[] EMPTY_JSON = "{}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OK_JSON = "{\"err\":0}".getBytes(StandardCharsets.UTF_8);

    private final File baseDir;
    private final File dataDir;
    private final File logFile;

    private HttpServer http;
    private HttpsServer https;
    private ExecutorService pool;

    private final AtomicLong served = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private volatile String lastRequest = "-";
    private volatile boolean capture = true;
    private volatile File recordFile;

    /** Cached snapshot bytes, invalidated when the file changes on disk. */
    private volatile byte[] snapCache;
    private volatile long snapStamp = -1;
    private volatile String cachedUserId = "0";
    private volatile String cachedExpedition;

    /** The names the certificate we have actually loaded is valid for. */
    private volatile java.util.Set<String> loadedCertNames = java.util.Collections.emptySet();
    private volatile long certStamp = -1;
    private volatile int httpsPort = 443;
    private String bindAddress = "127.0.0.1";
    private Thread certWatch;
    private LiveProxy liveProxy;
    private final ClientAttribution attribution = new ClientAttribution();
    private SessionState session;
    private volatile boolean resume = true;
    /** Explicit opt-in: this mode talks to official servers and records their real replies. */
    public synchronized void setLiveRecording(boolean enabled) {
        if(isRunning())throw new IllegalStateException("Choose recording mode before starting");
        liveProxy=enabled?new LiveProxy(dataDir):null;
    }

    /** Callback receives every log line (called on server threads). */
    public interface Listener { void onLine(String line); }
    private volatile Listener listener = l -> { };

    public EmuServer(File baseDir, File logFile) {
        this.baseDir = baseDir;
        this.dataDir = new File(baseDir, "data");
        this.logFile = logFile;
    }

    public void setListener(Listener l) { listener = (l == null) ? (line -> { }) : l; }

    /** When on, request bodies for calls we have no real answer for are saved. */
    public void setCapture(boolean on) { capture = on; }
    public boolean isCapturing() { return capture; }

    public long servedCount() { return served.get(); }
    public long errorCount()  { return errors.get(); }
    public String lastRequest() { return lastRequest; }
    public File dataDir() { return dataDir; }

    public synchronized boolean isRunning() {
        return https != null || http != null;
    }

    /** True once a usable snapshot is in place - without one the game cannot start. */
    public boolean hasSnapshot() {
        File f = new File(dataDir, SNAPSHOT);
        return f.isFile() && f.length() > 1024;
    }

    // ----------------------------------------------------------- lifecycle

    /**
     * The game always talks to the default HTTP/HTTPS ports, so 80 and 443 are
     * the only values that work in practice. The overrides exist so the server
     * can be exercised on a machine where those ports are already taken.
     */
    private static int port(String prop, int dflt) {
        try {
            return Integer.parseInt(System.getProperty(prop, Integer.toString(dflt)));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    public synchronized void start() throws IOException {
        if (isRunning()) return;
        int httpPort = port("offline.httpPort", 80);
        httpsPort = port("offline.httpsPort", 443);
        bindAddress = System.getProperty("offline.bindAddress", "127.0.0.1");
        LegacyTls.prepare(bindAddress);
        HttpHandler root = this::handle;
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "emu-http");
            t.setDaemon(true);
            return t;
        });
        try {
            https = (HttpsServer) HttpsServer.create(new InetSocketAddress(bindAddress, httpsPort), 64);
            https.setHttpsConfigurator(LegacyTls.configurator(sslContext()));
            https.createContext("/", root);
            https.setExecutor(pool);
            https.start();

            http = HttpServer.create(new InetSocketAddress(bindAddress, httpPort), 64);
            http.createContext("/", root);
            http.setExecutor(pool);
            http.start();
        } catch (IOException e) {
            stopQuietly();
            throw decorate(e);
        }
        if (capture) {
            File dir = new File(dataDir, "capture");
            if (dir.isDirectory() || dir.mkdirs()) {
                recordFile = new File(dir, "session-"
                        + LocalDateTime.now().toString().replace(':', '-') + "-" + java.util.UUID.randomUUID().toString().substring(0,8)
                        + ".ndjson");
                log("recording every request body to data\\capture\\" + recordFile.getName());
            }
        }
        if (!hasSnapshot()) {
            log("WARNING: no " + SNAPSHOT + " in data\\ - the game will hang at"
                    + " 'connecting'. Capture your profile before the servers close.");
        }
        startCertWatch();
        attribution.start();
        log("offline emulator up: http://" + bindAddress + ":" + httpPort + "  https://" + bindAddress + ":" + httpsPort);
        log("serving a certificate valid for: " + String.join(", ", loadedCertNames));
        if(liveProxy!=null)log("LIVE RECORDING: forwarding official requests, no offline profile/mod responses; writes are never retried.");
        if(LegacyTls.enabled())log("Legacy browser TLS enabled in this dedicated loopback JVM; upstream HTTPS still requires TLS 1.2+.");
    }

    // -------------------------------------------------------- TLS reloading

    private File certFile() { return new File(baseDir, "certs/server.p12"); }

    private long certFileStamp() {
        File f = certFile();
        return f.lastModified() * 31 + f.length();
    }

    /** The names the loaded certificate covers, for the UI to check against. */
    public java.util.Set<String> loadedCertNames() { return loadedCertNames; }

    public boolean loadedCertCovers(String domain) {
        for (String n : loadedCertNames) {
            if (n.equalsIgnoreCase(domain) || n.equalsIgnoreCase("*." + domain)) return true;
        }
        return false;
    }

    /**
     * Regenerating the certificates is a documented step, and doing it while
     * the server is up used to leave it serving the old identity from memory -
     * which fails as a name mismatch with nothing in the log, because the
     * handshake dies before it is ever an HTTP request. So watch the file.
     */
    private void startCertWatch() {
        certStamp = certFileStamp();
        certWatch = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
                long now = certFileStamp();
                if (now != certStamp) {
                    certStamp = now;
                    reloadTls();
                }
            }
        }, "emu-cert-watch");
        certWatch.setDaemon(true);
        certWatch.start();
    }

    private synchronized void reloadTls() {
        if (https == null) return;
        log("certificates changed on disk - reloading HTTPS");
        try {
            https.stop(0);
            HttpsServer fresh = (HttpsServer) HttpsServer.create(
                    new InetSocketAddress(bindAddress, httpsPort), 64);
            fresh.setHttpsConfigurator(LegacyTls.configurator(sslContext()));
            fresh.createContext("/", this::handle);
            fresh.setExecutor(pool);
            fresh.start();
            https = fresh;
            log("now serving a certificate valid for: " + String.join(", ", loadedCertNames));
        } catch (IOException e) {
            https = null;
            log("!! could not reload the certificates, HTTPS is DOWN: " + e.getMessage());
        }
    }

    public synchronized void stop() {
        boolean was = isRunning();
        stopQuietly();
        if (was) log("emulator stopped");
    }

    private void stopQuietly() {
        recordFile = null;
        attribution.stop();
        if (certWatch != null) { certWatch.interrupt(); certWatch = null; }
        if (https != null) { https.stop(0); https = null; }
        if (http  != null) { http.stop(0);  http  = null; }
        if (pool  != null) { pool.shutdownNow(); pool = null; }
    }

    /** Turn a bare BindException into something a player can act on. */
    private static IOException decorate(IOException e) {
        if (e instanceof BindException) {
            return new IOException("could not take ports 80 and 443 - another program"
                    + " is already using them.\n\nUsual suspects: IIS / \"World Wide Web"
                    + " Publishing Service\", Skype, Docker Desktop, a local web server,"
                    + " or a second copy of this tool.\n\nFind it with:"
                    + "    netstat -ano | findstr \":80 \"", e);
        }
        return e;
    }

    // ---------------------------------------------------------------- core

    private void handle(HttpExchange ex) throws IOException {
        long n = served.incrementAndGet();
        String host = host(ex);
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if ("GET".equals(method) && "/_offline/live-status".equals(path)
                && "127.0.0.1".equals(host) && ex.getRemoteAddress().getAddress().isLoopbackAddress()) {
            byte[] status=("{\"service\":\"thehunter-recorder\",\"mode\":\""+(liveProxy==null?"offline":"live")+"\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type","application/json");
            ex.getResponseHeaders().set("Cache-Control","no-store");
            ex.sendResponseHeaders(200,status.length);
            try(OutputStream out=ex.getResponseBody()){out.write(status);}finally{ex.close();}
            return;
        }
        byte[] body = readAll(ex.getRequestBody());
        String session = ex.getRequestHeaders().getFirst("X-Hun-Session");

        log(String.format("#%d %s http://%s%s  (%d bytes body)%s",
                n, method, host == null ? "?" : host, path, body.length,
                session != null ? "  [session " + session + "]" : ""));

        Reply reply;
        boolean forwarded = false;
        try {
            if(liveProxy!=null) {
                LiveProxy.Response upstream=liveProxy.forward(host,ex.getRequestURI().toASCIIString(),method,ex instanceof com.sun.net.httpserver.HttpsExchange,ex.getRequestHeaders(),body);
                forwarded = true;
                String type=upstream.headers.containsKey("Content-Type")?upstream.headers.get("Content-Type").get(0):"application/octet-stream";
                reply=new Reply(upstream.body,type,upstream.status,upstream.headers);
                if(upstream.status==200&&(host.startsWith("gameserver.")||isGameClientPath(path))&&path.toLowerCase(Locale.ROOT).endsWith("/connect")) {
                    try{log(LiveSnapshots.capture(dataDir,upstream.body));}
                    catch(IOException preserveFailure){log("!! Live profile archive failed; upstream response unchanged: "+preserveFailure.getMessage());}
                }
            } else reply = route(host, path, method, body, ex.getRequestURI().getRawQuery());
        } catch (IOException upstreamFailure) {
            log("  !! " + upstreamFailure.getMessage());
            reply=new Reply("{\"err\":1,\"msg\":\"upstream request failed; not retried\"}".getBytes(StandardCharsets.UTF_8),"application/json",502);
        } catch (RuntimeException e) {
            // Never drop the connection: the client reads a dead socket as
            // "lost connection to game server" and throws the player out.
            errors.incrementAndGet();
            log("  !! handler error: " + e);
            reply = new Reply("{\"err\":1,\"msg\":\"offline handler failed\"}".getBytes(StandardCharsets.UTF_8),"application/json",500);
        }
        if (capture && recordFile != null && (body.length > 0 || isGameClientPath(path) || (path != null && path.startsWith("/auth/")) || (host != null && (host.startsWith("api") || host.startsWith("gameserver"))))) {
            // Which window sent this: the launcher and the game embed the same
            // CEF build, so only the source port separates them. Advisory.
            String peer=null;Integer pid=null;String process=null;
            try {
                java.net.InetSocketAddress remote=ex.getRemoteAddress();
                if(remote!=null&&remote.getAddress()!=null) {
                    peer=remote.getAddress().getHostAddress()+":"+remote.getPort();
                    pid=attribution.pidFor(remote.getPort());
                    process=attribution.processFor(pid);
                }
            } catch(RuntimeException unavailable) { /* attribution is never worth a failed capture */ }
            try { CaptureJournal.append(recordFile,method,host,ex.getRequestURI().toASCIIString(),session,body,reply.status,reply.type,reply.body,liveProxy==null?"emulator":forwarded?"live":"live-transport-error",ex.getRequestHeaders(),reply.headers,peer,pid,process); }
            catch(IOException e) { log("!! capture write failed: " + e.getMessage()); }
        }

        try {
            for(java.util.Map.Entry<String,java.util.List<String>> header:reply.headers.entrySet())ex.getResponseHeaders().put(header.getKey(),header.getValue());
            ex.getResponseHeaders().set("Content-Type", reply.type);
            if(liveProxy==null) {
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                // The in-game UI runs at http://webgui and calls api.* with XHR.
                // The official API answers those with "Access-Control-Allow-Origin: *"
                // (live capture, move_multiple2); without it Chromium blocks the
                // reply and every inventory move fails in the offline game.
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            }
            ex.sendResponseHeaders(reply.status, reply.body.length == 0 || method.equals("HEAD") ? -1 : reply.body.length);
            if (reply.body.length > 0 && !method.equals("HEAD")) {
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(reply.body);
                }
            }
        } catch (IOException io) {
            log("  .. client closed the connection (" + io.getClass().getSimpleName() + ")");
        } finally {
            ex.close();
        }
    }

    /** A response body plus how to send it. */
    private static final class Reply {
        final byte[] body; final String type; final int status;
        final java.util.Map<String,java.util.List<String>> headers;
        Reply(byte[] b, String t, int s) { this(b,t,s,java.util.Collections.emptyMap()); }
        Reply(byte[] b,String t,int s,java.util.Map<String,java.util.List<String>> h){body=b;type=t;status=s;headers=h;}
        static Reply json(byte[] b) { return new Reply(b, "application/json", 200); }
        static Reply json(String s) { return json(s.getBytes(StandardCharsets.UTF_8)); }
        static Reply notFound()     { return new Reply(new byte[0], "text/plain", 404); }
    }

    private Reply route(String host, String path, String method, byte[] body, String query) {
        String h = host == null ? "" : host;

        // 1. a captured or curated response file always wins
        Reply canned = cannedResponse(h, path);
        if (canned != null) return canned;

        // 2. the gameserver: connect, heartbeat, disconnect.
        //    Legacy builds talk to gameserver.*/json/rgc-01-00/Hunter_GameClient/*;
        //    2026102801+ builds moved the same RPCs to www.*/v1/json/hunter_gameclient/*.
        //    Every call on either path is answered with the account snapshot.
        if (h.startsWith("gameserver") || isGameClientPath(path)) {
            byte[] snap = snapshot();
            if (snap.length == 0) {
                log("  !! " + SNAPSHOT + " missing or unreadable - serving {}"
                        + " (the game will stall at 'connecting')");
                return Reply.json(EMPTY_JSON);
            }
            // The client reports where it is on every heartbeat and what the
            // session came to as it leaves. Both are recorded; only the
            // position is fed back, into expedition, which is the one field
            // pairing verified end to end. See SessionState.
            String lodge = SessionState.lodgeOf(snap);
            String lp = path == null ? "" : path.toLowerCase(Locale.ROOT);
            if (lp.endsWith("/heartbeat") || lp.endsWith("/heartbeatscenario")) {
                session().observeHeartbeat(lodge, body);
                writeAssistPosition(body);
            } else if (lp.endsWith("/disconnect") || lp.endsWith("/disconnectcrash")) {
                session().observeDisconnect(body);
                log("  session recorded: " + session().totals());
            } else if (lp.endsWith("/connect")) {
                String where = resume ? session().describe(lodge) : null;
                if (where != null) {
                    log("  " + where);
                    return Reply.json(withHuntStart(session().applyTo(snap)));
                }
                return Reply.json(withHuntStart(snap));
            }
            return Reply.json(snap);
        }

        // 3. the web API and hosted client UI used by the in-game browser and launcher
        if (h.startsWith("apiv2") || h.startsWith("api") || h.startsWith("www") || h.startsWith("dev.")) {
            return routeApi(path, method, body);
        }

        // 4. static / avatar / map: images, fonts, map tiles. We have no copies,
        //    so answer 404 rather than 200-with-JSON - a 200 teaches the embedded
        //    Chromium cache that "{}" IS the image, and it keeps it.
        return staticFile(h, path, query);
    }

    static boolean isGameClientPath(String path) {
        return path != null && path.toLowerCase(Locale.ROOT).contains("/hunter_gameclient/");
    }

    private Reply routeApi(String path, String method, byte[] body) {
        String lp = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lp.equals("/client") || lp.equals("/client/") || lp.equals("/client/index.html")) {
            return new Reply(ClientUi.htmlBytes(), "text/html; charset=utf-8", 200);
        }
        if (lp.equals("/favicon.ico")) {
            return Reply.notFound();
        }
        if (lp.contains("/auth/jwt/refresh")) {
            // 2026102801+ clients refresh their JWT before every V1 call and
            // require both access_token (valid JWT with exp > now + 300) and
            // refresh_token (non-empty).
            String jwt = mintJwt(userId());
            return Reply.json("{\"access_token\":\"" + jwt + "\",\"refresh_token\":\"" + REFRESH_TOK + "\"}");
        }
        if (lp.contains("/auth/gameengine/dev_start") || lp.contains("/auth/emotelauncher/token")) {
            String jwt = mintJwt(userId());
            return Reply.json("{\"status\":\"ok\",\"session\":\"" + SESSION_ID
                    + "\",\"access_token\":\"" + jwt + "\",\"refresh_token\":\"" + REFRESH_TOK + "\"}");
        }
        if (path.contains("v1/Launch/")) {
            // Both observed forms - the client's /join and the host's
            // /start_mp - return the same four fields, and both include
            // "status": "ok". Captured 20 September 2026; see PROTOCOL.md 6.
            return Reply.json("{\"status\":\"ok\",\"session\":\"" + SESSION_ID + "\",\"access_token\":\"" + ACCESS_TOK
                    + "\",\"refresh_token\":\"" + REFRESH_TOK + "\"}");
        }
        if (path.contains("v1/User/jwt")) {
            String jwt = mintJwt(userId());
            return Reply.json("{\"jwt\":\"" + jwt + "\",\"token\":\"" + jwt + "\"}");
        }
        if (lp.contains("v1/harvest/") && lp.endsWith("/taxidermize")) {
            return Reply.json("{\"err\":0,\"success\":true}");
        }
        if (lp.endsWith("v1/game/user/lodges") || lp.endsWith("v1/game/user/lodges/")) {
            return Reply.json("[]");
        }
        if (path.contains("v2/StartGame")) {
            // The expedition says which reserve to load, so it has to come from
            // the snapshot the player is actually editing. A separate
            // json_expedition.json on disk is a second source of truth that
            // silently wins and pins everyone to the reserve it was captured on.
            String exp = expedition();
            if (exp != null) return Reply.json(exp);
            byte[] onDisk = fileBytes("json_expedition.json");
            return Reply.json(onDisk.length > 0 ? onDisk : EMPTY_JSON);
        }
        if (path.contains("v2/ScenarioFlow") || path.contains("track")) {
            return Reply.json(OK_JSON);          // telemetry: accepted and dropped
        }
        if (path.contains("v1/Inventory/move_multiple2")) {
            // Observed official reply: HTTP 200 with the literal JSON null. The UI
            // reads a truthy reply as a map of temporary to new item ids, so the
            // generic {"err":0} is the wrong answer here (PRESERVATION.md).
            captureBody(path, method, body);
            return Reply.json("null");
        }
        if (path.contains("v1/Inventory/buy")) {
            return Reply.json("{\"err\":1,\"msg\":\"offline: the store is closed - give"
                    + " yourself the item in the Offline profile panel instead\"}");
        }
        if (path.contains("patch") || path.contains("version")) {
            return Reply.json("{\"patch_notes\":null,\"game_version\":2026081804,"
                    + "\"exe_version\":4891505}");
        }
        if (path.contains("game/user/loadout")) {
            // The lodge UI binds these to Backbone. The bare path is a
            // Collection and must be a JSON ARRAY - hand it an object and the
            // view throws while parsing and never renders. The /<id> form is a
            // Model, so that one is an object.
            boolean hasId = path.matches(".*game/user/loadout/[^/]+/?$");
            if (hasId) {
                return Reply.json(method.equals("PUT") && body.length > 0
                        ? new String(body, StandardCharsets.UTF_8) : "{}");
            }
            byte[] canned = fileBytes("json_loadouts.json");
            return Reply.json(canned.length > 0 ? canned
                    : "[]".getBytes(StandardCharsets.UTF_8));
        }
        if (path.contains("game/user/")) {
            return Reply.json(OK_JSON);          // other lodge bookkeeping
        }
        // Anything else is a write we do not understand (inventory moves, photo
        // uploads, competitions). Acknowledge it so the UI does not sit on a
        // spinner, and keep the body so it can be understood later.
        captureBody(path, method, body);
        return Reply.json(OK_JSON);
    }

    // ------------------------------------------------------- response files

    /** data/responses/HOST/PATH served verbatim when the file exists. */
    private Reply cannedResponse(String host, String path) {
        File dir = new File(dataDir, "responses");
        if (!dir.isDirectory()) return null;
        String rel = safeRel(path);
        if (rel.isEmpty()) return null;
        File byHost = new File(dir, host);
        File[] tries = {
                new File(byHost, rel),
                new File(byHost, rel + ".json"),
                new File(dir, rel),
                new File(dir, rel + ".json"),
        };
        for (File f : tries) {
            if (f.isFile() && insideOf(dir, f)) {
                try {
                    return new Reply(Files.readAllBytes(f.toPath()), contentType(f.getName()), 200);
                } catch (IOException ignore) { /* fall through to the built-in route */ }
            }
        }
        return null;
    }

    /** Optional local mirror of static.thehunter.com under data/static/. */
    private Reply staticFile(String host, String path, String query) {
        File dir = new File(dataDir, "static");
        if (dir.isDirectory()) {
            String rel = safeRel(path);
            File exact = Mirror.destinationFor(dir,"https://"+host+path+(query==null?"":"?"+query));
            File[] tries = query == null ? new File[] { exact, new File(dir, rel) } : new File[] { exact };
            for (File f : tries) {
                if (f != null && f.isFile() && insideOf(dir, f)) {
                    try {
                        String type = host.equals("fonts.googleapis.com") ? "text/css" : contentType(path);
                        return new Reply(Files.readAllBytes(f.toPath()), type, 200);
                    } catch (IOException ignore) { /* fall through to 404 */ }
                }
            }
            // The live CDN no longer provides 64/128 item variants. Reuse the preserved
            // 256px PNG for those browser requests; keep the original 404s in the manifest.
            if(query==null && (host.equals("static.thehunter.com")||host.equals("static.thehunterbeta.com"))
                    && path.matches("/static/img/items/(64|128)/[A-Za-z0-9_.-]+\\.png")) {
                String large=path.replaceFirst("/items/(64|128)/","/items/256/");
                File f=Mirror.destinationFor(dir,"https://"+host+large);
                if(f!=null&&f.isFile()&&insideOf(dir,f))try{return new Reply(Files.readAllBytes(f.toPath()),"image/png",200);}catch(IOException ignore){}
            }
        }
        return Reply.notFound();
    }

    /** Strip anything that could walk out of the data directory. */
    static String safeRel(String path) {
        String p = path == null ? "" : path.replace('\\', '/');
        StringBuilder sb = new StringBuilder();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(seg);
        }
        return sb.toString();
    }

    private static boolean insideOf(File dir, File f) {
        try {
            return f.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static String contentType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png"))   return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif"))   return "image/gif";
        if (n.endsWith(".svg"))   return "image/svg+xml";
        if (n.endsWith(".woff"))  return "font/woff";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".ttf"))   return "font/ttf";
        if (n.endsWith(".otf"))   return "font/otf";
        if (n.endsWith(".blz"))   return "application/octet-stream";
        if (n.endsWith(".webm"))  return "video/webm";
        if (n.endsWith(".css"))   return "text/css";
        if (n.endsWith(".js"))    return "application/javascript";
        if (n.endsWith(".html"))  return "text/html";
        return "application/json";
    }


    /** Where this run's transcript goes, or null when recording is off. */
    public File recordFile() { return recordFile; }

    /**
     * Record a request we could only answer generically, so the gap is at least
     * documented. One file per endpoint (newest body wins) - not one per
     * request, or a long session would fill the disk.
     */
    private void captureBody(String path, String method, byte[] body) {
        if (!capture || body.length == 0) return;
        try {
            File dir = new File(dataDir, "capture");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            String name = method + "_" + safeRel(path).replace('/', '_');
            if (name.length() > 120) name = name.substring(0, 120);
            Files.write(new File(dir, name + ".txt").toPath(), body);
            log("  ++ unknown endpoint captured: data\\capture\\" + name + ".txt");
        } catch (IOException ignore) { }
    }

    // ------------------------------------------------------------- snapshot

    /** Durable between-session state. Offline only; live traffic is never altered. */
    synchronized SessionState session() {
        if (session == null) session = new SessionState(dataDir);
        return session;
    }

    /** Whether a stored position is restored on connect. */
    public void setResume(boolean on) { resume = on; }
    public boolean resume() { return resume; }

    /** True when forwarding to the official servers (recording), false when emulating offline. */
    public synchronized boolean isLive() { return liveProxy != null; }

    /** Where the hunting assist reads the game's own last reported position. */
    public File assistPositionFile() { return new File(baseDir, "logs/assist-position.txt"); }

    /**
     * The heartbeat carries the hunter's position as the game itself reports
     * it (xpos/ypos/zpos, every ~20 s). The hunting assist calibrates against
     * that: "x y z epoch-millis" in one line, replaced atomically.
     */
    private void writeAssistPosition(byte[] body) {
        try {
            Object hb = Json.parse(new String(body, StandardCharsets.UTF_8));
            if (!(hb instanceof java.util.Map)) return;
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) hb;
            if (!(m.get("xpos") instanceof Number) || !(m.get("ypos") instanceof Number) || !(m.get("zpos") instanceof Number)) return;
            String line = ((Number) m.get("xpos")).doubleValue() + " " + ((Number) m.get("ypos")).doubleValue() + " "
                    + ((Number) m.get("zpos")).doubleValue() + " " + System.currentTimeMillis() + "\n";
            File f = assistPositionFile();
            File dir = f.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File tmp = new File(dir, f.getName() + ".tmp");
            Files.write(tmp.toPath(), line.getBytes(StandardCharsets.US_ASCII));
            Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignore) { /* the assist simply waits for the next one */ }
    }

    /** Start time in minutes after midnight, or -1 to keep; weather id, or -1 to keep. */
    private volatile int startMinutes = -1, startWeather = -1;

    /**
     * The player's chosen time of day and weather for the next hunt. Applied
     * after the resume position, so a chosen time wins over "as I left it".
     * expedition.start_time is minutes after midnight (540 = 09:00, verified
     * against the heartbeat's time_of_day); weather 0 is every profile's
     * starting weather.
     */
    public void setHuntStart(int minutes, int weather) {
        startMinutes = minutes >= 0 && minutes < 1440 ? minutes : -1;
        startWeather = weather >= 0 && weather < 16 ? weather : -1;
    }

    private byte[] withHuntStart(byte[] snap) {
        if (startMinutes < 0 && startWeather < 0) return snap;
        try {
            Object root = Json.parse(new String(snap, StandardCharsets.UTF_8));
            Object exp = root instanceof java.util.Map ? ((java.util.Map<?, ?>) root).get("expedition") : null;
            if (!(exp instanceof java.util.Map)) return snap;
            java.util.Map<String, Object> e = Mods.object(exp);
            if (startMinutes >= 0) e.put("start_time", Long.valueOf(startMinutes));
            if (startWeather >= 0) e.put("weather", Long.valueOf(startWeather));
            log("  hunt starts at " + String.format("%02d:%02d", (startMinutes < 0 ? 540 : startMinutes) / 60,
                    (startMinutes < 0 ? 540 : startMinutes) % 60) + (startWeather >= 0 ? ", weather " + startWeather : ""));
            return Json.write(root, 0).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException malformed) {
            return snap;
        }
    }

    /** The account snapshot, re-read whenever it changes so profile edits apply live. */
    private byte[] snapshot() {
        File f = new File(dataDir, SNAPSHOT);
        long stamp = f.lastModified() * 31 + f.length();
        byte[] cached = snapCache;
        if (cached != null && stamp == snapStamp) return cached;
        byte[] fresh = fileBytes(SNAPSHOT);
        snapCache = fresh;
        snapStamp = stamp;
        if (fresh.length > 0) {
            cachedUserId = extractUserId(fresh);
            cachedExpedition = extractExpedition(fresh);
        }
        return fresh;
    }

    /** The snapshot's expedition block, serialized, or null if it has none. */
    private String expedition() {
        snapshot();
        return cachedExpedition;
    }

    /**
     * Pull the expedition out of the snapshot. Done once per snapshot change
     * rather than per request - it is a full parse of about a megabyte.
     */
    private static String extractExpedition(byte[] snap) {
        try {
            Object root = Json.parse(new String(snap, StandardCharsets.UTF_8));
            if (!(root instanceof java.util.Map)) return null;
            Object exp = ((java.util.Map<?, ?>) root).get("expedition");
            return exp == null ? null : Json.write(exp, 1);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The account's own user_id, so minted tokens match the served profile. */
    private String userId() {
        snapshot();
        return cachedUserId;
    }

    static String extractUserId(byte[] snap) {
        // Official connect responses can put account data after hundreds of KB
        // of world data; unrelated network clients can also have user_id keys.
        try {
            Object root = Json.parse(new String(snap, StandardCharsets.UTF_8));
            if (!(root instanceof java.util.Map)) return "0";
            for (String key : new String[]{"account", "account_info"}) {
                Object account = ((java.util.Map<?,?>)root).get(key);
                if (!(account instanceof java.util.Map)) continue;
                Object id = ((java.util.Map<?,?>)account).get("user_id");
                if (id instanceof Number || id instanceof String) {
                    String value = id.toString();
                    if (value.matches("[0-9]+")) return value;
                }
            }
        } catch (RuntimeException invalid) { }
        return "0";
    }

    // ------------------------------------------------------------------ jwt

    /** HS256-shaped JWT; the client cannot verify the signature (the key lived
     *  server-side), it only decodes the payload (exp/iss/jti...).
     *  Uses standard Base64 without padding because theHunter.exe's built-in
     *  JWT base64 decoder only accepts [A-Za-z0-9+/] and stops on '-' or '_',
     *  and caps exp at +1 year so it stays well within signed 32-bit time. */
    static String mintJwt(String userId) {
        try {
            long now = System.currentTimeMillis() / 1000L;
            String header = b64std("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload = b64std(("{\"thehunter_classic_id\":\"" + userId
                    + "\",\"iss\":\"theHunter classic ApiV1\",\"ip\":\"127.0.0.1\",\"jti\":\""
                    + Long.toHexString(now) + "\",\"exp\":" + (now + 86_400L * 365L)
                    + ",\"iat\":" + now + ",\"nbf\":" + (now - 10) + "}")
                    .getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("offline".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String seg = header + "." + payload;
            String sig = b64std(mac.doFinal(seg.getBytes(StandardCharsets.UTF_8)));
            return seg + "." + sig;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String b64std(byte[] b) {
        return java.util.Base64.getEncoder().withoutPadding().encodeToString(b);
    }

    // ------------------------------------------------------------------- io

    private static String host(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Host");
        return h == null ? null : h.split(":")[0].toLowerCase(Locale.ROOT);
    }

    private byte[] fileBytes(String name) {
        try {
            return Files.readAllBytes(new File(dataDir, name).toPath());
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /**
     * TLS identity for *.thehunter.com. Looked up on disk first (so the
     * certificates can be regenerated without rebuilding the tool) and on the
     * classpath second.
     */
    private SSLContext sslContext() throws IOException {
        char[] pass = "offline".toCharArray();
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            File onDisk = new File(baseDir, "certs/server.p12");
            if (onDisk.isFile()) {
                try (InputStream in = new FileInputStream(onDisk)) { ks.load(in, pass); }
            } else {
                try (InputStream in = EmuServer.class.getResourceAsStream("/certs/server.p12")) {
                    if (in == null) {
                        throw new IOException("certs\\server.p12 not found - expected it at "
                                + onDisk.getAbsolutePath());
                    }
                    ks.load(in, pass);
                }
            }
            loadedCertNames = namesIn(ks);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pass);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return ctx;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("TLS init failed: " + e, e);
        }
    }

    /** Every DNS name in the keystore's certificates. */
    private static java.util.Set<String> namesIn(KeyStore ks) {
        java.util.Set<String> out = new java.util.LinkedHashSet<String>();
        try {
            java.util.Enumeration<String> aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                java.security.cert.Certificate c = ks.getCertificate(aliases.nextElement());
                if (!(c instanceof java.security.cert.X509Certificate)) continue;
                java.util.Collection<java.util.List<?>> sans =
                        ((java.security.cert.X509Certificate) c).getSubjectAlternativeNames();
                if (sans == null) continue;
                for (java.util.List<?> san : sans) {
                    if (san.size() >= 2 && Integer.valueOf(2).equals(san.get(0))) {
                        out.add(String.valueOf(san.get(1)));
                    }
                }
            }
        } catch (Exception ignore) { }
        return out;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
        return bos.toByteArray();
    }

    private void log(String line) {
        String stamped = LocalDateTime.now().format(TS) + "  " + line;
        lastRequest = stamped;
        try {
            listener.onLine(stamped);
        } catch (RuntimeException ignore) { }
        try {
            File parent = logFile.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            Files.write(logFile.toPath(),
                    (stamped + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignore) { }
    }
}
