package offline;

import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class PreservationTests {
    public static void main(String[] args)throws Exception {
        Path temp=Files.createTempDirectory("hunter-preservation-tests-");
        int passed=0;
        try {
            File root=temp.resolve("static").toFile();
            File one=Mirror.destinationFor(root,"https://fonts.googleapis.com/css?family=Roboto");
            File two=Mirror.destinationFor(root,"https://fonts.googleapis.com/css?family=Other");
            check(one!=null&&!one.equals(two),"Query strings must have distinct paths");passed++;
            for(String url:Arrays.asList("file:///etc/passwd","https://static.thehunter.com/%2e%2e/secret","https://static.thehunter.com/a%5c..%5csecret","https://static.thehunter.com/x%3astream","https://user@static.thehunter.com/a.png"))
                check(Mirror.destinationFor(root,url)==null,"Unsafe asset path accepted");
            passed++;
            byte[] request={(byte)255,0,13,10,34},response={(byte)128,1,2};
            File journal=temp.resolve("capture.ndjson").toFile();
            CaptureJournal.append(journal,"POST","api.thehunter.com","/quote\"\n",null,request,201,"application/octet-stream",response,"live");
            Map<String,Object> record=Mods.object(Json.parse(new String(Files.readAllBytes(journal.toPath()),StandardCharsets.UTF_8).trim()));
            check(Arrays.equals(request,Base64.getDecoder().decode((String)record.get("bodyBase64"))),"Binary request corrupted");
            check(Arrays.equals(response,Base64.getDecoder().decode((String)record.get("responseBase64"))),"Binary response corrupted");
            check(record.get("body")==null,"Invalid UTF8 treated as text");passed++;
            ExecutorService pool=Executors.newFixedThreadPool(4);List<Future<?>> jobs=new ArrayList<Future<?>>();
            try{for(int i=0;i<40;i++)jobs.add(pool.submit(()->{try{CaptureJournal.append(journal,"GET","host","/",null,new byte[0],200,"x",new byte[0],"test");}catch(IOException e){throw new RuntimeException(e);}}));for(Future<?> f:jobs)f.get();}finally{pool.shutdownNow();}
            List<String> lines=Files.readAllLines(journal.toPath(),StandardCharsets.UTF_8);check(lines.size()==41,"Journal records lost");for(String line:lines)Json.parse(line);passed++;
            for(String host:Arrays.asList("127.0.0.1","api.thehunter.com.evil.test","evilthehunter.com","api.huntoffline.test","thehunter.com:443"))check(!LiveProxy.allowed(host),"Proxy accepted unexpected host");
            check(LiveProxy.allowed("gameserver.thehunter.com"),"Official host rejected");passed++;
            StringBuilder redirects = new StringBuilder();
            for (String host : LiveReadiness.requiredHosts()) redirects.append("127.0.0.1 ").append(host.toUpperCase(Locale.ROOT)).append(" # capture\n");
            check(LiveReadiness.missingRedirects(redirects.toString()).isEmpty(),"Valid live redirects rejected");
            check(!LiveReadiness.missingRedirects(null).isEmpty(),"Unreadable hosts accepted");
            check(!LiveReadiness.missingRedirects("# " + redirects).isEmpty(),"Commented redirect accepted");
            check(!LiveReadiness.missingRedirects(redirects + "::1 api.thehunter.com\n").isEmpty(),"IPv6 conflict accepted for IPv4 listener");
            check(!LiveReadiness.missingRedirects(redirects + "104.19.191.4 gameserver.thehunter.com\n").isEmpty(),"Conflicting public mapping accepted");passed++;
            check(!LiveReadiness.missingRedirects(redirects + "127.0.0.1 punchthrough.thehunter.com\n").isEmpty(),"Offline NAT redirect accepted for live capture");
            check(!LiveReadiness.missingRedirects(redirects + "127.0.0.1 www.thehunter.com\n").isEmpty(),"Offline website redirect accepted for live capture");passed++;
            for(String ip:Arrays.asList("127.0.0.1","10.2.3.4","192.168.1.1","169.254.1.1","172.16.0.1","999.1.1.1","224.1.1.1"))check(!LiveProxy.publicIpv4(ip),"Private DNS accepted");
            check(LiveProxy.publicIpv4("104.19.191.4"),"Public DNS rejected");passed++;
            Map<String,List<String>> headers=LiveProxy.responseHeaders(Arrays.asList("HTTP/1.1 100 Continue","X-Old: ignored","","HTTP/1.1 200 OK","Content-Type: application/json","Set-Cookie: a=1","Set-Cookie: b=2","Transfer-Encoding: chunked"));
            check(!headers.containsKey("X-Old")&&!headers.containsKey("Transfer-Encoding")&&headers.get("Set-Cookie").size()==2,"Response header parsing failed");passed++;
            Path asset=Mirror.destinationFor(new File(temp.toFile(),"data/static"),"https://fonts.googleapis.com/css?family=Roboto").toPath();
            Preservation.atomic(asset.toFile(),"body{color:red}".getBytes(StandardCharsets.UTF_8));
            EmuServer server=new EmuServer(temp.toFile(),temp.resolve("log").toFile());
            Method route=EmuServer.class.getDeclaredMethod("route",String.class,String.class,String.class,byte[].class,String.class);route.setAccessible(true);
            Object reply=route.invoke(server,"fonts.googleapis.com","/css","GET",new byte[0],"family=Roboto");
            Field status=reply.getClass().getDeclaredField("status"),type=reply.getClass().getDeclaredField("type");status.setAccessible(true);type.setAccessible(true);
            check((Integer)status.get(reply)==200&&type.get(reply).equals("text/css"),"Query asset not served as CSS");
            reply=route.invoke(server,"fonts.googleapis.com","/css","GET",new byte[0],"family=Missing");check((Integer)status.get(reply)==404,"Unknown query used unrelated asset");passed++;
            Preservation.atomic(Mirror.destinationFor(new File(temp.toFile(),"data/static"),"https://static.thehunter.com/static/img/items/256/test.png"),new byte[]{(byte)137,80,78,71,13,10,26,10});
            reply=route.invoke(server,"static.thehunter.com","/static/img/items/64/test.png","GET",new byte[0],null);
            check((Integer)status.get(reply)==200&&type.get(reply).equals("image/png"),"Missing thumbnail did not use preserved large image");passed++;
            check(Preservation.sha256("abc".getBytes(StandardCharsets.UTF_8)).equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),"Checksum incorrect");passed++;
            File liveData=temp.resolve("live-data").toFile();
            byte[] snapshot="{\"inventory\":{},\"populations\":[],\"locations\":[],\"spawn\":{},\"expedition\":{\"lodge\":0}}".getBytes(StandardCharsets.UTF_8);
            check(LiveSnapshots.capture(liveData,snapshot).startsWith("LIVE snapshot archived"),"Complete live snapshot not archived");
            check(Harvest.packFor(liveData,0).isFile(),"Live reserve pack missing");
            check(!new File(liveData,EmuServer.SNAPSHOT).exists(),"Live capture overwrote served offline profile");
            check(!LiveSnapshots.capture(liveData,"{\"err\":1}".getBytes(StandardCharsets.UTF_8)).startsWith("LIVE snapshot"),"Error response archived as snapshot");passed++;
            byte[] secondary = new String(snapshot,StandardCharsets.UTF_8).replace("\"lodge\":0", "\"lodge\":1,\"x\":-13661").getBytes(StandardCharsets.UTF_8);
            LiveSnapshots.capture(liveData, secondary);
            Map<String,Object> reservePack=Mods.object(Json.parse(new String(Files.readAllBytes(Harvest.packFor(liveData,0).toPath()),StandardCharsets.UTF_8)));
            check(reservePack.get("lodge").equals(1L),"Secondary lodge metadata lost");
            Map<String,Object> merged=new LinkedHashMap<String,Object>();
            check(Harvest.applyReserve(merged,liveData,0)!=null,"Secondary lodge merge failed");
            check(Mods.object(merged.get("expedition")).get("lodge").equals(1L),"Secondary lodge reset to main lodge");
            check(Harvest.startLabel(liveData,0).contains("South Cliff"),"Saved lodge missing from menu label");
            File served=new File(liveData,EmuServer.SNAPSHOT);Preservation.atomic(served,snapshot);
            Unlocker.Options options=Unlocker.Options.none();options.reserve=0;
            new Unlocker(served,new File(liveData,"mods")).apply(options);
            Map<String,Object> applied=Mods.object(Json.parse(new String(Files.readAllBytes(served.toPath()),StandardCharsets.UTF_8)));
            check(Mods.object(applied.get("expedition")).get("lodge").equals(1L),"Profile pipeline reset secondary lodge");passed++;
            String padding=String.join("",Collections.nCopies(5000,"x"));
            String reordered="{\"network\":{\"user_id\":99},\"padding\":\""+padding+"\",\"account\":{\"user_id\":42}}";
            check(EmuServer.extractUserId(reordered.getBytes(StandardCharsets.UTF_8)).equals("42"),"Account ID scan used wrong block or truncated profile");
            check(EmuServer.extractUserId("{\"account_info\":{\"user_id\":\"43\"}}".getBytes(StandardCharsets.UTF_8)).equals("43"),"Account info fallback failed");passed++;
            String fake=String.join("",Collections.nCopies(40,"a"));
            Map<String,Object> authReply=new LinkedHashMap<String,Object>();
            authReply.put("err",0L);authReply.put("access_token",fake);authReply.put("user_id",42L);authReply.put("expires",300L);
            File launchCapture=temp.resolve("launch-capture").toFile();launchCapture.mkdirs();
            File authJournal=new File(launchCapture,"session-test.ndjson");
            CaptureJournal.append(authJournal,"GET","gameserver.thehunter.com","/json/rgc-01-00/EmoteLauncher/token/?session_ticket=private",null,new byte[0],200,"application/json",Json.write(authReply,0).getBytes(StandardCharsets.UTF_8),"live");
            LiveLaunch.Token token=LiveLaunch.latestToken(launchCapture,100);
            check(token.user.equals("42"),"Official Steam token not selected");
            try {LiveLaunch.latestToken(launchCapture,250);throw new AssertionError("Nearly expired token accepted");}catch(IOException expected){}
            Map<String,Object> authRecord=Mods.object(Json.parse(Files.readAllLines(authJournal.toPath(),StandardCharsets.UTF_8).get(0)));
            authRecord.put("source","emulator");check(LiveLaunch.fromRecord(authRecord)==null,"Emulated token used for live authentication");
            authRecord.put("source","live");authRecord.put("host","api.evil.test");check(LiveLaunch.fromRecord(authRecord)==null,"Wrong origin accepted for Steam token");passed++;
            Map<String,Object> launchReply=new LinkedHashMap<String,Object>();
            launchReply.put("status","ok");launchReply.put("session",fake);launchReply.put("access_token",fake);launchReply.put("refresh_token",fake);
            check(LiveLaunch.connectArgument(200,Json.write(launchReply,0).getBytes(StandardCharsets.UTF_8)).startsWith("/connect:hunt://gameserver.thehunter.com/"),"Official session URI incorrect");
            try{LiveLaunch.connectArgument(401,new byte[0]);throw new AssertionError("Rejected session accepted");}catch(IOException expected){}
            launchReply.put("session","x & echo secret");
            try{LiveLaunch.connectArgument(200,Json.write(launchReply,0).getBytes(StandardCharsets.UTF_8));throw new AssertionError("Shell metacharacters accepted in token");}catch(IOException expected){}
            check(new String(LiveLaunch.requestBody(token),StandardCharsets.US_ASCII).startsWith("start=1&loctype=LODGE&reserve=1&time=540&loadout_id=0&"),"Launch request diverged from captured lodge parameters");passed++;
            File matchingProfile=new File(liveData,"capture/live-profiles/account.json");
            Preservation.atomic(matchingProfile,"{\"account\":{\"user_id\":42}}".getBytes(StandardCharsets.UTF_8));
            LiveLaunch.requireCapturedAccount(liveData,"42");
            try{LiveLaunch.requireCapturedAccount(liveData,"99");throw new AssertionError("Unmatched token account accepted");}catch(IOException expected){}passed++;
            check(new String(LiveLaunch.requestBody(token,11),StandardCharsets.US_ASCII).startsWith("start=1100&loctype=LODGE&reserve=12&"),"Reserve API IDs incorrect");
            Map<String,Object> world=Mods.object(Json.parse("{\"inventory\":{},\"locations\":[],\"spawn\":[],\"expedition\":{\"lodge\":100},\"populations\":[{\"reserve\":2}]}"));
            check(CaptureWatch.complete(world,1),"Complete target world rejected");check(!CaptureWatch.complete(world,0),"Wrong world accepted");
            world.put("populations",Collections.singletonList(Collections.singletonMap("reserve",-1L)));check(!CaptureWatch.complete(world,1),"Dog-only population accepted");passed++;
            File catalogueBase=temp.resolve("catalogue-test").toFile(),catalogueGame=new File(catalogueBase,"game");catalogueGame.mkdirs();
            File catalogueRun=new File(catalogueBase,"data/capture/catalogues/test");catalogueRun.mkdirs();
            byte[] catalogueBytes="{\"items\":[{\"image\":\"new_catalogue_item\"}],\"tutorials\":[{\"url\":\"https://static.thehunter.com/tutorial/test.scn\"}],\"challenge\":{\"image\":\"https://photo.thehunter.com/challenges/With Space.png\"}}".getBytes(StandardCharsets.UTF_8);
            String catalogueHash=Preservation.sha256(catalogueBytes);
            File catalogueBody=new File(catalogueRun,catalogueHash+".body");Preservation.atomic(catalogueBody,catalogueBytes);
            Map<String,Object> catalogueEntry=new LinkedHashMap<String,Object>();
            catalogueEntry.put("status",200L);catalogueEntry.put("sha256",catalogueHash);catalogueEntry.put("file",catalogueBody.getName());
            catalogueEntry.put("host","api.thehunter.com");catalogueEntry.put("path","/v1/Application/application");
            File catalogueManifest=new File(catalogueRun,"manifest.json");
            Preservation.atomic(catalogueManifest,Json.write(Collections.singletonList(catalogueEntry),0).getBytes(StandardCharsets.UTF_8));
            Preservation.atomic(new File(catalogueBase,"data/research/nested/page.html"),"<img src=\"https://static.thehunter.com/static/img/nested.png\">".getBytes(StandardCharsets.UTF_8));
            Preservation.prepare(catalogueBase,catalogueGame);
            String cataloguePlan=new String(Files.readAllBytes(new File(catalogueBase,"data/preservation/asset-plan.json").toPath()),StandardCharsets.UTF_8);
            check(cataloguePlan.contains("new_catalogue_item.png")&&cataloguePlan.contains("tutorial/test.scn")&&cataloguePlan.contains("nested.png"),"Catalogue or nested research assets omitted");
            check(cataloguePlan.contains("photo.thehunter.com/challenges/With%20Space.png"),"Spaced official artwork URL lost");
            Preservation.atomic(catalogueBody,"corrupt".getBytes(StandardCharsets.UTF_8));
            try{Preservation.prepare(catalogueBase,catalogueGame);throw new AssertionError("Corrupt catalogue accepted");}catch(IOException expected){}passed++;
            catalogueEntry.put("file","../../outside.body");
            Preservation.atomic(catalogueManifest,Json.write(Collections.singletonList(catalogueEntry),0).getBytes(StandardCharsets.UTF_8));
            try{Preservation.prepare(catalogueBase,catalogueGame);throw new AssertionError("Escaping catalogue reference accepted");}catch(IOException expected){}passed++;
            System.out.println("PASS: "+passed+" preservation/transport regression groups");
        }finally{try(java.util.stream.Stream<Path> paths=Files.walk(temp)){for(Path p:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator)Files.delete(p);}}
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}
