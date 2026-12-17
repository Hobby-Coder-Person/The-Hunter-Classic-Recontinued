package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Preserve documented catalogue reads. Never launches a hunt or activates/buys anything. */
public final class LiveCatalog {
    private final File data, run;
    private final LiveProxy proxy;
    private final List<Object> manifest = new ArrayList<Object>();
    private LiveCatalog(File base)throws IOException {
        data=new File(base,"data");
        run=new File(data,"capture/catalogues/"+java.time.Instant.now().toString().replace(':','-')+"-"+UUID.randomUUID());
        Files.createDirectories(run.toPath());
        proxy=new LiveProxy(data);
    }
    public static void main(String[] args)throws Exception {
        if(args.length!=1||!(args[0].equals("--account-catalogues")||args[0].equals("--public-pages")||args[0].equals("--application-locales")||args[0].equals("--competitions")))
            throw new IllegalArgumentException("Usage: offline.LiveCatalog --account-catalogues | --public-pages | --application-locales | --competitions");
        LiveCatalog capture=new LiveCatalog(new File(System.getProperty("user.dir")));
        if(args[0].equals("--account-catalogues"))capture.accountCatalogues();
        else if(args[0].equals("--application-locales"))capture.applicationLocales();
        else if(args[0].equals("--competitions"))capture.competitions();
        else capture.publicPages();
    }
    private void competitions()throws IOException {
        save("api.thehunter.com","/v1/Page_content/list_competitions","POST","lang=en_US");
        save("api.thehunter.com","/v1/Page_content/list_community_league_competitions","POST","lang=en_US");
        // The first page is a sample of historical responses, not a claim to archive all history.
        save("api.thehunter.com","/v1/Page_content/list_previous_competitions","POST","offset=0&limit=10&lang=en_US");
    }
    private void applicationLocales()throws Exception {
        LiveProxy.Response home=save("www.thehunter.com","/en/","GET","");
        if(home.status!=200)throw new IOException("Official public home page unavailable");
        String html=new String(home.body,StandardCharsets.UTF_8);
        Matcher key=Pattern.compile("oauth_consumer_key\\s*:\\s*\"([a-zA-Z0-9_-]{40})\"").matcher(html);
        if(!key.find())throw new IOException("Public website consumer key not found in home page");
        File game=Setup.findGameExe(data.getParentFile()).getParentFile();
        Map<String,Object> localization=Mods.object(Json.parse(new String(Files.readAllBytes(new File(game,"json_localization.json").toPath()),StandardCharsets.UTF_8)));
        for(Object language:(List<?>)localization.get("languages")) {
            String locale=String.valueOf(Mods.object(language).get("name"));
            if(!locale.matches("[a-z]{2}_[A-Z]{2}"))throw new IOException("Invalid catalogue locale");
            LiveProxy.Response response=save("api.thehunter.com","/v1/Application/application","POST","oauth_consumer_key="+key.group(1)+"&lang="+locale);
            if(response.status!=200)throw new IOException("Catalogue HTTP failure; stop locale batch");
            Map<String,Object> document=Mods.object(Json.parse(new String(response.body,StandardCharsets.UTF_8)));
            if(!document.containsKey("items")||!document.containsKey("missions"))throw new IOException("Incomplete catalogue; stop locale batch");
            System.out.println("Requested locale "+locale+"; returned locale "+document.get("locale")+".");
        }
    }
    private void accountCatalogues()throws Exception {
        LiveLaunch.Token token=LiveLaunch.latestToken(new File(data,"capture"),System.currentTimeMillis()/1000);
        LiveLaunch.requireCapturedAccount(data,token.user);
        // These POSTs are read operations in the shipped website's apiFetchData.
        // No caller-supplied endpoint or mutation parameters are accepted.
        save("api.thehunter.com","/v1/Mission/missions","POST","oauth_access_token="+token.access);
        save("api.thehunter.com","/v1/Daily_Mission/get_daily_missions_calendar","POST","oauth_access_token="+token.access);
        save("api.thehunter.com","/v1/Store/products2","POST","currency=USD&lang=en_US");
        save("api.thehunter.com","/v1/Challenge/get_challenges","POST","lang=en_US");
    }
    private void publicPages()throws Exception {
        // Locale routes listed in the archived official home page, not guessed asset names.
        for(String locale:Arrays.asList("en","ru","cz","no","tr","fr","dk","it","hu","si","de","pt","se","es","ro","pl","br","fi","nl")) {
            LiveProxy.Response page=save("www.thehunter.com","/"+locale+"/","GET","");
            if(page.status!=200)continue;
            String html=new String(page.body,StandardCharsets.UTF_8);
            Matcher hash=Pattern.compile("getTranslation\\s*:\\s*\\{\\s*hash\\s*:\\s*\"([a-f0-9]{32})\"").matcher(html);
            if(hash.find())save("static.thehunter.com","/static/built/js/locale/"+hash.group(1)+".js","GET","");
            else System.out.println("No translation hash in locale page "+locale+"; inspect archived page.");
        }
    }
    private LiveProxy.Response save(String host,String path,String method,String form)throws IOException {
        Map<String,List<String>> headers=new LinkedHashMap<String,List<String>>();
        if(method.equals("POST"))headers.put("Content-Type",Collections.singletonList("application/x-www-form-urlencoded"));
        byte[] request=form.getBytes(StandardCharsets.UTF_8);
        LiveProxy.Response response=proxy.forward(host,path,method,true,headers,request);
        String hash=Preservation.sha256(response.body);
        File body=new File(run,hash+".body");
        if(!body.exists())Preservation.atomic(body,response.body);
        CaptureJournal.append(new File(run,"requests.ndjson"),method,host,path,null,request,response.status,"application/octet-stream",response.body,"live");
        Map<String,Object> entry=new LinkedHashMap<String,Object>();
        entry.put("host",host);entry.put("path",path);entry.put("method",method);entry.put("status",response.status);
        entry.put("sha256",hash);entry.put("bytes",response.body.length);entry.put("file",body.getName());
        entry.put("headers",response.headers);entry.put("capturedAt",java.time.Instant.now().toString());
        manifest.add(entry);
        Preservation.atomic(new File(run,"manifest.json"),Json.write(manifest,2).getBytes(StandardCharsets.UTF_8));
        System.out.println(host+path+": HTTP "+response.status+", "+response.body.length+" bytes archived.");
        return response;
    }
}
