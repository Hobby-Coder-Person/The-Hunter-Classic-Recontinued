package offline;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Player-invoked online launch using an already-issued official Steam token. */
public final class LiveLaunch {
    private LiveLaunch() { }
    static final class Token {
        final String access, user;
        final long expires, issued;
        Token(String access,String user,long expires,long issued) {
            this.access=access;this.user=user;this.expires=expires;this.issued=issued;
        }
    }

    public static void main(String[] args) {
        try {
            boolean reserveMode=args.length==2 && (args[0].equals("--launch-reserve") || args[0].equals("--check-reserve"));
            if (!reserveMode && (args.length!=1 || !(args[0].equals("--check") || args[0].equals("--launch"))))
                throw new IOException("Usage: offline.LiveLaunch --check, --launch, --check-reserve N or --launch-reserve N");
            int reserve=reserveMode?Integer.parseInt(args[1]):0;
            File base=Setup.home();
            if (args[0].startsWith("--check")) {
                System.out.println(check(base,reserve));
                System.out.println("Check only: no server requests or game launch performed.");
                return;
            }
            System.out.println(launchReserve(base,reserve));
        } catch (Exception e) {
            System.err.println("Live launch stopped: "+e.getMessage());
            System.exit(1);
        }
    }

    /** Local-only readiness for an online visit: token, account and lodge. No network. */
    static String check(File base,int reserve)throws IOException {
        if (reserve<0 || reserve>=Reserves.count()) throw new IOException("Reserve must be 0 through 11.");
        File data=new File(base,"data");
        Token token=latestToken(new File(data,"capture"),System.currentTimeMillis()/1000);
        requireCapturedAccount(data,token.user);
        requireKnownLodge(data,reserve);
        File game=Setup.findGameExe(base);
        if (game==null || !game.isFile()) throw new IOException("Game executable not found.");
        return "Official Steam token found; expires "+Instant.ofEpochSecond(token.expires)+".\n"
                +"Target: "+Reserves.RESERVE_NAMES[reserve]+", lodge "+startLodge(reserve)+", 09:00, current equipment.";
    }

    /**
     * One official launch request for this reserve, then the game is started.
     * Needs live routing and the recorder running; never retries.
     */
    static String launchReserve(File base,int reserve)throws IOException {
        String checked=check(base,reserve);
        File data=new File(base,"data");
        Token token=latestToken(new File(data,"capture"),System.currentTimeMillis()/1000);
        File game=Setup.findGameExe(base);
        List<String> problems=LiveReadiness.problems();
        if (!problems.isEmpty()) throw new IOException("Live routing is not ready: recording mode is not switched on.");
        requireRecorder(new URL("http://127.0.0.1/_offline/live-status"));
        // One official request, never retried.
        Map<String,List<String>> headers=new LinkedHashMap<String,List<String>>();
        headers.put("Content-Type",Collections.singletonList("application/x-www-form-urlencoded"));
        byte[] request=requestBody(token,reserve);
        LiveProxy.Response response=new LiveProxy(data).forward("api.thehunter.com","/v1/Launch/start","POST",true,headers,request);
        File journal=new File(data,"capture/session-live-launch-"+UUID.randomUUID()+".ndjson");
        CaptureJournal.append(journal,"POST","api.thehunter.com","/v1/Launch/start",null,request,response.status,"application/json",response.body,"live");
        String connect=connectArgument(response.status,response.body);
        // Same quoting as the toolkit's verified native launch path. Tokens
        // are restricted to hex before they can enter this Windows command.
        new ProcessBuilder("cmd","/c","start","","\""+game.getAbsolutePath()+"\"",
                "\""+connect+"\"","\"/param:41\"","\"/steam\"")
                .directory(game.getParentFile()).start();
        return checked+"\nOfficial session accepted. Starting the game; keep the recorder open.";
    }

    static byte[] requestBody(Token token) {
        return requestBody(token,0);
    }
    static int startLodge(int reserve) { return reserve==0?1:Reserves.lodgeFor(reserve); }
    static byte[] requestBody(Token token,int reserve) {
        if (reserve<0 || reserve>=Reserves.count()) throw new IllegalArgumentException("Unknown reserve");
        // These exact non-secret parameters were observed in the successful launch.
        // The launch API's reserve numbering is one-based, matching populations.
        return ("start="+startLodge(reserve)+"&loctype=LODGE&reserve="+(reserve+1)+"&time=540&loadout_id=0&oauth_access_token="+token.access).getBytes(StandardCharsets.US_ASCII);
    }

    static void requireKnownLodge(File data,int reserve)throws IOException {
        File[] profiles=new File(data,"capture/live-profiles").listFiles((dir,name)->name.endsWith(".json"));
        if (profiles!=null) for (File file:profiles) {
            Map<String,Object> profile=Mods.object(Json.parse(new String(Files.readAllBytes(file.toPath()),StandardCharsets.UTF_8)));
            Object locations=profile.get("locations_descr");
            if (locations instanceof List) for (Object entry:(List<?>)locations) {
                if (entry instanceof Map && Long.valueOf(startLodge(reserve)).equals(((Map<?,?>)entry).get("id"))) return;
            }
        }
        throw new IOException("Selected lodge was not found in the archived official location catalogue.");
    }

    static Token fromRecord(Map<String,Object> record) {
        try {
            if (!"live".equals(record.get("source")) || !"gameserver.thehunter.com".equals(record.get("host"))
                    || !"GET".equals(record.get("method")) || !Long.valueOf(200).equals(record.get("responseStatus"))) return null;
            String path=String.valueOf(record.get("path")).split("\\?",2)[0];
            if (!path.equals("/json/rgc-01-00/EmoteLauncher/token/")) return null;
            Map<String,Object> reply=Mods.object(Json.parse(new String(Base64.getDecoder().decode((String)record.get("responseBase64")),StandardCharsets.UTF_8)));
            if (!Long.valueOf(0).equals(reply.get("err"))) return null;
            String access=hexToken(reply.get("access_token"));
            String user=String.valueOf(reply.get("user_id"));
            if (!user.matches("[1-9][0-9]*") || !(reply.get("expires") instanceof Long)) return null;
            return new Token(access,user,((Number)reply.get("expires")).longValue(),Instant.parse((String)record.get("t")).toEpochMilli());
        } catch (RuntimeException | IOException invalid) { return null; }
    }

    static Token latestToken(File capture,long now)throws IOException {
        File[] files=capture.listFiles((dir,name)->name.startsWith("session-")&&name.endsWith(".ndjson"));
        Token latest=null;
        if (files!=null) for (File file:files) {
            if (file.length()>128L*1024*1024) continue;
            try (BufferedReader reader=Files.newBufferedReader(file.toPath(),StandardCharsets.UTF_8)) {
                String line;
                while ((line=reader.readLine())!=null) {
                    // Skip large gameplay profiles and old unpaired request journals.
                    if (line.length()>65536 || !line.contains("EmoteLauncher/token/")) continue;
                    try {
                        Token token=fromRecord(Mods.object(Json.parse(line)));
                        if (token!=null && (latest==null || token.issued>latest.issued)) latest=token;
                    } catch (RuntimeException invalid) { /* incomplete last line */ }
                }
            }
        }
        if (latest==null) throw new IOException("No successful official Steam sign-in is recorded. Run the Steam launcher with the recorder first.");
        if (latest.expires<=now+60) throw new IOException("Latest official token has expired or expires shortly. Reopen the Steam launcher with recording enabled to obtain a fresh one.");
        return latest;
    }

    static void requireCapturedAccount(File data,String user)throws IOException {
        File[] profiles=new File(data,"capture/live-profiles").listFiles((dir,name)->name.endsWith(".json"));
        if (profiles!=null) for (File file:profiles) {
            if (file.length()>64L*1024*1024) continue;
            if (user.equals(EmuServer.extractUserId(Files.readAllBytes(file.toPath())))) return;
        }
        throw new IOException("Token account does not match an archived official profile; no session requested.");
    }

    static void requireRecorder(URL url)throws IOException {
        HttpURLConnection connection=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(2000);connection.setReadTimeout(2000);connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode()!=200) throw new IOException("Start the updated record_live.cmd first.");
            Map<String,Object> status;
            try(InputStream in=connection.getInputStream()) {
                status=Mods.object(Json.parse(new String(Preservation.readBounded(in,4096),StandardCharsets.UTF_8)));
            } catch (RuntimeException invalid) { throw new IOException("Unrecognized local service; start the updated live recorder."); }
            if (!"thehunter-recorder".equals(status.get("service")) || !"live".equals(status.get("mode")))
                throw new IOException("Local server is not the live recorder. Close the offline server and run record_live.cmd.");
        } catch (ConnectException missing) { throw new IOException("Live recorder is not running. Start record_live.cmd first."); }
        finally { connection.disconnect(); }
    }

    static String connectArgument(int status,byte[] bytes)throws IOException {
        if (status!=200) throw new IOException("Official launch returned HTTP "+status+". Request was not retried.");
        Map<String,Object> reply;
        try {reply=Mods.object(Json.parse(new String(bytes,StandardCharsets.UTF_8)));}
        catch (RuntimeException invalid) {throw new IOException("Official launch response was not a session object.");}
        if (!"ok".equals(reply.get("status")) || reply.get("errorCode")!=null
                || (reply.containsKey("err") && !Long.valueOf(0).equals(reply.get("err"))))
            throw new IOException("Official server declined the session. Renew sign-in through Steam; no game launched.");
        return "/connect:hunt://gameserver.thehunter.com/"+hexToken(reply.get("session"))
                +"/lang/en_US/access_token/"+hexToken(reply.get("access_token"))
                +"/refresh_token/"+hexToken(reply.get("refresh_token"));
    }

    private static String hexToken(Object value)throws IOException {
        if (!(value instanceof String) || !((String)value).matches("[a-fA-F0-9]{40}"))
            throw new IOException("Unexpected official token format; no game launched.");
        return (String)value;
    }
}
