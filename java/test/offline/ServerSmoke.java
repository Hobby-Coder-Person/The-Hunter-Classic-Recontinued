package offline;

import java.io.*;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import javax.net.ssl.*;
import com.sun.net.httpserver.HttpServer;

/** Manual smoke test on ephemeral ports, using an existing toolkit certificate. No game process. */
public final class ServerSmoke {
    public static void main(String[] args)throws Exception {
        Path toolkit=Paths.get(args[0]).toAbsolutePath();
        Path tests=toolkit.resolve("java/test-output");Files.createDirectories(tests);
        Path dir=Files.createTempDirectory(tests,"server-");
        EmuServer server=null;
        try {
            Files.createDirectories(dir.resolve("certs"));
            Files.copy(toolkit.resolve("certs/server.p12"),dir.resolve("certs/server.p12"));
            File css=Mirror.destinationFor(dir.resolve("data/static").toFile(),"https://fonts.googleapis.com/css?family=Roboto");
            Preservation.atomic(css,"body{color:red}".getBytes(StandardCharsets.UTF_8));
            System.setProperty("offline.httpPort","0");System.setProperty("offline.httpsPort","0");
            server=new EmuServer(dir.toFile(),dir.resolve("requests.log").toFile());server.start();
            Field http=EmuServer.class.getDeclaredField("http"),https=EmuServer.class.getDeclaredField("https");http.setAccessible(true);https.setAccessible(true);
            HttpServer plain=(HttpServer)http.get(server),secure=(HttpServer)https.get(server);
            check(plain.getAddress().getAddress().isLoopbackAddress()&&secure.getAddress().getAddress().isLoopbackAddress(),"Listener not loopback");
            String first=exchange(new Socket("127.0.0.1",plain.getAddress().getPort()));
            check(first.contains("200 OK")&&first.contains("text/css")&&first.endsWith("body{color:red}"),"HTTP query asset failed");
            KeyStore store=KeyStore.getInstance("PKCS12");try(InputStream in=Files.newInputStream(dir.resolve("certs/server.p12"))){store.load(in,"offline".toCharArray());}
            TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(store);
            SSLContext context=SSLContext.getInstance("TLS");context.init(null,tm.getTrustManagers(),null);
            SSLSocket tls=(SSLSocket)context.getSocketFactory().createSocket("localhost",secure.getAddress().getPort());
            SSLParameters parameters=tls.getSSLParameters();parameters.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(parameters);
            check(exchange(tls).contains("body{color:red}"),"HTTPS query asset failed");
            if (LegacyTls.enabled()) {
                for (String version : Arrays.asList("TLSv1", "TLSv1.1")) {
                    SSLSocket oldBrowser=(SSLSocket)context.getSocketFactory().createSocket("localhost",secure.getAddress().getPort());
                    oldBrowser.setEnabledProtocols(new String[]{version});
                    oldBrowser.setEnabledCipherSuites(new String[]{"TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA"});
                    SSLParameters identity=oldBrowser.getSSLParameters();identity.setEndpointIdentificationAlgorithm("HTTPS");oldBrowser.setSSLParameters(identity);
                    check(exchange(oldBrowser).contains("body{color:red}"),"Legacy browser handshake failed: "+version);
                }
                try { LegacyTls.prepare("0.0.0.0"); throw new AssertionError("Legacy TLS allowed on LAN"); }
                catch (IOException expected) { }
                System.out.println("PASS TLS 1.0/1.1 with certificate verification; non-loopback binding rejected");
            }
            System.out.println("PASS HTTP/HTTPS query asset, trusted localhost certificate, loopback listeners");
            if(args.length>1&&args[1].equals("--live")) {
                LiveProxy proxy=new LiveProxy(dir.resolve("data").toFile());
                LiveProxy.Response reply=proxy.forward("static.thehunter.com","/static/img/items/256/binoculars_black.png","GET",true,Collections.emptyMap(),new byte[0]);
                check(reply.status==200&&reply.body.length>8&&(reply.body[0]&255)==137&&reply.body[1]==80,"Live HTTPS asset probe failed");
                System.out.println("PASS official HTTPS forwarding through public DNS, PNG response preserved");
            }
            try { LiveLaunch.requireRecorder(new URL("http://127.0.0.1:"+plain.getAddress().getPort()+"/_offline/live-status"));throw new AssertionError("Offline service accepted as live recorder"); }
            catch(IOException expected) { }
            server.stop();server=new EmuServer(dir.toFile(),dir.resolve("requests-live.log").toFile());
            server.setLiveRecording(true);server.start();
            HttpServer live=(HttpServer)http.get(server);
            LiveLaunch.requireRecorder(new URL("http://127.0.0.1:"+live.getAddress().getPort()+"/_offline/live-status"));
            System.out.println("PASS launch helper distinguishes live recorder from offline service without upstream calls");
        }finally{
            if(server!=null)server.stop();
            try(java.util.stream.Stream<Path> paths=Files.walk(dir)){for(Path p:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator)Files.deleteIfExists(p);}
        }
    }
    private static String exchange(Socket socket)throws IOException {
        try(Socket s=socket){s.setSoTimeout(10000);s.getOutputStream().write("GET /css?family=Roboto HTTP/1.1\r\nHost: fonts.googleapis.com\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));return new String(Preservation.readBounded(s.getInputStream(),1024*1024),StandardCharsets.UTF_8);}
    }
    private static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
}
