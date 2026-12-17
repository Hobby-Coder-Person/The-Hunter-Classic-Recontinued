package offline;

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.swing.*;

/**
 * A window for capture work, as the offline launcher is a window for play.
 *
 * The thing this exists to make obvious is that the game does not have one
 * network stream. The launcher and the game window both reach the HTTP
 * recorder; the hunt itself does not, because that is RakNet over UDP 32303.
 * Recording it needs pktmon and Administrator, and it has to be started before
 * you join - a two-second handshake you cannot get back if you miss it. Driving
 * that from console scripts means remembering the order under time pressure.
 * Here the state of all of it is on screen at once.
 *
 * Nothing is captured by this window itself. It starts the same scripts and
 * calls the same code as the command line, and reports only what it can
 * actually observe: a check it cannot make says so rather than guessing.
 */
public final class CaptureConsole extends JFrame {
    private static final long serialVersionUID = 1L;
    private static final int TAIL_LINES_KEPT = 400;
    private static final long POLL_MS = 2000;
    private static final int TAIL_CHUNK_MAX = 1 << 20;

    private final File baseDir, dataDir, gameDir;

    private JTextArea statusArea, summaryArea, tailArea;
    private JComboBox<File> netlogBox, journalBox;
    private JCheckBox cbAll, cbRedact, cbFollow;
    private JLabel udpLabel, timelineLabel;
    private JButton udpStart, udpStop, buildButton, openTimeline;

    private File lastTimeline;
    private File tailing;
    private long tailOffset;
    private volatile boolean polling = true;

    public CaptureConsole(File baseDir) {
        super("theHunter Classic - Capture Console");
        this.baseDir = baseDir;
        this.dataDir = new File(baseDir, "data");
        File exe = Setup.findGameExe(baseDir);
        this.gameDir = exe != null && exe.isFile() ? exe.getParentFile() : new File(baseDir, "../game");

        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        add(buildTop(), BorderLayout.NORTH);
        add(buildCentre(), BorderLayout.CENTER);
        pack();
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        setSize(Math.min(Math.max(getWidth(), 980), screen.width - 80),
                Math.min(Math.max(getHeight(), 720), screen.height - 100));
        setLocationByPlatform(true);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { polling = false; }
        });

        rescan();
        startPolling();
    }

    // ------------------------------------------------------------------ layout

    private JComponent buildTop() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 0, 8));
        p.add(statusPanel());
        p.add(Box.createVerticalStrut(6));
        p.add(recordPanel());
        p.add(Box.createVerticalStrut(6));
        p.add(timelinePanel());
        return p;
    }

    private JComponent buildCentre() {
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, summaryPanel(), tailPanel());
        split.setResizeWeight(0.55);
        split.setBorder(BorderFactory.createEmptyBorder(6, 8, 8, 8));
        return split;
    }

    private JPanel titled(String title) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createTitledBorder(title));
        return p;
    }

    /** Push the grid against the left edge instead of centring it. */
    private JPanel leftAligned(JPanel p) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 30; g.gridy = 0; g.weightx = 1; g.fill = GridBagConstraints.HORIZONTAL;
        p.add(Box.createHorizontalGlue(), g);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, p.getPreferredSize().height));
        return p;
    }

    private GridBagConstraints gbc(int x, int y) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = x; g.gridy = y;
        g.anchor = GridBagConstraints.WEST;
        g.insets = new Insets(2, 4, 2, 4);
        return g;
    }

    private JPanel statusPanel() {
        JPanel p = titled("What is being captured right now");
        statusArea = new JTextArea(9, 92);
        statusArea.setEditable(false);
        statusArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        statusArea.setBackground(getBackground());
        statusArea.setText("  checking...");
        GridBagConstraints g = gbc(0, 0);
        g.gridwidth = 3; g.fill = GridBagConstraints.HORIZONTAL; g.weightx = 1;
        p.add(statusArea, g);
        JButton rescan = new JButton("Rescan files");
        rescan.addActionListener(e -> rescan());
        p.add(rescan, gbc(0, 1));
        p.add(new JLabel("the status above refreshes every two seconds on its own"), gbc(1, 1));
        return leftAligned(p);
    }

    private JPanel recordPanel() {
        JPanel p = titled("Recording");

        JButton hostsLive = new JButton("API-only routing (admin)");
        hostsLive.setToolTipText("hosts_live.cmd - sends the API hosts here, leaves artwork and NAT online");
        hostsLive.addActionListener(e -> runElevated("scripts/hosts_live.cmd"));

        JButton recorder = new JButton("Start HTTP recorder");
        recorder.setToolTipText("record_live.cmd - opens its own console; close that window to stop recording");
        recorder.addActionListener(e -> runConsole("scripts/record_live.cmd"));

        udpStart = new JButton("Start UDP capture (admin)");
        udpStart.setToolTipText("pktmon on UDP 32303 and 9090 - start this BEFORE joining a match");
        udpStart.addActionListener(e -> startUdp());

        udpStop = new JButton("Stop UDP capture (admin)");
        udpStop.setToolTipText("Stops pktmon and converts the .etl to .pcapng");
        udpStop.addActionListener(e -> runElevated("scripts/capture_udp.cmd", "stop"));

        udpLabel = new JLabel(" ");

        JButton openCaptures = new JButton("Open capture folder");
        openCaptures.addActionListener(e -> openFolder(new File(dataDir, "capture")));

        p.add(hostsLive, gbc(0, 0));
        p.add(new JLabel("once per session, before the game starts"), gbc(1, 0));
        p.add(recorder, gbc(0, 1));
        p.add(new JLabel("HTTP/HTTPS from both windows: the launcher UI and the engine"), gbc(1, 1));
        p.add(udpStart, gbc(0, 2));
        p.add(new JLabel("the hunt itself - peer to peer, invisible to the HTTP recorder"), gbc(1, 2));
        p.add(udpStop, gbc(0, 3));
        p.add(udpLabel, gbc(1, 3));
        p.add(openCaptures, gbc(0, 4));
        return leftAligned(p);
    }

    private JPanel timelinePanel() {
        JPanel p = titled("Timeline - merge the engine's netlog with the HTTP journal");
        netlogBox = fileBox();
        journalBox = fileBox();

        cbAll = new JCheckBox("include per-frame spam");
        cbAll.setToolTipText("<html>Animal spawn lines and memory dumps."
                + "<br>Thousands per hunt; left out by default.</html>");
        cbRedact = new JCheckBox("redact addresses and handles");
        cbRedact.setToolTipText("<html>Replaces every IP and player handle with a stable"
                + "<br>placeholder. Use this before sharing a timeline.</html>");

        buildButton = new JButton("Build timeline");
        buildButton.addActionListener(e -> buildTimeline());
        openTimeline = new JButton("Open output folder");
        openTimeline.setEnabled(false);
        openTimeline.addActionListener(e -> openFolder(
                lastTimeline == null ? new File(dataDir, "capture") : lastTimeline.getParentFile()));
        timelineLabel = new JLabel("no timeline built yet");

        p.add(new JLabel("netlog"), gbc(0, 0));
        GridBagConstraints wide = gbc(1, 0);
        wide.fill = GridBagConstraints.HORIZONTAL; wide.gridwidth = 2;
        p.add(netlogBox, wide);
        p.add(new JLabel("journal"), gbc(0, 1));
        wide = gbc(1, 1);
        wide.fill = GridBagConstraints.HORIZONTAL; wide.gridwidth = 2;
        p.add(journalBox, wide);
        p.add(cbAll, gbc(0, 2));
        p.add(cbRedact, gbc(1, 2));
        p.add(buildButton, gbc(0, 3));
        p.add(openTimeline, gbc(1, 3));
        p.add(timelineLabel, gbc(2, 3));
        return leftAligned(p);
    }

    /**
     * A picker that holds the actual File. An earlier version rendered a label
     * and parsed the name back out of it; a file is not a string and should not
     * have to survive a round trip through one.
     */
    private JComboBox<File> fileBox() {
        JComboBox<File> box = new JComboBox<File>();
        box.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override public Component getListCellRendererComponent(JList<?> list, Object value,
                    int index, boolean selected, boolean focused) {
                super.getListCellRendererComponent(list, value, index, selected, focused);
                setText(value == null ? "(none found)" : describe((File) value));
                return this;
            }
        });
        return box;
    }

    private static String describe(File f) {
        return String.format("%s   (%.1f MB, %tF %<tR)", f.getName(), f.length() / 1048576.0, f.lastModified());
    }

    private JComponent summaryPanel() {
        summaryArea = new JTextArea(18, 92);
        summaryArea.setEditable(false);
        summaryArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        summaryArea.setText("Build a timeline to see the session: the peers, the punchthrough handshake,\n"
                + "every RakNet message the engine handled, and which window sent each HTTP\n"
                + "request.\n\n"
                + "The netlog names those messages but carries none of their bytes. For the\n"
                + "bytes you need a UDP capture, started before the join.");
        JScrollPane scroll = new JScrollPane(summaryArea);
        scroll.setBorder(BorderFactory.createTitledBorder("Session summary"));
        return scroll;
    }

    private JComponent tailPanel() {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(BorderFactory.createTitledBorder("Live netlog - the UDP session as the engine narrates it"));
        tailArea = new JTextArea(10, 92);
        tailArea.setEditable(false);
        tailArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        p.add(new JScrollPane(tailArea), BorderLayout.CENTER);

        cbFollow = new JCheckBox("follow the newest netlog", true);
        cbFollow.setToolTipText("<html>Connection, peer and RakNet lines as the engine writes them."
                + "<br>Names only - the packets themselves need the UDP capture.</html>");
        JButton clear = new JButton("Clear");
        clear.addActionListener(e -> tailArea.setText(""));
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
        controls.add(cbFollow);
        controls.add(clear);
        p.add(controls, BorderLayout.SOUTH);
        return p;
    }

    // ------------------------------------------------------------------ status

    /**
     * One daemon thread does every poll, in sequence. A Swing timer that
     * launched a worker per tick would have several tasklists in flight at
     * once on a slow machine, which is a lot of process churn for a status line.
     */
    private void startPolling() {
        Thread t = new Thread(() -> {
            while (polling) {
                try {
                    final Status status = observe(baseDir, dataDir);
                    final List<String> lines = cbFollow.isSelected() ? readTail() : Collections.<String>emptyList();
                    SwingUtilities.invokeLater(() -> {
                        render(status);
                        for (String line : lines) appendTail(line);
                    });
                } catch (RuntimeException keepGoing) {
                    // A status panel is never worth taking the window down for.
                }
                try { Thread.sleep(POLL_MS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
            }
        }, "capture-console-poll");
        t.setDaemon(true);
        t.start();
    }

    /** Everything the panel shows, gathered off the EDT in one pass. */
    static final class Status {
        String recorderMode;                 // null when nothing answers
        List<String> routing = Collections.emptyList();
        boolean ca, launcher, engine;
        File etl;                            // null when no capture is running
    }

    static Status observe(File baseDir, File dataDir) {
        Status s = new Status();
        s.recorderMode = recorderMode();
        s.routing = LiveReadiness.problems();
        s.ca = Setup.caInstalled(new File(baseDir, "certs/ca.crt"));
        Set<String> running = runningImages();
        s.launcher = running.contains("launcher.exe");
        s.engine = running.contains("thehunter.exe");
        s.etl = currentEtl(baseDir, dataDir);
        return s;
    }

    /**
     * The status block, as text. Kept a pure function of the Status so what
     * the window claims can be asserted without a display.
     */
    static String statusText(Status s) {
        StringBuilder sb = new StringBuilder();
        sb.append(line("HTTP recorder", s.recorderMode == null
                ? "not running" : "running, " + s.recorderMode + " mode", s.recorderMode != null));
        sb.append(line("API routing", s.routing.isEmpty() ? "pointed at this machine"
                : s.routing.size() + " problem(s) - run the routing button as administrator", s.routing.isEmpty()));
        sb.append(line("Local CA", s.ca ? "trusted by Windows" : "not installed - HTTPS will fail", s.ca));
        sb.append(line("Launcher window", s.launcher ? "running" : "closed", s.launcher));
        sb.append(line("Game window (theHunter.exe)", s.engine
                ? "running - UDP 32303 is live now" : "closed", s.engine));
        sb.append(s.etl == null
                ? line("UDP capture", "not running - the hunt is not being recorded", false)
                : line("UDP capture", "recording " + s.etl.getName() + " (" + etlSize(s.etl) + ")", true));
        sb.append('\n');
        // The one combination that loses data silently deserves to be named.
        sb.append(s.engine && s.etl == null
                ? "  A hunt is running and its peer traffic is going unrecorded."
                : "  pktmon state is read from the marker file capture_udp.cmd writes; asking\n"
                  + "  the driver directly needs Administrator, so this window does not.");
        return sb.toString();
    }

    private static String etlSize(File etl) {
        return etl.isFile() ? String.format("%.1f MB", etl.length() / 1048576.0) : "not written yet";
    }

    private void render(Status s) {
        statusArea.setText(statusText(s));
        udpLabel.setText(s.etl == null ? "nothing recording; start it before you join"
                : "recording " + s.etl.getName() + ", " + etlSize(s.etl));
        udpStart.setEnabled(s.etl == null);
        udpStop.setEnabled(s.etl != null);
    }

    private static String line(String name, String detail, boolean ok) {
        return String.format("  [%s] %-28s %s%n", ok ? "on " : "   ", name, detail);
    }

    /** The recorder answers its own loopback status route; nothing else does. */
    static String recorderMode() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1/_offline/live-status").openConnection();
            c.setConnectTimeout(400);
            c.setReadTimeout(400);
            byte[] body = Preservation.readBounded(c.getInputStream(), 4096);
            Object mode = Mods.object(Json.parse(new String(body, StandardCharsets.UTF_8))).get("mode");
            return mode == null ? "unknown" : String.valueOf(mode);
        } catch (Exception notRunning) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Lower-case image names of everything running, or empty if unavailable. */
    private static Set<String> runningImages() {
        Set<String> images = new HashSet<String>();
        Process p = null;
        try {
            p = new ProcessBuilder("tasklist.exe", "/NH", "/FO", "CSV").redirectErrorStream(true).start();
            byte[] out = Preservation.readBounded(p.getInputStream(), 8 * 1024 * 1024);
            p.waitFor();
            for (String row : new String(out, StandardCharsets.ISO_8859_1).split("\\r?\\n")) {
                List<String> fields = ClientAttribution.csv(row);
                if (!fields.isEmpty() && !fields.get(0).isEmpty()) images.add(fields.get(0).toLowerCase(Locale.ROOT));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException unavailable) {
            // Leave the set empty: "cannot tell" renders the same as "closed",
            // which is the safe way round - it never claims a capture is covered.
        } finally {
            if (p != null) p.destroy();
        }
        return images;
    }

    /** The .etl a running capture named in its marker file, or null. */
    static File currentEtl(File baseDir, File dataDir) {
        File marker = new File(dataDir, "capture/udp/current.txt");
        if (!marker.isFile()) return null;
        try {
            String path = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.ISO_8859_1).trim();
            return path.isEmpty() ? null : new File(baseDir, path);
        } catch (IOException unreadable) {
            return null;
        }
    }

    // ---------------------------------------------------------------- actions

    private void startUdp() {
        if (runningImages().contains("thehunter.exe")) {
            int answer = JOptionPane.showConfirmDialog(this,
                    "The game window is already open.\n\n"
                    + "Starting now records the rest of the session, but the punchthrough\n"
                    + "handshake and the peer connect happen in the first two seconds of a\n"
                    + "join and have already gone. To capture those, quit to the launcher,\n"
                    + "start the capture, then join again.\n\nStart anyway?",
                    "Capture an already-running session", JOptionPane.YES_NO_OPTION);
            if (answer != JOptionPane.YES_OPTION) return;
        }
        runElevated("scripts/capture_udp.cmd", "start");
    }

    private void buildTimeline() {
        final File netlog = (File) netlogBox.getSelectedItem();
        final File journal = (File) journalBox.getSelectedItem();
        if (netlog == null && journal == null) {
            warn("Nothing to merge: no netlog in " + gameDir + "\nand no session journal in data\\capture.");
            return;
        }
        final boolean all = cbAll.isSelected(), redact = cbRedact.isSelected();
        buildButton.setEnabled(false);
        timelineLabel.setText("building...");
        new Thread(() -> {
            String summary;
            File written = null;
            try {
                File target = NetLog.defaultOutput(baseDir);
                File dir = target.getParentFile();
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
                NetLog.Result result = NetLog.build(netlog, journal, target, all, redact);
                summary = result.summary;
                written = result.out;
            } catch (IOException failed) {
                summary = "Timeline failed: " + failed.getMessage();
            }
            final String text = summary;
            final File out = written;
            SwingUtilities.invokeLater(() -> {
                summaryArea.setText(text);
                summaryArea.setCaretPosition(0);
                buildButton.setEnabled(true);
                lastTimeline = out;
                openTimeline.setEnabled(out != null);
                timelineLabel.setText(out == null ? "failed"
                        : out.getName() + (redact ? "  (redacted)" : "  - holds real addresses and handles"));
            });
        }, "build-timeline").start();
    }

    /** Refill both pickers, newest first, keeping a deliberate choice. */
    private void rescan() {
        fill(netlogBox, list(gameDir, ".netlog", null));
        fill(journalBox, list(new File(dataDir, "capture"), ".ndjson", "session-"));
    }

    private void fill(JComboBox<File> box, List<File> files) {
        File previous = (File) box.getSelectedItem();
        box.removeAllItems();
        for (File f : files) box.addItem(f);
        if (previous != null && files.contains(previous)) box.setSelectedItem(previous);
        else if (box.getItemCount() > 0) box.setSelectedIndex(0);
    }

    private static List<File> list(File dir, final String suffix, final String prefix) {
        File[] files = dir == null ? null : dir.listFiles(new FilenameFilter() {
            public boolean accept(File d, String name) {
                String lower = name.toLowerCase(Locale.ROOT);
                return lower.endsWith(suffix) && (prefix == null || lower.startsWith(prefix));
            }
        });
        List<File> result = new ArrayList<File>();
        if (files != null) result.addAll(Arrays.asList(files));
        Collections.sort(result, new Comparator<File>() {
            public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
        });
        return result;
    }

    // ------------------------------------------------------------------- tail

    /**
     * New netlog lines since the last poll, with the per-frame spam left out.
     * Re-reading the file each time would be wasteful for a log that reaches
     * megabytes in one hunt, so only the growth is read. Runs off the EDT.
     */
    private List<String> readTail() {
        List<File> logs = list(gameDir, ".netlog", null);
        if (logs.isEmpty()) return Collections.emptyList();
        File newest = logs.get(0);
        if (tailing == null || !tailing.equals(newest)) {
            tailing = newest;
            // A file already on disk is not this session's traffic, so start at
            // its end: the pane only ever shows what happens from now on.
            tailOffset = newest.length();
            return Collections.singletonList("---- following " + newest.getName() + " ----");
        }
        long length = newest.length();
        List<String> lines = new ArrayList<String>();
        if (length < tailOffset) { tailOffset = 0; lines.add("---- netlog restarted ----"); }
        if (length == tailOffset) return lines;

        byte[] chunk = new byte[(int) Math.min(length - tailOffset, TAIL_CHUNK_MAX)];
        RandomAccessFile in = null;
        try {
            in = new RandomAccessFile(newest, "r");
            in.seek(tailOffset);
            in.readFully(chunk);
            tailOffset += chunk.length;
        } catch (IOException stillBeingWritten) {
            return lines;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignore) { }
        }
        for (String raw : new String(chunk, StandardCharsets.ISO_8859_1).split("\\r?\\n")) {
            String text = raw.replaceFirst("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\t", "").trim();
            if (text.isEmpty()) continue;
            String kind = NetLog.kindOf(text);
            if (kind.equals("bulk") || kind.equals("log")) continue;
            lines.add(String.format("%-20s %s", kind, text));
        }
        return lines;
    }

    private void appendTail(String line) {
        tailArea.append(line + System.lineSeparator());
        int extra = tailArea.getLineCount() - TAIL_LINES_KEPT;
        if (extra > 0) {
            try { tailArea.replaceRange("", 0, tailArea.getLineEndOffset(extra - 1)); }
            catch (javax.swing.text.BadLocationException ignore) { }
        }
        tailArea.setCaretPosition(tailArea.getDocument().getLength());
    }

    // ---------------------------------------------------------------- helpers

    /** Run a toolkit script in its own console, so its output stays visible. */
    private void runConsole(String relative) {
        File script = new File(baseDir, relative);
        if (!script.isFile()) { warn("Missing script: " + script); return; }
        try {
            new ProcessBuilder("cmd.exe", "/c", "start", "\"" + script.getName() + "\"",
                    "cmd.exe", "/k", script.getAbsolutePath()).start();
        } catch (IOException e) {
            warn("Could not start " + script.getName() + ": " + e.getMessage());
        }
    }

    private void runElevated(String relative, String... args) {
        File script = new File(baseDir, relative);
        if (!script.isFile()) { warn("Missing script: " + script); return; }
        StringBuilder extra = new StringBuilder();
        for (String a : args) {
            // These are this class's own literals; the check is here so they
            // stay that way and never become somewhere for input to arrive.
            if (!a.matches("[a-z]+")) { warn("Refusing to elevate with argument: " + a); return; }
            extra.append(",'").append(a).append('\'');
        }
        try {
            String command = "Start-Process cmd -ArgumentList '/c','\"" + script.getAbsolutePath()
                    + "\"'" + extra + " -Verb RunAs";
            new ProcessBuilder("powershell", "-NoProfile", "-Command", command).start();
        } catch (IOException e) {
            warn("Elevation failed: " + e.getMessage());
        }
    }

    private void openFolder(File dir) {
        try {
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            new ProcessBuilder("explorer.exe", dir == null ? baseDir.getAbsolutePath() : dir.getAbsolutePath()).start();
        } catch (IOException ignore) { }
    }

    private void warn(String message) {
        JOptionPane.showMessageDialog(this, message, "Capture Console", JOptionPane.WARNING_MESSAGE);
    }

    /** --capture-console, and the Captures... button on the launcher. */
    public static void open(final File baseDir) {
        SwingUtilities.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
            catch (Exception ignore) { /* the default look and feel is fine */ }
            new CaptureConsole(baseDir).setVisible(true);
        });
    }
}
