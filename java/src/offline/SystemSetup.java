package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The machine changes offline play needs, as one step with one Windows
 * permission prompt.
 *
 * The tool re-launches itself elevated, hidden, with --system-setup MODE.
 * That child process writes the hosts file, adds or removes the local CA in
 * the machine's trusted root store, flushes DNS, writes a short result file
 * and exits. Doing the CA from the elevated side matters: adding a root to
 * the per-user store makes Windows show its own "Security Warning" dialog,
 * and a second, scarier prompt is exactly where a non-technical player stops.
 * The machine store is trusted by the same chain engine the game uses.
 *
 * Earlier installs put the CA in the per-user store; both stores count as
 * installed, and undo offers to clean up the old copy.
 */
final class SystemSetup {

    /** Exit codes of the elevated child. 1223 is Windows' "cancelled by the user". */
    static final int OK = 0, HOSTS_FAILED = 11, CA_FAILED = 12, USAGE = 13, CANCELLED = 1223;

    private SystemSetup() { }

    /** What one setup run achieved, in words a player can read. */
    static final class Result {
        final int code;
        final String message;
        Result(int code, String message) { this.code = code; this.message = message; }
        boolean ok() { return code == OK; }
        boolean cancelled() { return code == CANCELLED; }
    }

    // ------------------------------------------------- the normal process

    /**
     * Bring the machine into this mode: OFFLINE (normal), LOCAL, LIVE
     * (recording) or OFF (undo). Creates certificates first when they are
     * missing - that needs no admin. Blocks until the elevated step ends.
     */
    static Result apply(File base, HostsFile.Mode mode) {
        File certs = new File(base, "certs");
        if (mode != HostsFile.Mode.OFF && !CertGen.present(certs)) {
            try {
                CertGen.generate(certs);
            } catch (IOException e) {
                return new Result(CA_FAILED, "Could not create this PC's security certificate: " + e.getMessage());
            }
        }
        File result = null;
        try {
            result = File.createTempFile("thehunter-setup-", ".txt");
            List<String> args = new ArrayList<String>();
            args.add("--system-setup");
            args.add(mode.name().toLowerCase(Locale.ROOT));
            args.add("--result");
            args.add(result.getAbsolutePath());
            int code = runElevated(base, args);
            String text = result.isFile()
                    ? new String(Files.readAllBytes(result.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (code == CANCELLED) {
                return new Result(CANCELLED, "Nothing was changed - Windows' permission prompt was"
                        + " closed or answered No.");
            }
            if (text.isEmpty()) text = "The setup step ended with code " + code + " and gave no details.";
            return new Result(code, text);
        } catch (IOException | InterruptedException e) {
            return new Result(USAGE, "Could not ask Windows for permission: " + e.getMessage());
        } finally {
            if (result != null) result.delete();
        }
    }

    /**
     * Start this same program elevated with these arguments and wait for it.
     * Works both from the packaged .exe and from java\run.cmd.
     */
    static int runElevated(File base, List<String> appArgs) throws IOException, InterruptedException {
        String exe;
        List<String> all = new ArrayList<String>();
        String appPath = System.getProperty("jpackage.app-path");
        if (appPath != null && new File(appPath).isFile()) {
            exe = appPath;
        } else {
            File bin = new File(System.getProperty("java.home"), "bin");
            File javaw = new File(bin, "javaw.exe");
            exe = (javaw.isFile() ? javaw : new File(bin, "java.exe")).getAbsolutePath();
            StringBuilder cp = new StringBuilder();
            for (String entry : System.getProperty("java.class.path", ".").split(File.pathSeparator)) {
                if (entry.isEmpty()) continue;
                File f = new File(entry);
                if (!f.isAbsolute()) f = new File(System.getProperty("user.dir"), entry);
                if (cp.length() > 0) cp.append(File.pathSeparatorChar);
                cp.append(f.getAbsolutePath());
            }
            all.add("-cp");
            all.add(cp.toString());
            all.add("-Doffline.home=" + base.getAbsolutePath());
            all.add("offline.App");
        }
        all.addAll(appArgs);
        StringBuilder argLine = new StringBuilder();
        for (String a : all) {
            if (argLine.length() > 0) argLine.append(' ');
            argLine.append(windowsQuote(a));
        }
        String ps = "$ErrorActionPreference='Stop'; try { $p = Start-Process -FilePath " + psQuote(exe)
                + " -ArgumentList " + psQuote(argLine.toString())
                + " -WorkingDirectory " + psQuote(base.getAbsolutePath())
                + " -Verb RunAs -WindowStyle Hidden -Wait -PassThru; exit $p.ExitCode }"
                + " catch { exit " + CANCELLED + " }";
        Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ps)
                .redirectErrorStream(true).start();
        p.getOutputStream().close();
        drain(p.getInputStream());
        return p.waitFor();
    }

    /** One argument for a Windows command line (CommandLineToArgvW rules). */
    static String windowsQuote(String a) {
        if (!a.isEmpty() && a.indexOf(' ') < 0 && a.indexOf('\t') < 0 && a.indexOf('"') < 0) return a;
        StringBuilder sb = new StringBuilder("\"");
        int slashes = 0;
        for (char c : a.toCharArray()) {
            if (c == '\\') { slashes++; continue; }
            if (c == '"') {
                for (int i = 0; i < slashes * 2 + 1; i++) sb.append('\\');
            } else {
                for (int i = 0; i < slashes; i++) sb.append('\\');
            }
            slashes = 0;
            sb.append(c);
        }
        for (int i = 0; i < slashes * 2; i++) sb.append('\\');
        return sb.append('"').toString();
    }

    /** A PowerShell single-quoted literal. */
    static String psQuote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    private static void drain(InputStream in) throws IOException {
        byte[] buf = new byte[4096];
        while (in.read(buf) != -1) { /* discard; the result file carries the outcome */ }
    }

    // --------------------------------------------------- the elevated child

    /** Entry point for --system-setup MODE --result FILE, running as administrator. */
    static int runChild(File base, String[] args) {
        String mode = args.length > 1 ? args[1] : "";
        File result = null;
        for (int i = 2; i + 1 < args.length; i++) {
            if (args[i].equals("--result")) result = new File(args[i + 1]);
        }
        HostsFile.Mode target;
        try {
            target = HostsFile.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
            if (target == HostsFile.Mode.PARTIAL) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            report(result, "Unknown setup mode: " + mode);
            return USAGE;
        }

        StringBuilder msg = new StringBuilder();
        int code = OK;
        try {
            msg.append(HostsFile.write(Setup.hostsFile(), target)).append('\n');
        } catch (IOException e) {
            report(result, "Could not change the hosts file: " + e.getMessage());
            return HOSTS_FAILED;
        }

        File ca = new File(base, "certs/ca.crt");
        if (target == HostsFile.Mode.OFF) {
            Setup.exec(15000, "certutil", "-delstore", "Root", Setup.CA_NAME);
            if (inStore(ca, false)) {
                code = CA_FAILED;
                msg.append("The offline certificate could not be removed from this PC.\n");
            } else {
                msg.append("Offline certificate removed.\n");
            }
        } else {
            if (!ca.isFile()) {
                report(result, msg + "The certificate file is missing: " + ca);
                return CA_FAILED;
            }
            if (!inStore(ca, false)) {
                String out = Setup.exec(15000, "certutil", "-f", "-addstore", "Root", ca.getAbsolutePath());
                if (!inStore(ca, false)) {
                    code = CA_FAILED;
                    msg.append("Windows did not accept the offline certificate. ")
                       .append(out == null ? "" : out.trim()).append('\n');
                }
            }
            if (code == OK) msg.append("Offline certificate trusted on this PC.\n");
        }
        Setup.exec(10000, "ipconfig", "/flushdns");
        report(result, msg.toString().trim());
        return code;
    }

    private static void report(File result, String text) {
        if (result == null) return;
        try {
            Files.write(result.toPath(), text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignore) { /* the exit code still says what happened */ }
    }

    // ------------------------------------------------------- trust checks

    /** Is this exact CA (by fingerprint) in the user's or the machine's root store? */
    static boolean caTrusted(File caCrt) {
        return inStore(caCrt, false) || inStore(caCrt, true);
    }

    static boolean inStore(File caCrt, boolean user) {
        String out = user ? Setup.exec(6000, "certutil", "-user", "-store", "Root")
                          : Setup.exec(6000, "certutil", "-store", "Root");
        if (out == null) return false;
        String want = Setup.sha1Of(caCrt);
        if (want == null) return out.contains(Setup.CA_NAME);
        return out.replace(" ", "").toLowerCase(Locale.ROOT).contains(want);
    }

    /** Any theHunter Offline CA - current or stale - in the per-user store. */
    static boolean anyInUserStore() {
        String out = Setup.exec(6000, "certutil", "-user", "-store", "Root");
        return out != null && out.contains(Setup.CA_NAME);
    }

    /** Remove the old per-user copy. Windows asks the player to confirm each one. */
    static boolean removeFromUserStore() {
        Setup.exec(60000, "certutil", "-user", "-delstore", "Root", Setup.CA_NAME);
        return !anyInUserStore();
    }
}
