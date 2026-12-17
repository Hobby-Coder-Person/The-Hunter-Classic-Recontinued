package offline;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;

/** Local inventory, immutable cache backup, and bounded asset discovery. Never launches the game. */
public final class Preservation {
    private final File base, data, game;
    private final Map<String, Object> requests = new TreeMap<String, Object>();
    private static final Pattern URLS = Pattern.compile("(?:https?:)?//(?:[a-zA-Z0-9.-]+)/(?:[^\\s\"'<>\\\\])+", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATIC = Pattern.compile("/static/[a-zA-Z0-9_./-]+\\.(?:png|jpg|jpeg|gif|svg|woff2?|ttf|otf|css|js|webm)", Pattern.CASE_INSENSITIVE);

    private Preservation(File base, File game) { this.base=base; this.data=new File(base,"data"); this.game=game; }
    public static void main(String[] args) throws Exception {
        File base = new File(System.getProperty("user.dir"));
        Preservation p = new Preservation(base, new File(args.length > 1 ? args[1] : "../game"));
        if (args.length == 0 || !args[0].equals("--prepare")) throw new IllegalArgumentException("Usage: offline.Preservation --prepare [gameDir]");
        p.prepare();
    }
    public static void prepare(File base,File game)throws Exception {new Preservation(base,game).prepare();}
    private void prepare()throws Exception {
        backup();
        extractClientReferences();
        recoverCache();
        plan();
    }

    private void extractClientReferences()throws IOException {
        File tab=new File(game,"archives/pc11.tab"),arc=new File(game,"archives/pc11.arc");
        if(!tab.isFile()||!arc.isFile()){System.out.println("Client archive absent; using cached asset references only.");return;}
        byte[] table=Files.readAllBytes(tab.toPath());
        if(table.length<4||(table.length-4)%16!=0||integer(table,0)!=0x800)throw new IOException("Unsupported archive table layout; no archive changes made");
        int count=0;
        try(RandomAccessFile in=new RandomAccessFile(arc,"r")) {
            for(int i=4;i<table.length;i+=16) {
                long offset=Integer.toUnsignedLong(integer(table,i+4));int size=integer(table,i+8);
                if(size<15||size>4_000_000||offset+size>in.length())continue;
                byte[] prefix=new byte[Math.min(size,256)];in.seek(offset);in.readFully(prefix);
                String head=new String(prefix,StandardCharsets.UTF_8).trim();
                if(!(head.startsWith("<!doctype")||head.startsWith("<!DOCTYPE")||head.startsWith("<html")||head.startsWith("@font-face")||head.startsWith("/*")||head.startsWith("html")||head.startsWith("var requirejs")))continue;
                byte[] bytes=new byte[size];in.seek(offset);in.readFully(bytes);String text=new String(bytes,StandardCharsets.UTF_8);
                if(!(text.contains("/static/")||text.contains("hunter_domain")||text.contains("@font-face")||text.contains("fonts.googleapis.com")||text.contains("cdnjs.cloudflare.com")))continue;
                File target=new File(data,"research/pc11-"+Integer.toHexString(integer(table,i))+".txt");
                if(!target.exists())atomic(target,bytes);count++;
            }
        }
        System.out.println("Read "+count+" client UI resources for asset references; game archives unchanged.");
    }

    private void backup() throws Exception {
        List<Object> files = new ArrayList<Object>();
        File[] source = game.listFiles((dir,name) -> name.startsWith("json_") && name.endsWith(".json"));
        if (source == null) throw new IOException("Cannot read game cache: " + game);
        for (File file : source) {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String hash = sha256(bytes);
            File dest = new File(data, "preservation/snapshots/" + hash + "/" + file.getName());
            if (!dest.isFile()) atomic(dest, bytes);
            Map<String,Object> entry = new LinkedHashMap<String,Object>();
            entry.put("name",file.getName()); entry.put("bytes",bytes.length); entry.put("sha256",hash);
            entry.put("path",relative(dest)); files.add(entry);
        }
        Map<String,Object> manifest = new LinkedHashMap<String,Object>();
        manifest.put("createdAt",java.time.Instant.now().toString()); manifest.put("files",files);
        atomic(new File(data,"preservation/cache-manifest.json"),Json.write(manifest,2).getBytes(StandardCharsets.UTF_8));
        System.out.println("Archived " + files.size() + " JSON caches with SHA-256 hashes (private local backup).");
        Map<String,Object> current = read(new File(game,EmuServer.SNAPSHOT));
        if (current != null) {
            int reserve = Harvest.reserveOf(current);
            if (reserve >= 0 && !Harvest.packFor(data,reserve).exists()) System.out.println(Harvest.captureCurrent(game,data));
        }
    }

    private void plan() throws Exception {
        File original = new File(data,EmuServer.SNAPSHOT+".orig");
        for (String url : Mirror.urls(original.isFile()?original:new File(data,EmuServer.SNAPSHOT),game)) add(url,"profile/catalogue");
        File[] caches = game.listFiles((dir,name)->name.startsWith("json_")&&name.endsWith(".json"));
        if(caches!=null) for(File f:caches) {
            String source=new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);
            scan(source,"cache:"+f.getName(),null);
            try { collect(Json.parse(source), f.getName()); } catch(RuntimeException e) { System.out.println("Cannot parse "+f.getName()+": "+e.getMessage()); }
        }
        // Catalogue captures contain mission/store assets absent from a player inventory.
        scanCatalogues();
        // Live sessions do not reliably refresh game/json_*.json. Include the
        // separately archived official profiles without replacing the offline one.
        File[] liveProfiles = new File(data,"capture/live-profiles").listFiles((dir,name)->name.endsWith(".json"));
        if (liveProfiles != null) for (File f : liveProfiles) {
            String source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Map<String,Object> profile = read(f);
            if (profile == null) continue;
            collect(profile, "live profile");
            scan(source, "live profile", null);
            for (String url : Mirror.urls(f,game)) add(url,"live profile/catalogue");
        }
        File researchRoot=new File(data,"research");
        if(researchRoot.isDirectory())try(java.util.stream.Stream<Path> walk=Files.walk(researchRoot.toPath())) {
            for(Path f:(Iterable<Path>)walk.filter(Files::isRegularFile)::iterator)
                if(Files.size(f)<4_000_000)scan(new String(Files.readAllBytes(f),StandardCharsets.UTF_8),"client:"+f.getFileName(),null);
        }
        // Discovered client map bounds: global 8192px atlas, zooms 2..5, TMS/noWrap.
        // These are candidate tiles; a 404 is recorded, never synthesized as a valid map.
        for(int z=2;z<=5;z++) for(int x=0;x<(1<<z);x++) for(int y=0;y<(1<<z);y++)
            add("https://map.thehunter.com/v7/tiles/"+z+"/"+x+"/"+y+".jpg","client map grid (zooms 2..5)");
        // Live and beta content may differ. Keep them separate instead of silently substituting.
        for(String url:new ArrayList<String>(requests.keySet())) {
            if(url.contains("static.thehunterbeta.com")) add(url.replace("static.thehunterbeta.com","static.thehunter.com"),"live counterpart");
            if(url.contains("static.thehunter.com")) add(url.replace("static.thehunter.com","static.thehunterbeta.com"),"beta counterpart");
        }
        // Follow CSS references in downloaded or recovered assets on every planning pass.
        File mirror=new File(data,"static");
        if(mirror.isDirectory()) try(java.util.stream.Stream<Path> walk=Files.walk(mirror.toPath())) {
            for(Path f:(Iterable<Path>)walk.filter(Files::isRegularFile)::iterator) {
                String rel=mirror.toPath().relativize(f).toString().replace('\\','/');
                if(!(rel.contains(".css")||rel.startsWith("fonts.googleapis.com/")))continue;
                String url="https://"+rel;
                int q=url.indexOf(".__q_");if(q>=0)url=url.substring(0,q);
                scan(new String(Files.readAllBytes(f),StandardCharsets.UTF_8),"CSS dependency",url);
            }
        }
        Map<String,Object> plan=new LinkedHashMap<String,Object>();
        plan.put("createdAt",java.time.Instant.now().toString()); plan.put("requests",new ArrayList<Object>(requests.values()));
        plan.put("scope","Assets referenced by cached JSON, extracted client UI and cached/downloaded CSS, plus the client map grid. Not a server-wide inventory.");
        atomic(new File(data,"preservation/asset-plan.json"),Json.write(plan,2).getBytes(StandardCharsets.UTF_8));
        System.out.println("Asset plan: "+requests.size()+" URLs; data/preservation/asset-plan.json");
        System.out.println("Captured reserve IDs: "+Harvest.captured(data).keySet());
    }

    private void scanCatalogues()throws IOException {
        File root=new File(data,"capture/catalogues");
        if(!root.isDirectory())return;
        try(java.util.stream.Stream<Path> walk=Files.walk(root.toPath())) {
            for(Path path:(Iterable<Path>)walk.filter(p->p.getFileName().toString().equals("manifest.json"))::iterator) {
                Object parsed=Json.parse(new String(Files.readAllBytes(path),StandardCharsets.UTF_8));
                for(Object value:(List<?>)parsed) {
                    Map<String,Object> entry=Mods.object(value);
                    if(!Long.valueOf(200).equals(entry.get("status")))continue;
                    String hash=String.valueOf(entry.get("sha256"));
                    if(!hash.matches("[a-f0-9]{64}")||!(hash+".body").equals(entry.get("file")))throw new IOException("Invalid catalogue body reference");
                    byte[] bytes=Files.readAllBytes(path.getParent().resolve(hash+".body"));
                    if(!sha256(bytes).equals(hash))throw new IOException("Catalogue checksum mismatch");
                    String text=new String(bytes,StandardCharsets.UTF_8);
                    String origin="catalogue:"+entry.get("path");
                    scan(text,origin,null);
                    try{collect(Json.parse(text),origin);}catch(IllegalArgumentException notJson){/* HTML or JSONP */}
                    String url="https://"+entry.get("host")+entry.get("path");
                    if(allowedHost(String.valueOf(entry.get("host")))) {
                        add(url,origin);
                        File target=Mirror.destinationFor(new File(data,"static"),url);
                        if(target!=null&&!target.exists())atomic(target,bytes);
                    }
                }
            }
        }
    }

    private void collect(Object value,String source) {
        if(value instanceof Map) for(Map.Entry<?,?> e:((Map<?,?>)value).entrySet()) {
            if(e.getValue() instanceof String) {
                String v=(String)e.getValue(),key=String.valueOf(e.getKey());
                // JSON URL fields can contain spaces (official challenge artwork).
                // A text regex stops at those spaces, so preserve the full field value.
                if((v.startsWith("https://")||v.startsWith("http://"))&&v.matches("(?i)https?://[^\\r\\n]+\\.(png|jpg|jpeg|gif|svg|woff2?|ttf|otf|css|js|json|blz|scn|webm)(\\?[^\\r\\n]*)?"))add(v,source);
                if(key.equals("image")&&v.matches("[A-Za-z0-9_-]+")) for(int size:Mirror.ITEM_SIZES) add("https://static.thehunter.com/static/img/items/"+size+"/"+v+".png","catalogue image:"+source);
                if(key.equals("icon_url")&&!v.contains(":")&&!v.contains("..")) add("https://static.thehunter.com/static/img/achievements/"+v,"achievement:"+source);
            }
            collect(e.getValue(),source);
        } else if(value instanceof List) for(Object v:(List<?>)value)collect(v,source);
    }

    private void scan(String source,String provenance,String cssUrl) {
        Matcher urls=URLS.matcher(source.replace("&amp;","&"));
        while(urls.find()) {
            String url=urls.group();if(url.startsWith("//"))url="https:"+url;
            // Only actual resources, not social links/API URLs or dynamically concatenated strings.
            if(url.matches("(?i).*(\\.(png|jpg|jpeg|gif|svg|woff2?|ttf|otf|css|js|json|blz|scn|webm)(\\?[^ ]*)?|fonts\\.googleapis\\.com/css\\?.*)$"))add(url,provenance);
        }
        Matcher paths=STATIC.matcher(source);
        while(paths.find())add("https://static.thehunter.com"+paths.group(),provenance);
        if(cssUrl!=null) {
            Matcher refs=Pattern.compile("url\\(\\s*['\"]?([^)'\"\\s]+)").matcher(source);
            while(refs.find())try{add(new URL(new URL(cssUrl),refs.group(1)).toString(),provenance);}catch(MalformedURLException ignore){}
        }
    }

    private void add(String url,String source) {
        try {
            url=url.replace(" ","%20");
            URL u=new URL(url);
            if(!allowedHost(u.getHost())||u.getUserInfo()!=null||u.getPort()!=-1||!(u.getProtocol().equals("http")||u.getProtocol().equals("https")))return;
            if(url.indexOf('{')>=0||url.indexOf('}')>=0||url.indexOf('\\')>=0)return;
            // Asset content is protocol-independent; always fetch it over HTTPS.
            url="https://"+u.getHost().toLowerCase(Locale.ROOT)+u.getFile();
            if(requests.containsKey(url))return;
            File target=Mirror.destinationFor(new File(data,"static"),url); if(target==null)return;
            Map<String,Object> entry=new LinkedHashMap<String,Object>();
            entry.put("url",url);entry.put("path",relative(target));entry.put("source",source);
            if(!requests.containsKey(url))requests.put(url,entry);
        }catch(Exception ignore){}
    }

    static boolean allowedHost(String host) {
        return host.matches("(?i)(static|avatar|map|photo)\\.thehunter(beta)?\\.com")
            || Arrays.asList("fonts.googleapis.com","fonts.gstatic.com","cdnjs.cloudflare.com").contains(host.toLowerCase(Locale.ROOT));
    }

    private void recoverCache() throws Exception {
        File root=new File(data,"preservation/cache-source");
        if(!root.isDirectory())return;
        try(java.util.stream.Stream<Path> walk=Files.walk(root.toPath())) {
            for(Path index:(Iterable<Path>)walk.filter(p->p.getFileName().toString().equals("index"))::iterator)recoverCache(index.getParent().toFile());
        }
    }
    private void recoverCache(File cache) throws Exception {
        File index=new File(cache,"index");
        if(!index.isFile())return;
        byte[] bytes=Files.readAllBytes(index.toPath());
        if(bytes.length<368||integer(bytes,0)!=0xc103cac3)throw new IOException("Unsupported CEF cache index");
        Set<Integer> seen=new HashSet<Integer>();int recovered=0;
        for(int i=368;i+4<=bytes.length;i+=4) {
            int addr=integer(bytes,i);
            while(addr!=0&&seen.add(addr)) {
                try {
                    byte[] entry=address(cache,addr,256);int next=integer(entry,4),len=integer(entry,32);
                    if(len<=0||len>8192)break;
                    byte[] key=integer(entry,36)==0?Arrays.copyOfRange(entry,96,Math.min(entry.length,96+len)):address(cache,integer(entry,36),len);
                    String url=new String(key,0,Math.min(len,key.length),StandardCharsets.UTF_8);
                    add(url,"CEF cache");
                    if(!allowedHost(new URL(url).getHost())){addr=next;continue;}
                    byte[] body=address(cache,integer(entry,60),integer(entry,44));
                    if(body.length>2&&(body[0]&255)==31&&(body[1]&255)==139) {
                        try(InputStream in=new GZIPInputStream(new ByteArrayInputStream(body))) {body=readBounded(in,32*1024*1024);}
                    }
                    File target=Mirror.destinationFor(new File(data,"static"),url);
                    if(target!=null&&body.length>0&&!target.exists()){atomic(target,body);recovered++;}
                    addr=next;
                }catch(Exception e){System.out.println("Skipped unsupported CEF entry: "+e.getClass().getSimpleName());break;}
            }
        }
        System.out.println("Recovered "+recovered+" cached asset bodies.");
    }

    private static byte[] address(File cache,int addr,int size)throws IOException {
        if(size<0||size>32*1024*1024||(addr&0x80000000)==0)throw new IOException("Invalid cache address/size");
        int type=(addr>>>28)&7;File file;long offset;
        if(type==0){file=new File(cache,String.format("f_%06x",addr&0x0fffffff));offset=0;}
        else if(type>=2&&type<=4){int block=type==2?256:type==3?1024:4096;file=new File(cache,"data_"+((addr>>>16)&255));offset=8192L+(addr&65535)*block; if(size>block*(((addr>>>24)&3)+1))throw new IOException("Cache stream exceeds block count");}
        else throw new IOException("Unsupported cache stream");
        try(RandomAccessFile in=new RandomAccessFile(file,"r")){if(offset+size>in.length())throw new EOFException();byte[] out=new byte[size];in.seek(offset);in.readFully(out);return out;}
    }

    static byte[] readBounded(InputStream in,int max)throws IOException{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[16384];int n;while((n=in.read(buf))!=-1){if(out.size()+n>max)throw new IOException("Asset too large");out.write(buf,0,n);}return out.toByteArray();}
    private static int integer(byte[] b,int offset){return ByteBuffer.wrap(b,offset,4).order(ByteOrder.LITTLE_ENDIAN).getInt();}
    private String relative(File f){return data.toPath().toAbsolutePath().normalize().relativize(f.toPath().toAbsolutePath().normalize()).toString().replace('\\','/');}
    static String sha256(byte[] bytes){try{StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes))out.append(String.format("%02x",b&255));return out.toString();}catch(Exception e){throw new IllegalStateException(e);}}
    static void atomic(File file,byte[] bytes)throws IOException{Files.createDirectories(file.toPath().toAbsolutePath().getParent());Path tmp=Files.createTempFile(file.toPath().toAbsolutePath().getParent(),"preserve-",".tmp");try{Files.write(tmp,bytes);try{Files.move(tmp,file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(tmp,file.toPath(),StandardCopyOption.REPLACE_EXISTING);}}finally{Files.deleteIfExists(tmp);}}
    @SuppressWarnings("unchecked")private static Map<String,Object> read(File f){try{Object value=Json.parse(new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8));return value instanceof Map?(Map<String,Object>)value:null;}catch(Exception e){return null;}}
}
