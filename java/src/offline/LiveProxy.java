package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Explicit live recording transport. Only the game's exact official hosts may be forwarded. */
final class LiveProxy {
    private final File work;
    private final Map<String,String> addresses=new HashMap<String,String>();
    private static final Set<String> HOP=new HashSet<String>(Arrays.asList("host","connection","proxy-connection","keep-alive","transfer-encoding","content-length","upgrade","te","trailer","proxy-authorization","proxy-authenticate"));
    static final class Response {
        final int status; final byte[] body; final Map<String,List<String>> headers;
        Response(int status,byte[] body,Map<String,List<String>> headers){this.status=status;this.body=body;this.headers=headers;}
    }
    LiveProxy(File data){work=new File(data,"capture/live-work");}
    static boolean allowed(String host) {
        return host != null && host.matches("(?i)(gameserver|api|apiv2|www|static|avatar|map)\\.thehunter(beta)?\\.com");
    }

    Response forward(String host,String uri,String method,boolean tls,Map<String,List<String>> headers,byte[] body)throws IOException {
        if(!allowed(host)||!uri.startsWith("/")||uri.indexOf('\r')>=0||uri.indexOf('\n')>=0||!method.matches("[A-Z]+"))throw new IOException("Live forwarding target rejected");
        String ip=resolve(host);
        Files.createDirectories(work.toPath());Path dir=Files.createTempDirectory(work.toPath(),"request-");
        try {
            Path request=dir.resolve("body.bin"),inputHeaders=dir.resolve("request.headers"),response=dir.resolve("response.bin"),outputHeaders=dir.resolve("response.headers"),meta=dir.resolve("status.txt"),errors=dir.resolve("errors.txt");
            Files.write(request,body);
            List<String> lines=new ArrayList<String>();
            for(Map.Entry<String,List<String>> e:headers.entrySet()) {
                if(HOP.contains(e.getKey().toLowerCase(Locale.ROOT))||e.getKey().equalsIgnoreCase("Accept-Encoding"))continue;
                if(!e.getKey().matches("[A-Za-z0-9-]+"))continue;
                for(String v:e.getValue()) {if(v.indexOf('\r')>=0||v.indexOf('\n')>=0)throw new IOException("Invalid header");lines.add(e.getKey()+": "+v);}
            }
            lines.add("Accept-Encoding: identity");
            Files.write(inputHeaders,lines,StandardCharsets.UTF_8);
            int port=tls?443:80;
            List<String> cmd=new ArrayList<String>(Arrays.asList("curl.exe","--silent","--show-error","--noproxy","*","--proto","=http,https",
                    "--connect-timeout","10","--max-time","45","--max-filesize","67108864","--resolve",host+":"+port+":"+ip,
                    "--request",method,"--header","@"+inputHeaders,"--dump-header",outputHeaders.toString(),"--output",response.toString(),"--write-out","%{http_code}"));
            // Never retry writes: a network error does not prove the upstream failed to commit.
            if(tls)cmd.add("--tlsv1.2");
            if(method.equals("HEAD"))cmd.add("--head");
            if(body.length>0||Arrays.asList("POST","PUT","PATCH").contains(method)){cmd.add("--data-binary");cmd.add("@"+request);}
            cmd.add((tls?"https":"http")+"://"+host+uri);
            Process process=new ProcessBuilder(cmd).redirectOutput(meta.toFile()).redirectError(errors.toFile()).start();
            waitFor(process,50);
            if(process.exitValue()!=0)throw new IOException("Live upstream transport failed (curl "+process.exitValue()+"); request was not retried");
            int status;try{status=Integer.parseInt(new String(Files.readAllBytes(meta),StandardCharsets.US_ASCII).trim());}catch(RuntimeException e){throw new IOException("Invalid upstream status",e);}
            if(status<100||status>599)throw new IOException("Invalid upstream status");
            return new Response(status,Files.exists(response)?Files.readAllBytes(response):new byte[0],responseHeaders(Files.readAllLines(outputHeaders,StandardCharsets.ISO_8859_1)));
        } finally {
            try(java.util.stream.Stream<Path> files=Files.walk(dir)) {
                for(Path path:(Iterable<Path>)files.sorted(Comparator.reverseOrder())::iterator)Files.deleteIfExists(path);
            }
        }
    }

    static Map<String,List<String>> responseHeaders(List<String> lines) {
        Map<String,List<String>> result=new TreeMap<String,List<String>>(String.CASE_INSENSITIVE_ORDER);
        for(String line:lines) {
            if(line.startsWith("HTTP/")){result.clear();continue;}
            int colon=line.indexOf(':');if(colon<=0)continue;
            String name=line.substring(0,colon),value=line.substring(colon+1).trim();
            if(HOP.contains(name.toLowerCase(Locale.ROOT)))continue;
            if(!result.containsKey(name))result.put(name,new ArrayList<String>());
            result.get(name).add(value);
        }
        return result;
    }

    private synchronized String resolve(String host)throws IOException {
        if(addresses.containsKey(host))return addresses.get(host);
        // The hostname has passed the exact allowlist; no request text enters shell code.
        Process p=new ProcessBuilder("powershell.exe","-NoProfile","-NonInteractive","-Command",
                "Resolve-DnsName '"+host+"' -NoHostsFile -DnsOnly -Type A -ErrorAction Stop | Where-Object IPAddress | Select-Object -ExpandProperty IPAddress").redirectErrorStream(true).start();
        waitFor(p,15);
        String text=new String(Preservation.readBounded(p.getInputStream(),65536),StandardCharsets.UTF_8);
        for(String line:text.split("\\s+")) if(publicIpv4(line)){addresses.put(host,line);return line;}
        throw new IOException("Could not resolve public DNS for "+host);
    }
    static boolean publicIpv4(String ip) {
        if(!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))return false;
        String[] parts=ip.split("\\.");int[] n=new int[4];for(int i=0;i<4;i++){n[i]=Integer.parseInt(parts[i]);if(n[i]>255)return false;}
        return n[0]!=0&&n[0]!=10&&n[0]!=127&&n[0]<224&&!(n[0]==169&&n[1]==254)&&!(n[0]==192&&n[1]==168)&&!(n[0]==172&&n[1]>=16&&n[1]<=31);
    }
    private static void waitFor(Process process,int seconds)throws IOException {
        try {if(!process.waitFor(seconds,TimeUnit.SECONDS)){process.destroyForcibly();throw new IOException("Upstream helper timed out");}}
        catch(InterruptedException e){process.destroyForcibly();Thread.currentThread().interrupt();throw new IOException("Interrupted",e);}
    }
}
