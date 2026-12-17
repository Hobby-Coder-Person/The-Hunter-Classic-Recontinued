package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Graphics and world options, passed to theHunter.exe as its own launch
 * switches - so nothing in the game's files is edited, and turning a choice
 * off simply stops passing it.
 *
 * The switches are the client's documented ones (its /h help table at
 * 0x00E578BC in game_version 2026081804):
 *
 *   /fullscreen /windowed /width=n /height=n /refreshrate=n /msaa=n /vsync=n
 *   /scenecomplexity=n /texturequality=n /shadowquality=n   (0 low, 1 medium, 2 high)
 *   /anisotropic=n                                          (0 off, 1 x1 ... 5 x16)
 *
 * plus one the help omits: /animal_spawn_dist=n. Its parser (0x00402155)
 * accepts 1 or 2 and looks the radius up in a float table at 0x00E56F30 -
 * {200, 250, 300, 20} - so 1 means 250 m and 2 means 300 m; without the
 * switch the first entry, 200 m, applies.
 *
 * Current values come from the newest netlog, where the game logs what it
 * actually started with:
 *   fullscreen:false. w:1920 h1080, msaa:0, aniso:1, vsync:true, shadow:2, scene:2, texture2,
 */
final class GfxOptions {

    static final String[] QUALITY = { "Low", "Medium", "High" };
    static final String[] ANISO = { "Off", "x1", "x2", "x4", "x8", "x16" };
    static final int[] MSAA = { 0, 2, 4, 8 };
    static final String[] SPAWN = { "Normal (200 m)", "Wide (250 m)", "Widest (300 m)" };

    /** What the game last started with, or null fields when unknown. */
    static final class Current {
        Boolean fullscreen, vsync;
        Integer width, height, msaa, aniso, shadow, scene, texture;
    }

    private GfxOptions() { }

    private static final Pattern LOGGED = Pattern.compile(
            "fullscreen:(true|false)\\. w:(\\d+) h(\\d+), msaa:(\\d+), aniso:(\\d+), vsync:(true|false),"
                    + " shadow:(\\d+), scene:(\\d+), texture(\\d+)");

    /** Parse the newest netlog's settings line. */
    static Current current(File gameDir) {
        Current c = new Current();
        File[] logs = gameDir == null ? null : gameDir.listFiles((d, n) -> n.toLowerCase().endsWith(".netlog"));
        if (logs == null) return c;
        java.util.Arrays.sort(logs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File log : logs) {
            try {
                Matcher m = LOGGED.matcher(new String(Files.readAllBytes(log.toPath()), StandardCharsets.ISO_8859_1));
                if (!m.find()) continue;
                c.fullscreen = Boolean.valueOf(m.group(1));
                c.width = Integer.valueOf(m.group(2));
                c.height = Integer.valueOf(m.group(3));
                c.msaa = Integer.valueOf(m.group(4));
                c.aniso = Integer.valueOf(m.group(5));
                c.vsync = Boolean.valueOf(m.group(6));
                c.shadow = Integer.valueOf(m.group(7));
                c.scene = Integer.valueOf(m.group(8));
                c.texture = Integer.valueOf(m.group(9));
                return c;
            } catch (IOException | RuntimeException ignore) { }
        }
        return c;
    }

    /** The launch switches these settings ask for. Empty when the player keeps the game's own. */
    static List<String> switches(Settings s) {
        List<String> out = new ArrayList<String>();
        if (s.bool("gfx.custom", false)) {
            out.add(s.bool("gfx.fullscreen", false) ? "/fullscreen" : "/windowed");
            long w = s.number("gfx.width", 0), h = s.number("gfx.height", 0);
            if (w >= 640 && h >= 480 && w <= 16384 && h <= 16384) {
                out.add("/width=" + w);
                out.add("/height=" + h);
            }
            long hz = s.number("gfx.refresh", 0);
            if (hz >= 30 && hz <= 500) out.add("/refreshrate=" + hz);
            out.add("/vsync=" + (s.bool("gfx.vsync", true) ? 1 : 0));
            long msaa = s.number("gfx.msaa", 0);
            out.add("/msaa=" + (msaa == 2 || msaa == 4 || msaa == 8 ? msaa : 0));
            out.add("/anisotropic=" + clamp(s.number("gfx.aniso", 5), 0, 5));
            out.add("/texturequality=" + clamp(s.number("gfx.texture", 2), 0, 2));
            out.add("/shadowquality=" + clamp(s.number("gfx.shadow", 2), 0, 2));
            out.add("/scenecomplexity=" + clamp(s.number("gfx.scene", 2), 0, 2));
        }
        long spawn = s.number("hunt.spawnDist", 0);
        if (spawn == 1 || spawn == 2) out.add("/animal_spawn_dist=" + spawn);
        return out;
    }

    /** One line for the main window. */
    static String summary(Settings s) {
        if (!s.bool("gfx.custom", false)) return "The game's own settings";
        long t = clamp(s.number("gfx.texture", 2), 0, 2);
        long sh = clamp(s.number("gfx.shadow", 2), 0, 2);
        long sc = clamp(s.number("gfx.scene", 2), 0, 2);
        String q = t == sh && sh == sc ? QUALITY[(int) t] : "Custom";
        long w = s.number("gfx.width", 0), h = s.number("gfx.height", 0);
        return q + " quality, " + (w > 0 ? w + "×" + h + " " : "")
                + (s.bool("gfx.fullscreen", false) ? "fullscreen" : "windowed")
                + ", anisotropic " + ANISO[(int) clamp(s.number("gfx.aniso", 5), 0, 5)]
                + (s.number("gfx.msaa", 0) > 0 ? ", MSAA x" + s.number("gfx.msaa", 0) : "");
    }

    static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
