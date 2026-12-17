package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mirroring the artwork and text that only ever lived on the CDN.
 *
 * None of this ships with the game. Item icons, achievement icons, avatars and
 * - worst of all - the localization archive holding every language the game
 * speaks are fetched from static.thehunter*.com at runtime, and the client's
 * own cache keeps almost none of it. On 12 November 2026 it is simply gone.
 *
 * The snapshot enumerates most of what is needed, so the list is finite and
 * this is a job that can actually be finished. Files land in
 * data\static\&lt;host&gt;\&lt;path&gt;, which is exactly where EmuServer looks for them,
 * so a mirrored install serves its own artwork forever.
 *
 * Run it with the hosts redirect OFF - otherwise every request comes straight
 * back to our own emulator and mirrors a 404.
 */
public final class Mirror {

    /** Where the client says the localization archive lives. */
    static final String LOCALIZATION_FALLBACK =
            "https://static.thehunter.com/localization/client.blz";

    /** Item icons are served per pixel size; these are the ones worth having. */
    static final int[] ITEM_SIZES = { 256, 128, 64 };

    private Mirror() { }

    public interface Progress {
        void onStep(String line);
        boolean cancelled();
    }

    // ----------------------------------------------------------- the URL set

    /**
     * Everything worth mirroring, derived from the snapshot plus the handful of
     * fixed URLs the client has baked in.
     */
    public static List<String> urls(File snapshot, File gameDir) {
        Set<String> out = new LinkedHashSet<String>();
        String staticHost = "https://static.thehunter.com";

        Map<String, Object> d = readJson(snapshot);
        if (d != null) {
            String host = staticHostOf(d);
            if (host != null) staticHost = host;

            // item artwork: inventory.infos[].image -> /static/img/items/<size>/<image>.png
            for (Object o : listAt(d, "inventory", "infos")) {
                String image = strField(o, "image");
                if (image == null || image.isEmpty()) continue;
                for (int size : ITEM_SIZES) {
                    out.add(staticHost + "/static/img/items/" + size + "/" + image + ".png");
                }
            }
            // achievements[].icon_url -> /static/img/achievements/<icon_url>
            for (Object o : listAt(d, "achievements")) {
                String icon = strField(o, "icon_url");
                if (icon == null || icon.isEmpty()) continue;
                out.add(staticHost + "/static/img/achievements/" + icon);
            }
            // the player's own avatar
            Object acc = d.get("account");
            String avatar = strField(acc, "avatar_url");
            if (avatar != null && avatar.startsWith("http")) out.add(avatar);
        }

        // the localization archive - every language the game speaks, in one file
        Map<String, Object> loc = readJson(new File(gameDir, "json_localization.json"));
        String locUrl = loc == null ? null : strField(loc, "url");
        out.add(locUrl != null && locUrl.startsWith("http") ? locUrl : LOCALIZATION_FALLBACK);

        // fonts the in-game UI asks for by name
        for (String f : new String[] { "roboto-normal-400.woff", "HunterSymbols.otf",
                                       "HunterSymbols.ttf" }) {
            out.add(staticHost + "/static/font/" + f);
        }
        return new ArrayList<String>(out);
    }

    /** The static host this snapshot's config points at (live or beta). */
    private static String staticHostOf(Map<String, Object> d) {
        Object config = d.get("config");
        if (!(config instanceof Map)) return null;
        Object domains = ((Map<?, ?>) config).get("domains");
        if (!(domains instanceof Map)) return null;
        Object subs = ((Map<?, ?>) domains).get("subdomains");
        String s = strField(subs, "static");
        if (s == null) return null;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    // -------------------------------------------------------------- fetching

    /**
     * Download every URL that is not already mirrored.
     *
     * @return how many files were saved
     */
    public static int run(List<String> urls, File dataDir, Progress progress) {
        File root = new File(dataDir, "static");
        int saved = 0, skipped = 0, failed = 0;
        for (int i = 0; i < urls.size(); i++) {
            if (progress.cancelled()) break;
            String url = urls.get(i);
            File dest = destinationFor(root, url);
            if (dest == null) { failed++; continue; }
            if (dest.isFile() && dest.length() > 0) { skipped++; continue; }
            try {
                byte[] body = fetch(url);
                if (body == null) { failed++; continue; }
                File parent = dest.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    failed++;
                    continue;
                }
                Files.write(dest.toPath(), body);
                saved++;
            } catch (IOException e) {
                failed++;
            }
            if ((i + 1) % 25 == 0 || i + 1 == urls.size()) {
                progress.onStep(String.format("  %d/%d  saved %d, already had %d, missing %d",
                        i + 1, urls.size(), saved, skipped, failed));
            }
        }
        progress.onStep("mirror finished: " + saved + " new files in data\\static\\"
                + " (" + skipped + " already there, " + failed + " unavailable)");
        return saved;
    }

    /** data\static\&lt;host&gt;\&lt;path&gt; - the layout EmuServer serves from. */
    static File destinationFor(File root, String url) {
        try {
            URL u = new URL(url);
            if (!(u.getProtocol().equals("https") || u.getProtocol().equals("http")) || u.getUserInfo()!=null) return null;
            String decoded = java.net.URLDecoder.decode(u.getPath().replace("+", "%2B"), "UTF-8");
            for (String segment : decoded.replace('\\','/').split("/")) {
                if(segment.equals("..") || segment.indexOf(':')>=0 || segment.matches(".*[<>\"|?*].*")) return null;
            }
            String path = EmuServer.safeRel(decoded);
            if (path.isEmpty()) return null;
            if (u.getQuery()!=null) path += ".__q_" + Preservation.sha256(u.getQuery().getBytes(StandardCharsets.UTF_8));
            File result = new File(new File(root, u.getHost().toLowerCase(java.util.Locale.ROOT)), path);
            return result.getCanonicalPath().startsWith(root.getCanonicalPath()+File.separator) ? result : null;
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    private static byte[] fetch(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "theHunter-offline-preservation/1.0");
        try {
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int r;
                while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
                return bos.size() == 0 ? null : bos.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ util

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            Object root = Json.parse(new String(Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8));
            return (root instanceof Map) ? (Map<String, Object>) root : null;
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    private static List<?> listAt(Map<String, Object> d, String... path) {
        Object node = d;
        for (String p : path) {
            if (!(node instanceof Map)) return new ArrayList<Object>();
            node = ((Map<?, ?>) node).get(p);
        }
        return (node instanceof List) ? (List<?>) node : new ArrayList<Object>();
    }

    private static String strField(Object o, String key) {
        if (!(o instanceof Map)) return null;
        Object v = ((Map<?, ?>) o).get(key);
        return v == null ? null : String.valueOf(v);
    }
}
