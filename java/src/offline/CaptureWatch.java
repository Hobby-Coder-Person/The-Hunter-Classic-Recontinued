package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Observe one authorized visit. Never starts or stops the game. */
public final class CaptureWatch {
    private CaptureWatch() { }
    public static void main(String[] args)throws Exception {
        if(args.length!=3)throw new IllegalArgumentException("Usage: offline.CaptureWatch reserve sinceEpochMillis timeoutSeconds");
        int reserve=Integer.parseInt(args[0]);long since=Long.parseLong(args[1]);int timeout=Integer.parseInt(args[2]);
        if(reserve<0||reserve>=Reserves.count()||timeout<1||timeout>600)throw new IllegalArgumentException("Invalid watcher bounds");
        File base=Setup.home(),data=new File(base,"data"),game=Setup.findGameExe(base).getParentFile();
        long deadline=System.currentTimeMillis()+timeout*1000L;
        System.out.println("Watching "+Reserves.RESERVE_NAMES[reserve]+" for a new official snapshot and loaded game state...");
        while(System.currentTimeMillis()<deadline) {
            String verified=verify(data,game,reserve,since);
            if(verified!=null) {
                System.out.println(verified);
                return;
            }
            Thread.sleep(1000);
        }
        System.err.println("STOP: no matching complete live capture AND running game state before timeout. Do not advance automatically.");System.exit(2);
    }

    /**
     * One check: a complete official profile for this reserve archived since
     * {@code since}, and a netlog showing the client reached its running state.
     * Writes the visit receipt and describes it, or returns null when either
     * half is still missing.
     */
    static String verify(File data,File game,int reserve,long since)throws IOException {
        File capture=freshProfile(data,reserve,since);
        if(capture==null || !loaded(game,reserve,since))return null;
        Map<String,Object> root=Mods.object(Json.parse(new String(Files.readAllBytes(capture.toPath()),StandardCharsets.UTF_8)));
        int count=0;for(Object o:(List<?>)root.get("populations"))if(o instanceof Map&&Long.valueOf(reserve+1).equals(((Map<?,?>)o).get("reserve")))count++;
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("reserve",reserve);result.put("name",Reserves.RESERVE_NAMES[reserve]);result.put("lodge",Harvest.lodgeOf(root,reserve));
        result.put("profileSha256",capture.getName().replace(".json",""));result.put("worldPopulations",count);result.put("verifiedAt",java.time.Instant.now().toString());
        Preservation.atomic(new File(data,"preservation/visits/reserve_"+reserve+".json"),Json.write(result,2).getBytes(StandardCharsets.UTF_8));
        return "VERIFIED "+Reserves.RESERVE_NAMES[reserve]+": "+count+" world populations, lodge "+Harvest.lodgeOf(root,reserve)+", client reached running state.";
    }
    static boolean complete(Map<String,Object> root,int reserve) {
        if(Harvest.reserveOf(root)!=reserve||!(root.get("inventory") instanceof Map)||!(root.get("populations") instanceof List)
                ||!(root.get("locations") instanceof List||root.get("locations") instanceof Map)
                ||!(root.get("spawn") instanceof List||root.get("spawn") instanceof Map))return false;
        for(Object o:(List<?>)root.get("populations"))if(o instanceof Map&&Long.valueOf(reserve+1).equals(((Map<?,?>)o).get("reserve")))return true;
        return false;
    }
    static File freshProfile(File data,int reserve,long since)throws IOException {
        File[] files=new File(data,"capture/live-profiles").listFiles((dir,name)->name.matches("[a-f0-9]{64}\\.json"));
        if(files!=null)for(File file:files)if(file.lastModified()>=since) {
            byte[] bytes=Files.readAllBytes(file.toPath());
            if(!file.getName().equals(Preservation.sha256(bytes)+".json"))throw new IOException("Live profile checksum mismatch");
            try {Map<String,Object> root=Mods.object(Json.parse(new String(bytes,StandardCharsets.UTF_8)));if(complete(root,reserve))return file;}
            catch(RuntimeException invalid){throw new IOException("Invalid archived live profile",invalid);}
        }
        return null;
    }
    static boolean loaded(File game,int reserve,long since)throws IOException {
        File[] logs=game.listFiles((dir,name)->name.endsWith(".netlog"));
        if(logs!=null)for(File file:logs) {
            if(Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes.class).creationTime().toMillis()<since-2000)continue;
            String text=new String(Files.readAllBytes(file.toPath()),StandardCharsets.ISO_8859_1);
            int start=text.indexOf("Loading reserve "+reserve+"\r");
            if(start<0)start=text.indexOf("Loading reserve "+reserve+"\n");
            if(start>=0&&text.indexOf("CGameStateRun::OnEnter()",start)>start)return true;
        }
        return false;
    }
}
