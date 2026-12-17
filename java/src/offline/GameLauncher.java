package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Starting theHunter.exe straight into the offline emulator, and noticing
 * when it does not stay up.
 *
 * Shared by the player window and the advanced window so there is one
 * verified launch path. The quoting is not decoration: every argument must
 * stay quoted or the game exits silently.
 */
final class GameLauncher {

    /** What the launch watcher reports back. */
    interface Watcher {
        /** The game exited early; message explains, netlogTail may be null. */
        void earlyExit(String message, String netlogTail);
        /** The game is up and has stayed up. */
        void running();
        /** The game was running and has now closed normally. */
        void closed();
    }

    private GameLauncher() { }

    static String connectArgument(boolean local) {
        // The client reads its environment out of this host name: anything
        // containing "thehunter" is the live environment, anything else is the
        // client's own local one (PROTOCOL.md section 2).
        String domain = local ? Setup.LOCAL_DOMAIN : "thehunter.com";
        return "/connect:hunt://gameserver." + domain + "/" + EmuServer.SESSION_ID
                + "/lang/en_US/access_token/" + EmuServer.ACCESS_TOK
                + "/refresh_token/" + EmuServer.REFRESH_TOK + "/";
    }

    /** @return the time the launch was issued, for the watcher */
    static long launch(File exe, boolean local) throws IOException {
        return launch(exe, local, java.util.Collections.<String>emptyList());
    }

    /**
     * @param extra the game's own switches (GfxOptions.switches), e.g.
     *              "/texturequality=2"; only [/A-Za-z0-9_=.] is passed through
     */
    static long launch(File exe, boolean local, java.util.List<String> extra) throws IOException {
        long at = System.currentTimeMillis();
        java.util.List<String> cmd = new java.util.ArrayList<String>(java.util.Arrays.asList(
                "cmd", "/c", "start", "", "\"" + exe.getAbsolutePath() + "\"",
                "\"" + connectArgument(local) + "\"", "\"/param:41\"", "\"/steam\""));
        for (String s : extra) if (safeSwitch(s)) cmd.add("\"" + s + "\"");
        new ProcessBuilder(cmd).directory(exe.getParentFile()).start();
        return at;
    }

    /** cmd.exe re-parses the launch line, so nothing but a plain switch may reach it. */
    static boolean safeSwitch(String s) {
        return s != null && s.matches("/[A-Za-z_]+(=[0-9]+)?");
    }

    static boolean gameRunning() {
        String out = Setup.exec(4000, "tasklist", "/FI", "IMAGENAME eq theHunter.exe", "/NH");
        return out != null && out.toLowerCase().contains("thehunter.exe");
    }

    /**
     * "It opens and closes again" is the most common failure, and the game
     * says why in its own netlog. Watch for a start that does not stick and
     * hand back the end of that netlog. Once the game has been up for a
     * while, keep watching so the caller learns when the player quits.
     */
    static void watch(File exe, long launchedAt, Watcher w) {
        Thread t = new Thread(() -> {
            boolean everSeen = false;
            boolean announced = false;
            long started = System.currentTimeMillis();
            while (true) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                boolean alive = gameRunning();
                long secs = (System.currentTimeMillis() - started) / 1000;
                if (alive) {
                    everSeen = true;
                    if (!announced && secs >= 20) { announced = true; w.running(); }
                    continue;
                }
                if (!everSeen) {
                    if (secs < 30) continue;
                    File nl = newestNetlog(exe.getParentFile(), launchedAt);
                    w.earlyExit("theHunter did not start.", nl == null ? null : tail(nl, 12));
                    return;
                }
                File nl = newestNetlog(exe.getParentFile(), launchedAt);
                // Alt+F4 and quitting from the menu both log WM_CLOSE, so a
                // netlog that has one is a deliberate exit.
                boolean deliberate = nl != null && tail(nl, 6).contains("WM_CLOSE");
                if (deliberate) {
                    w.closed();
                } else {
                    w.earlyExit("theHunter closed unexpectedly after " + secs + " seconds.",
                            nl == null ? null : tail(nl, 12));
                }
                return;
            }
        }, "launch-watch");
        t.setDaemon(true);
        t.start();
    }

    static File newestNetlog(File gameDir, long notBefore) {
        File[] logs = gameDir == null ? null
                : gameDir.listFiles((d, n) -> n.toLowerCase().endsWith(".netlog"));
        File best = null;
        if (logs != null) {
            for (File f : logs) {
                if (f.lastModified() + 5000 < notBefore) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
        }
        return best;
    }

    static String tail(File f, int lines) {
        try {
            List<String> all = Files.readAllLines(f.toPath(), StandardCharsets.ISO_8859_1);
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, all.size() - lines); i < all.size(); i++) {
                sb.append(all.get(i)).append('\n');
            }
            return sb.length() == 0 ? "(the netlog is empty)" : sb.toString();
        } catch (IOException e) {
            return "(could not read " + f.getName() + ": " + e.getMessage() + ")";
        }
    }

    /** Steam must be running: the game checks ownership through it. */
    static boolean startSteam() {
        File root = Setup.steamRoot();
        File exe = root == null ? null : new File(root, "steam.exe");
        try {
            if (exe != null && exe.isFile()) {
                new ProcessBuilder(exe.getAbsolutePath()).start();
            } else {
                new ProcessBuilder("cmd", "/c", "start", "", "steam://open/main").start();
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
