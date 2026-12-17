package offline;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * theHunter Classic - Offline Launcher.
 *
 * One window, top to bottom in the order a player needs it:
 *  0. readiness   - what is still missing before the game can start offline
 *  1. setup       - local CA + hosts entries (hosts needs admin, once)
 *  2. profile     - capture the account snapshot, and choose what is unlocked
 *  3. server      - the local gameserver/apiv2 emulator (HTTP 80 / HTTPS 443)
 *  4. play        - launch theHunter.exe straight into offline mode
 */
public class App extends JFrame {

    private static final Color OK_GREEN = new Color(0, 128, 0);
    private static final Color BAD_RED  = new Color(176, 0, 0);
    private static final int LOG_LINES_KEPT = 500;

    private final File baseDir;
    private final File dataDir;
    private final File logFile;
    private final EmuServer server;
    private final boolean standalone;
    private final Settings settings;

    private JLabel serverStatus;
    private JLabel servedLabel;
    private JLabel snapshotLabel;
    private JTextField gamePath;
    private JTextArea logArea;
    private JTextArea readyArea;
    private JLabel hostsLabel;
    private JLabel caLabel;

    // unlock widgets
    private JCheckBox cbWallet, cbLicenses, cbBoosts, cbAmmo, cbMembership, cbServices;
    private JSpinner spEm, spGm, spUnits;
    private JRadioButton rbUnlockAll, rbKeepProfile;

    // play widgets
    private javax.swing.JComboBox<String> reserveBox;
    private JCheckBox cbLocalMode;
    private JCheckBox cbLan;
    private JCheckBox cbRecord;
    private javax.swing.JComboBox<String> lanRole;
    private JTextField lanIp;
    private JTextField lanHostUser;
    private JSpinner spPlayers;
    private JCheckBox cbReserve;
    private java.util.Set<Integer> populated = java.util.Collections.emptySet();

    // ------------------------------------------------------------------ CLI

    public static void main(String[] args) throws Exception {
        String mode = args.length >= 1 ? args[0] : "";
        File base = Setup.home();

        // The game's embedded browser is Chromium 25, which stops at TLS 1.1.
        // Modern Java refuses that by default; LegacyTls re-allows it for the
        // 127.0.0.1 listener only, and refuses to start on any other address.
        // record_live.cmd always opted in; the offline server now does too.
        String bind = System.getProperty("offline.bindAddress", "127.0.0.1");
        if (System.getProperty("offline.legacyTls") == null && "127.0.0.1".equals(bind)) {
            System.setProperty("offline.legacyTls", "true");
        }

        if (mode.equals("--system-setup")) {
            // The elevated half of SystemSetup.apply: hosts, CA, DNS. No window.
            System.exit(SystemSetup.runChild(base, args));
        }
        if (mode.equals("--make-certs")) {
            System.out.println(CertGen.generate(new File(base, "certs")));
            return;
        }
        if (mode.equals("--set-mod-enabled") && args.length == 3) {
            Mods.setEnabled(new File(args[1]), Boolean.parseBoolean(args[2]));
            return;
        }
        if (mode.equals("--test-json")) {
            System.exit(testJson(args));
        }
        if (mode.equals("--check")) {
            System.exit(runChecks(base));
        }
        if (mode.equals("--check-mods") || mode.equals("--apply-mods")) {
            try {
                File snapshot = new File(args.length > 1 ? args[1] : "data/" + EmuServer.SNAPSHOT);
                Unlocker u = new Unlocker(snapshot, new File(base, "mods"));
                System.out.println(mode.equals("--check-mods")
                        ? "Preview only; no files changed.\n" + u.preview(Unlocker.Options.none())
                        : u.apply(Unlocker.Options.none()));
            } catch (Exception e) {
                System.err.println("Mod validation failed: " + e.getMessage());
                System.exit(1);
            }
            return;
        }
        if (mode.equals("--capture")) {
            File gameDir = new File(args.length > 1 ? args[1]
                    : new File(base, "../game").getPath());
            System.out.println(Setup.captureSnapshot(gameDir, new File(base, "data")));
            return;
        }
        if (mode.equals("--unlock") || mode.equals("--restore")) {
            File snap = new File(args.length > 1 ? args[1] : "data/" + EmuServer.SNAPSHOT);
            // The mods directory has to come along. Every build restarts from
            // the pristine capture, so an Unlocker without it would rebuild
            // the snapshot with the unlock options and silently drop every
            // enabled mod - which is what the profile screen does not do, and
            // what made --unlock and --apply-mods look mutually exclusive.
            Unlocker u = new Unlocker(snap, new File(base, "mods"));
            System.out.println(mode.equals("--restore") ? u.restore() : u.apply(new Unlocker.Options()));
            return;
        }
        if (mode.equals("--check-live") || mode.equals("--record-live")) {
            List<String> problems = LiveReadiness.problems();
            if (!problems.isEmpty()) {
                System.err.println("LIVE CAPTURE NOT READY: gameplay could bypass the recorder.");
                for (String problem : problems) System.err.println("  " + problem);
                System.err.println("Run scripts\\hosts_live.cmd as administrator, then restart the Steam game launcher and this recorder.");
                System.err.println("Keep the redirects enabled during live recording; the recorder forwards to the official servers.");
                System.exit(2);
            }
            System.out.println("Live capture routing check passed. Keep the hosts redirects enabled.");
            if (mode.equals("--check-live")) return;
        }
        if (mode.equals("--serve") || mode.equals("--record-live")) {
            EmuServer srv = new EmuServer(base, new File(base, "logs/requests.log"));
            srv.setLiveRecording(mode.equals("--record-live"));
            srv.setListener(System.out::println);
            srv.start();
            System.out.println("server running, Ctrl+C to stop");
            Thread.currentThread().join();
            return;
        }
        if (mode.equals("--capture-console")) {
            CaptureConsole.open(base);
            return;
        }
        if (mode.equals("--timeline")) {
            System.exit(NetLog.run(base, args));
        }
        if (mode.equals("--help") || mode.equals("-h")) {
            printUsage();
            return;
        }

        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignore) { /* the default look and feel is fine */ }
        final File b = base;
        if (mode.equals("--advanced")) {
            SwingUtilities.invokeLater(() -> {
                App app = new App(b, null);
                app.setIconImages(Brand.windowIcons());
                app.setVisible(true);
            });
            return;
        }
        PlayerApp.open(b);
    }

    private static void printUsage() {
        System.out.println("theHunter Classic - Offline Launcher\n"
                + "  (no arguments)          open the player window\n"
                + "  --advanced              open the full preservation/developer window\n"
                + "  --make-certs            create new certificates in certs\\ (then run setup)\n"
                + "  --serve                 run the emulator headless\n"
                + "  --record-live           forward to official servers and record real responses\n"
                + "  --check-live            check routing for live capture without starting a server\n"
                + "  --timeline [options]    merge the game's .netlog with the HTTP journal\n"
                + "                          [--netlog f] [--journal f] [--out f] [--all] [--redact]\n"
                + "  --capture-console       open the capture/packet window\n"
                + "  --check                 print the readiness report and exit\n"
                + "  --capture [gameDir]     copy the game's account snapshot into data\\\n"
                + "  --unlock  [snapshot]    apply the default unlocks\n"
                + "  --restore [snapshot]    put the captured profile back\n"
                + "  --check-mods [snapshot] preview enabled mods on the captured original\n"
                + "  --apply-mods [snapshot] rebuild from the original with enabled mods only\n"
                + "  --test-json [file]      parser round-trip check");
    }

    /** Headless readiness report. Exit code 0 when nothing blocking is wrong. */
    private static int runChecks(File base) {
        List<Setup.Check> checks = Setup.checkAll(base, Setup.findGameExe(base));
        boolean blocked = false;
        for (Setup.Check c : checks) {
            System.out.println(c);
            if (!c.ok && c.blocking) blocked = true;
        }
        System.out.println(blocked ? "\nNOT ready to play offline." : "\nReady to play offline.");
        return blocked ? 1 : 0;
    }

    // ------------------------------------------------------------------ UI

    /**
     * @param shared the player window's emulator, or null when this window is
     *               the whole program (--advanced). Shared, because there is
     *               only one pair of ports 80/443 to listen on.
     */
    public App(File baseDir, EmuServer shared) {
        super("theHunter Classic - Offline Launcher (advanced)");
        this.baseDir = baseDir;
        this.dataDir = new File(baseDir, "data");
        this.logFile = new File(baseDir, "logs/requests.log");
        this.standalone = shared == null;
        this.server = standalone ? new EmuServer(baseDir, logFile) : shared;
        this.settings = Settings.load(dataDir);

        setDefaultCloseOperation(standalone ? WindowConstants.EXIT_ON_CLOSE : WindowConstants.DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        add(new JScrollPane(buildCenter()), BorderLayout.CENTER);
        add(buildLogPanel(), BorderLayout.SOUTH);
        pack();
        // Fit the whole window on screen if it can, so "Launch" is never below
        // the fold; the centre panel scrolls when the screen is too small.
        Dimension screen = java.awt.Toolkit.getDefaultToolkit().getScreenSize();
        setSize(Math.min(getWidth(), screen.width - 80),
                Math.min(getHeight(), screen.height - 100));
        setMinimumSize(new Dimension(Math.min(getWidth(), 900), 520));
        setLocationByPlatform(true);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { if (standalone) server.stop(); }
        });
        refreshAll();
    }

    private JPanel buildCenter() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 8));
        p.add(readyPanel());
        p.add(Box.createVerticalStrut(6));
        p.add(setupPanel());
        p.add(Box.createVerticalStrut(6));
        p.add(profilePanel());
        p.add(Box.createVerticalStrut(6));
        p.add(serverPanel());
        p.add(Box.createVerticalStrut(6));
        p.add(gamePanel());
        p.add(Box.createVerticalGlue());
        return p;
    }

    private JPanel titled(String title) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createTitledBorder(title));
        return p;
    }

    /**
     * GridBagLayout centres its grid in whatever space it is given, which looks
     * like a mistake next to the section titles. One greedy invisible column on
     * the right pushes everything back against the left edge.
     */
    private JPanel leftAligned(JPanel p) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 30; g.gridy = 0;
        g.weightx = 1; g.fill = GridBagConstraints.HORIZONTAL;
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

    private JPanel readyPanel() {
        JPanel p = titled("0. Can I play offline right now?");
        readyArea = new JTextArea(10, 88);
        readyArea.setEditable(false);
        readyArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        readyArea.setBackground(getBackground());
        JButton recheck = new JButton("Re-check");
        recheck.addActionListener(e -> refreshAll());

        GridBagConstraints g = gbc(0, 0);
        g.gridwidth = 2; g.fill = GridBagConstraints.HORIZONTAL; g.weightx = 1;
        p.add(readyArea, g);
        p.add(recheck, gbc(0, 1));
        p.add(new JLabel("everything below is only needed once, except starting the server"), gbc(1, 1));
        return leftAligned(p);
    }

    private JPanel setupPanel() {
        JPanel p = titled("1. One-time setup");
        caLabel = new JLabel();
        hostsLabel = new JLabel();
        // One elevated step does hosts + CA + DNS flush (SystemSetup); the
        // scripts\hosts_*.cmd files remain for anyone who prefers them.
        JButton setUp = new JButton("Set up this PC (admin)");
        setUp.setToolTipText("<html>Creates certificates if needed, trusts the local CA and adds the hosts"
                + "<br>redirects - one Windows permission prompt.</html>");
        setUp.addActionListener(e -> systemSetup(HostsFile.Mode.OFFLINE));
        JButton undo = new JButton("Undo setup (admin)");
        undo.setToolTipText("Removes the hosts redirects and the local CA, so the game uses the official servers.");
        undo.addActionListener(e -> systemSetup(HostsFile.Mode.OFF));
        JButton repair = new JButton("Repair setup...");
        repair.setToolTipText("<html>Makes brand-new certificates and installs them, then re-applies the"
                + "<br>hosts redirects. Use when the game cannot connect to this tool.</html>");
        repair.addActionListener(e -> repairSetup());

        p.add(setUp, gbc(0, 0));
        p.add(caLabel, gbc(1, 0));
        p.add(undo, gbc(0, 1));
        p.add(hostsLabel, gbc(1, 1));
        p.add(repair, gbc(0, 2));
        p.add(new JLabel("redirects the game's servers here; undo to play online again"),
                gbc(1, 2));
        return leftAligned(p);
    }

    /** Run the single elevated setup step in the background and report in plain words. */
    private void systemSetup(HostsFile.Mode mode) {
        appendLog("system setup: " + mode + " - Windows will ask for permission");
        new Thread(() -> {
            SystemSetup.Result r = SystemSetup.apply(baseDir, mode);
            SwingUtilities.invokeLater(() -> {
                appendLog("system setup: " + r.message.replace('\n', ' '));
                if (r.ok()) info(r.message);
                else warn(r.message);
                refreshAll();
            });
        }, "system-setup").start();
    }

    private void repairSetup() {
        int go = JOptionPane.showConfirmDialog(this,
                "Make new certificates and set this PC up again?\n\n"
                        + "Use this when the game cannot connect to the tool. The old certificates are kept\n"
                        + "as .bak files. Windows will ask for permission once.",
                "Repair setup", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (go != JOptionPane.OK_OPTION) return;
        try {
            appendLog("certificates: " + CertGen.generate(new File(baseDir, "certs")));
        } catch (IOException e) {
            warn("New certificates could not be made: " + e.getMessage());
            return;
        }
        HostsFile.Mode now = HostsFile.current();
        systemSetup(now == HostsFile.Mode.LOCAL || now == HostsFile.Mode.LIVE ? now : HostsFile.Mode.OFFLINE);
    }

    private JPanel profilePanel() {
        JPanel p = titled("2. Offline profile");

        snapshotLabel = new JLabel();
        JButton capture = new JButton("Capture snapshot from game");
        capture.addActionListener(e -> captureSnapshot());

        rbUnlockAll = new JRadioButton("Unlocked profile (recommended)");
        rbKeepProfile = new JRadioButton("Keep profile exactly as captured");
        ButtonGroup bg = new ButtonGroup();
        bg.add(rbUnlockAll); bg.add(rbKeepProfile);
        rbUnlockAll.setSelected(settings.unlocked());
        rbKeepProfile.setSelected(!settings.unlocked());

        // Start from what the player window remembers, so both windows agree.
        Unlocker.Options saved = settings.unlocked() ? settings.options() : new Unlocker.Options();
        Unlocker.Options savedAll = settings.options();
        cbWallet = new JCheckBox("Unlimited wallet", saved.wallet);
        spEm = new JSpinner(new SpinnerNumberModel(saved.walletEm, 0L, 2_000_000_000L, 1_000_000L));
        spGm = new JSpinner(new SpinnerNumberModel(saved.walletGm, 0L, 2_000_000_000L, 1_000_000L));
        cbLicenses = new JCheckBox("License all species (every hunting licence in the snapshot)", saved.licenses);
        cbBoosts = new JCheckBox("Own all boost packs", saved.boosts);
        cbAmmo = new JCheckBox("Top up ammo & consumables to", saved.ammo);
        spUnits = new JSpinner(new SpinnerNumberModel(saved.ammoUnits, 1L, 9_999L, 1L));
        cbMembership = new JCheckBox("Full membership (access to all reserves)", saved.membership);
        cbServices = new JCheckBox("Unlimited ammo / fuel subscriptions (best-effort)", saved.services);
        cbServices.setToolTipText("<html>These were timed subscriptions, so the tool writes an expiry"
                + "<br>ten years out. Harmless either way - untick and re-apply to undo.</html>");

        javax.swing.event.ChangeListener touched = e -> rbUnlockAll.setSelected(true);
        for (JCheckBox cb : new JCheckBox[] { cbWallet, cbLicenses, cbBoosts, cbAmmo, cbMembership, cbServices }) {
            cb.addActionListener(e -> rbUnlockAll.setSelected(true));
        }
        spUnits.addChangeListener(touched);
        spEm.addChangeListener(touched);
        spGm.addChangeListener(touched);

        JButton apply = new JButton("Apply to profile");
        apply.addActionListener(e -> applyProfile());
        JButton restore = new JButton("Restore captured original");
        restore.addActionListener(e -> restoreProfile());

        GridBagConstraints g;
        p.add(capture, gbc(0, 0));
        g = gbc(1, 0); g.gridwidth = 4;
        p.add(snapshotLabel, g);

        p.add(rbUnlockAll, gbc(0, 1));
        g = gbc(1, 1); g.gridwidth = 4;
        p.add(new JLabel("skills and weapon XP stay exactly as you earned them"), g);

        p.add(cbWallet, gbc(0, 2));
        p.add(new JLabel("em$:"), gbc(1, 2));
        p.add(spEm, gbc(2, 2));
        p.add(new JLabel("gm$:"), gbc(3, 2));
        p.add(spGm, gbc(4, 2));

        p.add(cbAmmo, gbc(0, 3));
        p.add(spUnits, gbc(1, 3));
        g = gbc(2, 3); g.gridwidth = 3;
        p.add(cbLicenses, g);

        p.add(cbBoosts, gbc(0, 4));
        g = gbc(2, 4); g.gridwidth = 3;
        p.add(cbMembership, g);

        p.add(cbServices, gbc(0, 5));

        reserveBox = new javax.swing.JComboBox<String>();
        File snapFile = new File(dataDir, EmuServer.SNAPSHOT);
        populated = snapFile.isFile() ? Reserves.populatedReserves(snapFile)
                                      : java.util.Collections.<Integer>emptySet();
        java.util.Set<Integer> savedWorlds = Harvest.captured(dataDir).keySet();
        for (int i = 0; i < Reserves.count(); i++) {
            reserveBox.addItem(Harvest.startLabel(dataDir, i)
                    + (savedWorlds.contains(i) || populated.contains(i) ? "" : "   - world not captured"));
        }
        int current = savedAll.reserve >= 0 ? savedAll.reserve : Reserves.reserveOf(snapFile);
        reserveBox.setSelectedIndex(current >= 0 ? current : 0);
        // Opt-in on purpose. When this was an unconditional field, every Apply
        // silently rewrote the expedition to whatever the combo happened to be
        // showing - which is how a profile ends up starting on Whitehart Island
        // because the box defaulted to the first entry.
        cbReserve = new JCheckBox("Start on:", savedAll.reserve >= 0);
        cbReserve.setToolTipText("<html>Leave this unticked and Apply will not touch"
                + "<br>where your expedition starts.</html>");
        reserveBox.addActionListener(e -> cbReserve.setSelected(true));
        p.add(cbReserve, gbc(0, 6));
        g = gbc(1, 6); g.gridwidth = 4; g.fill = GridBagConstraints.HORIZONTAL;
        p.add(reserveBox, g);

        cbLan = new JCheckBox("LAN multiplayer (experimental)", savedAll.lan);
        cbLan.setToolTipText("<html>Rewrites the snapshot's <b>network</b> block: singleplayer off,"
                + "<br>max_players, and the host's user id and address. The hunt itself has"
                + "<br>always run peer to peer over UDP 32303. Untested - see PROTOCOL.md.</html>");
        lanRole = new javax.swing.JComboBox<String>(new String[] { "host this session",
                "join another PC" });
        lanIp = new JTextField(14);
        lanIp.setText(savedAll.lanHostIp.isEmpty() ? Setup.lanIp() : savedAll.lanHostIp);
        lanHostUser = new JTextField(9);
        if (savedAll.lanHostUserId > 0) lanHostUser.setText(Long.toString(savedAll.lanHostUserId));
        spPlayers = new JSpinner(new SpinnerNumberModel(savedAll.lanMaxPlayers, 2L, 8L, 1L));
        lanRole.addActionListener(e -> syncLanFields());

        p.add(cbLan, gbc(0, 7));
        p.add(lanRole, gbc(1, 7));
        p.add(new JLabel("host IP:"), gbc(2, 7));
        p.add(lanIp, gbc(3, 7));
        p.add(spPlayers, gbc(4, 7));

        g = gbc(1, 8); g.gridwidth = 2; g.anchor = GridBagConstraints.EAST;
        p.add(new JLabel("host's user id:"), g);
        p.add(lanHostUser, gbc(3, 8));

        JButton modsBtn = new JButton("Mods...");
        modsBtn.addActionListener(e -> showMods());
        JButton reservesBtn = new JButton("Reserves...");
        reservesBtn.addActionListener(e -> showReserves());

        p.add(rbKeepProfile, gbc(0, 9));
        p.add(apply, gbc(0, 10));
        p.add(restore, gbc(1, 10));
        p.add(modsBtn, gbc(2, 10));
        p.add(reservesBtn, gbc(3, 10));
        syncLanFields();
        return leftAligned(p);
    }

    private JPanel serverPanel() {
        JPanel p = titled("3. Offline server");
        serverStatus = new JLabel("stopped");
        servedLabel = new JLabel("requests served: 0");
        JButton start = new JButton("Start");
        start.addActionListener(e -> startServer(true));
        JButton stop = new JButton("Stop");
        stop.addActionListener(e -> { server.stop(); refreshServerLabel(); });
        JButton openLog = new JButton("Open log folder");
        openLog.addActionListener(e -> openFolder(logFile.getParentFile()));
        cbRecord = new JCheckBox("Record protocol", true);
        cbRecord.setToolTipText("<html>Writes every request body the game sends to"
                + "<br>data\\capture\\session-*.ndjson. This is the raw material for"
                + "<br>decoding the heartbeat and making progress persist.</html>");
        cbRecord.addActionListener(e -> server.setCapture(cbRecord.isSelected()));
        JButton openCapture = new JButton("Open captures");
        openCapture.addActionListener(e -> openFolder(new File(dataDir, "capture")));
        p.add(start, gbc(0, 0));
        p.add(stop, gbc(1, 0));
        p.add(serverStatus, gbc(2, 0));
        p.add(servedLabel, gbc(3, 0));
        p.add(openLog, gbc(4, 0));
        p.add(cbRecord, gbc(5, 0));
        JCheckBox cbResume = new JCheckBox("Resume", true);
        cbResume.setToolTipText("<html>Start where you quit, at the same time of day.<br>The client reports its position on every heartbeat; this stores it<br>and feeds it back in the next connect. Positions are kept per lodge,<br>so one reserve's coordinates are never used in another.<br>Your captured profile on disk is never modified.</html>");
        cbResume.addActionListener(ev -> server.setResume(cbResume.isSelected()));
        JButton forget = new JButton("Forget position");
        forget.setToolTipText("Clear the resume point; the next session starts"
                + " at the profile's own position.");
        forget.addActionListener(ev -> {
            server.session().reset();
            appendLog("resume point cleared - next session starts at the profile's own position");
        });
        JButton console = new JButton("Captures...");
        console.setToolTipText("<html>Opens the capture console: live recorder and UDP<br>capture state, and the netlog/journal timeline. The hunt itself is<br>peer-to-peer UDP and is not recorded by the button above.</html>");
        console.addActionListener(e -> CaptureConsole.open(baseDir));
        p.add(openCapture, gbc(6, 0));
        p.add(console, gbc(7, 0));
        p.add(cbResume, gbc(8, 0));
        p.add(forget, gbc(9, 0));
        GridBagConstraints g = gbc(0, 1); g.gridwidth = 10;
        p.add(new JLabel("<html>emulates gameserver / apiv2 / api on 127.0.0.1 -"
                + " keep the tool open while you play.</html>"), g);
        return leftAligned(p);
    }

    private JPanel gamePanel() {
        JPanel p = titled("4. Play");
        gamePath = new JTextField(52);
        File exe = Setup.findGameExe(baseDir);
        gamePath.setText(exe == null ? "" : exe.getAbsolutePath());
        JButton browse = new JButton("...");
        browse.addActionListener(e -> pickGame());
        JButton launch = new JButton("Launch theHunter (offline)");
        launch.setFont(launch.getFont().deriveFont(launch.getFont().getSize2D() + 2f));
        launch.addActionListener(e -> launchGame());
        cbLocalMode = new JCheckBox("Launch in the client's own local mode (experimental)", false);
        cbLocalMode.setToolTipText("<html>theHunter.exe picks its environment from the host name in"
                + "<br>the connect URL. A host without \"thehunter\" in it selects the"
                + "<br>client's <b>local</b> environment, where the in-game UI stops"
                + "<br>calling the server at all. See PROTOCOL.md section 2."
                + "<br><br>Needs the local-mode hosts entries; you will be offered them.</html>");

        p.add(gamePath, gbc(0, 0));
        p.add(browse, gbc(1, 0));
        p.add(launch, gbc(2, 0));
        GridBagConstraints g = gbc(0, 1); g.gridwidth = 4;
        p.add(cbLocalMode, g);
        g = gbc(0, 2); g.gridwidth = 4;
        p.add(new JLabel("launches the game directly - no website login, no internet needed."), g);
        return leftAligned(p);
    }

    private JPanel buildLogPanel() {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(BorderFactory.createTitledBorder("Request log"));
        logArea = new JTextArea(4, 100);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        p.add(new JScrollPane(logArea), BorderLayout.CENTER);
        server.setListener(line -> SwingUtilities.invokeLater(() -> appendLog(line)));
        return p;
    }

    /** Append one line, trimming the top so a long session cannot eat memory. */
    private void appendLog(String line) {
        logArea.append(line + System.lineSeparator());
        int extra = logArea.getLineCount() - LOG_LINES_KEPT;
        if (extra > 0) {
            try {
                logArea.replaceRange("", 0, logArea.getLineEndOffset(extra - 1));
            } catch (javax.swing.text.BadLocationException ignore) { }
        }
        logArea.setCaretPosition(logArea.getDocument().getLength());
        servedLabel.setText("requests served: " + server.servedCount());
    }

    // -------------------------------------------------------------- actions

    /** Re-run every environment check and repaint the status labels. */
    private void refreshAll() {
        readyArea.setText("checking...");
        // read the text field here, on the EDT, not from the worker below
        final String typedPath = gamePath == null ? "" : gamePath.getText().trim();
        new Thread(() -> {
            File exe = typedPath.isEmpty() ? Setup.findGameExe(baseDir) : new File(typedPath);
            final List<Setup.Check> checks = Setup.checkAll(baseDir, exe, server.isRunning());
            final String[] missing = Setup.missingHostnames();
            final boolean ca = Setup.caInstalled(new File(baseDir, "certs/ca.crt"));
            SwingUtilities.invokeLater(() -> {
                StringBuilder sb = new StringBuilder();
                boolean blocked = false;
                for (Setup.Check c : checks) {
                    sb.append(c).append('\n');
                    if (!c.ok && c.blocking) blocked = true;
                }
                sb.append(blocked
                        ? "\n--> not ready yet: fix the [FAIL] lines above."
                        : "\n--> ready: start the server, then launch the game.");
                readyArea.setText(sb.toString());
                readyArea.setCaretPosition(0);

                hostsLabel.setText(missing.length == 0
                        ? "hosts entries: ACTIVE (the game will use this PC)"
                        : "hosts entries: " + missing.length + " of " + Setup.HOSTNAMES.length + " missing");
                hostsLabel.setForeground(missing.length == 0 ? OK_GREEN : Color.GRAY);

                caLabel.setText(ca ? "local CA: installed (current user)" : "local CA: not installed yet");
                caLabel.setForeground(ca ? OK_GREEN : Color.GRAY);

                refreshSnapshotLabel();
                refreshServerLabel();
            });
        }, "readiness-check").start();
    }

    private void refreshSnapshotLabel() {
        File snap = new File(dataDir, EmuServer.SNAPSHOT);
        if (snap.isFile() && snap.length() > 1024) {
            snapshotLabel.setText("profile: " + Setup.describeSnapshot(snap));
            snapshotLabel.setForeground(OK_GREEN);
        } else {
            snapshotLabel.setText("no profile captured yet - do this BEFORE the servers close");
            snapshotLabel.setForeground(BAD_RED);
        }
    }

    private void refreshServerLabel() {
        boolean up = server.isRunning();
        serverStatus.setText(up ? "RUNNING on ports 80 + 443" : "stopped");
        serverStatus.setForeground(up ? OK_GREEN : Color.GRAY);
        servedLabel.setText("requests served: " + server.servedCount());
    }

    /** @return true if the server is up by the time this returns */
    private boolean startServer(boolean reportErrors) {
        if (server.isRunning()) return true;
        try {
            server.start();
            refreshServerLabel();
            return true;
        } catch (IOException e) {
            String extra = "";
            if (!Setup.portFree(80)) {
                String who = Setup.whoHasPort(80);
                if (who != null) extra = "\n\nPort 80 is held by: " + who;
            }
            serverStatus.setText("failed to start");
            serverStatus.setForeground(BAD_RED);
            if (reportErrors) warn("The offline server could not start.\n\n" + e.getMessage() + extra);
            return false;
        }
    }

    private void captureSnapshot() {
        File exe = new File(gamePath.getText().trim());
        File gameDir = exe.isFile() ? exe.getParentFile() : new File(baseDir, "../game");
        if (!new File(gameDir, EmuServer.SNAPSHOT).isFile()) {
            JFileChooser fc = new JFileChooser(gameDir);
            fc.setDialogTitle("Where is the game's " + EmuServer.SNAPSHOT + "?");
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            gameDir = fc.getSelectedFile();
        }
        try {
            String report = Setup.captureSnapshot(gameDir, dataDir);
            appendLog("snapshot " + report);
            info("Profile captured.\n\n" + report
                    + "\n\nThis file IS your offline character. Back up the data\\ folder"
                    + " somewhere safe - after the shutdown it cannot be recreated.");
        } catch (IOException e) {
            warn("Could not capture the profile.\n\n" + e.getMessage());
        }
        refreshAll();
    }

    private void applyProfile() {
        File snapshot = new File(dataDir, EmuServer.SNAPSHOT);
        if (!snapshot.isFile()) {
            warn("No snapshot to edit: " + snapshot
                    + "\n\nPress \"Capture snapshot from game\" while the real servers are still up.");
            return;
        }
        try {
            Unlocker.Options o = selectedOptions();
            appendLog("profile updated: " + new Unlocker(snapshot, new File(baseDir, "mods")).apply(o));
            // Remember it, so the player window's Play builds the same profile.
            settings.storeOptions(o, rbKeepProfile.isSelected());
            settings.save();
            refreshSnapshotLabel();
            if (o.reserve >= 0 && !populated.contains(Integer.valueOf(o.reserve))) {
                warn("The map will load, but this snapshot carries no animal populations\n"
                        + "for " + Reserves.RESERVE_NAMES[o.reserve]
                        + ", so the reserve will be empty.\n\n"
                        + "A snapshot only holds the populations of the reserve you were\n"
                        + "standing on when you captured it. " + populatedList() + "\n\n"
                        + "Capture one snapshot per reserve before 11 November and the\n"
                        + "populations can be merged later - see PROTOCOL.md.");
            }
        } catch (Exception e) {
            warn("Profile update failed: " + e.getMessage());
        }
    }

    private Unlocker.Options selectedOptions() {
        if (rbKeepProfile.isSelected()) return Unlocker.Options.none();
        Unlocker.Options o = new Unlocker.Options();
        o.wallet = cbWallet.isSelected();
        o.walletEm = ((Number) spEm.getValue()).longValue();
        o.walletGm = ((Number) spGm.getValue()).longValue();
        o.licenses = cbLicenses.isSelected();
        o.boosts = cbBoosts.isSelected();
        o.ammo = cbAmmo.isSelected();
        o.ammoUnits = ((Number) spUnits.getValue()).longValue();
        o.membership = cbMembership.isSelected();
        o.services = cbServices.isSelected();
        o.reserve = cbReserve.isSelected() ? reserveBox.getSelectedIndex() : -1;
        o.lan = cbLan.isSelected();
        o.lanHostIp = lanIp.getText();
        o.lanMaxPlayers = ((Number) spPlayers.getValue()).longValue();
        o.lanHostUserId = parseLong(lanHostUser.getText());
        return o;
    }

    private void previewProfile() {
        try {
            String report = new Unlocker(new File(dataDir, EmuServer.SNAPSHOT), new File(baseDir, "mods"))
                    .preview(selectedOptions());
            JTextArea text = new JTextArea("Preview of current profile options and enabled mods. No files changed.\n\n" + report, 24, 85);
            text.setEditable(false);
            text.setCaretPosition(0);
            JOptionPane.showMessageDialog(this, new JScrollPane(text), "Profile preview", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception e) { warn("Preview failed; no files changed.\n\n" + e.getMessage()); }
    }

    private void restoreProfile() {
        try {
            appendLog("profile: " + new Unlocker(new File(dataDir, EmuServer.SNAPSHOT), new File(baseDir, "mods")).restore());
            rbKeepProfile.setSelected(true);
            refreshSnapshotLabel();
        } catch (IOException e) {
            warn("Restore failed: " + e.getMessage());
        }
    }

    private void pickGame() {
        JFileChooser fc = new JFileChooser(gamePath.getText());
        fc.setFileSelectionMode(JFileChooser.FILES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            gamePath.setText(fc.getSelectedFile().getAbsolutePath());
            refreshAll();
        }
    }

    private void launchGame() {
        File exe = new File(gamePath.getText().trim());
        if (!exe.isFile()) {
            warn("theHunter.exe not found:\n" + exe);
            return;
        }
        // The server has to answer the very first connect, so it goes up first.
        if (!startServer(true)) return;

        String blockers = blockingProblems();
        if (blockers != null) {
            int go = JOptionPane.showConfirmDialog(this,
                    "The game will probably not reach the main menu:\n\n" + blockers
                            + "\nLaunch anyway?",
                    "theHunter Offline", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (go != JOptionPane.YES_OPTION) return;
        }
        // The client reads its environment out of this host name: anything
        // containing "thehunter" is the live environment, anything else is the
        // client's own local one (PROTOCOL.md section 2).
        boolean local = cbLocalMode.isSelected();
        if (local && !Setup.localHostsReady()) {
            int go = JOptionPane.showConfirmDialog(this,
                    "Your hosts file is fine for normal play. This is about seven extra\n"
                            + "names that only local mode uses:\n\n"
                            + "    gameserver." + Setup.LOCAL_DOMAIN + "\n"
                            + "    (and api / apiv2 / www / static / avatar / map beside it)\n\n"
                            + "They are left out by default because local mode is experimental\n"
                            + "and should not change how this PC resolves names uninvited.\n\n"
                            + "Add them now? Windows will ask for administrator rights.",
                    "theHunter Offline - local mode", JOptionPane.YES_NO_OPTION,
                    JOptionPane.QUESTION_MESSAGE);
            if (go == JOptionPane.YES_OPTION) {
                systemSetup(HostsFile.Mode.LOCAL);
                appendLog("adding the local-mode host names - press Launch again once that finishes");
            }
            return;
        }
        if (local && server.isRunning() && !server.loadedCertCovers(Setup.LOCAL_DOMAIN)) {
            warn("The running server is serving a certificate that does not cover\n"
                    + Setup.LOCAL_DOMAIN + ".\n\n"
                    + "It is valid for: " + String.join(", ", server.loadedCertNames()) + "\n\n"
                    + "If you just repaired the setup, the server picks the new one\n"
                    + "up within a few seconds - wait a moment and press Launch again.\n"
                    + "Otherwise press Stop then Start.");
            return;
        }
        if (local && !Setup.certCovers(baseDir, Setup.LOCAL_DOMAIN)) {
            warn("Local mode talks to " + Setup.LOCAL_DOMAIN + " over HTTPS, and the\n"
                    + "certificate in certs\\ does not cover that name - the game would\n"
                    + "reject it.\n\n"
                    + "Press \"Repair setup...\" to make certificates that do.");
            return;
        }
        try {
            long launchedAt = GameLauncher.launch(exe, local);
            appendLog("launched " + exe.getAbsolutePath()
                    + (local ? "  [local mode]" : "  [live mode]"));
            appendLog("  args: \"" + GameLauncher.connectArgument(local) + "\" \"/param:41\" \"/steam\"");
            GameLauncher.watch(exe, launchedAt, new GameLauncher.Watcher() {
                @Override public void running() { }
                @Override public void closed() { }
                @Override public void earlyExit(String message, String netlogTail) {
                    // Show the tail of the netlog this launch wrote: it names the stage it died at.
                    StringBuilder sb = new StringBuilder(message);
                    if (netlogTail == null) {
                        sb.append("\n\nThe game wrote no netlog at all, so it died before it"
                                + " started up. That usually means Steam is not running, or the"
                                + " command line reached it mangled.");
                    } else {
                        sb.append("\n\nThe last thing it logged:\n\n").append(netlogTail)
                          .append("\n\nThe stage named on the last line is where it stopped.");
                    }
                    final String msg = sb.toString();
                    SwingUtilities.invokeLater(() -> {
                        for (String line : msg.split("\n")) if (!line.isEmpty()) appendLog("  " + line);
                        warn(msg);
                    });
                }
            });
        } catch (IOException e) {
            warn("Launch failed: " + e);
        }
    }

    /**
     * The reserve harvest: what has been kept so far, and the two ways to add
     * to it. Only useful while the official servers are up.
     */
    private void showReserves() {
        java.util.Map<Integer, String> have = Harvest.captured(dataDir);
        StringBuilder sb = new StringBuilder();
        sb.append("A snapshot only carries the reserve you were standing on. To play\n")
          .append("the others offline, each one has to be visited online and kept -\n")
          .append("and that stops being possible on 11 November 2026.\n\n");
        for (int i = 0; i < Reserves.count(); i++) {
            String s = have.get(Integer.valueOf(i));
            sb.append(s != null ? "  [kept] " : "  [    ] ")
              .append(String.format("%-20s", Reserves.RESERVE_NAMES[i]))
              .append(s == null ? "not captured" : s).append('\n');
        }
        sb.append('\n').append(have.size()).append(" of ").append(Reserves.count())
          .append(" reserves kept.\n\n")
          .append("\"Capture current\" files whatever reserve the game last downloaded:\n")
          .append("play online, travel there, quit, press it. That always works.\n\n")
          .append("\"Harvest all\" drives the game itself, once per reserve. It needs the\n")
          .append("hosts redirect OFF and takes a few minutes per reserve.");

        Object[] choices = { "Capture current", "Harvest all...", "Mirror artwork...", "Close" };
        int c = JOptionPane.showOptionDialog(this, sb.toString(), "Reserves",
                JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null,
                choices, choices[3]);
        if (c == 0) captureReserve();
        else if (c == 1) harvestAll();
        else if (c == 2) mirrorAssets();
    }

    private void captureReserve() {
        File exe = new File(gamePath.getText().trim());
        File gameDir = exe.isFile() ? exe.getParentFile() : new File(baseDir, "../game");
        try {
            String r = Harvest.captureCurrent(gameDir, dataDir);
            appendLog("reserve kept: " + r);
            info("Kept.\n\n" + r + "\n\nPick that reserve in \"Start on\" and press"
                    + " Apply, and it will bring its animals with it.");
        } catch (IOException e) {
            warn("Could not capture a reserve.\n\n" + e.getMessage());
        }
        refreshAll();
    }

    /** Drive the game once per reserve. Needs the real servers. */
    private void harvestAll() {
        File exe = new File(gamePath.getText().trim());
        if (!exe.isFile()) { warn("theHunter.exe not found:\n" + exe); return; }
        if (Setup.hostsActive()) {
            warn("Harvesting needs the REAL servers, and your hosts file is still\n"
                    + "redirecting them to this PC.\n\n"
                    + "Press \"Undo setup\" first, and \"Set up this PC\" afterwards.");
            return;
        }
        if (server.isRunning()) {
            warn("Stop the offline server first - the game must reach the real\n"
                    + "servers for this, not ours.");
            return;
        }
        int go = JOptionPane.showConfirmDialog(this,
                "This will launch theHunter up to " + Reserves.count() + " times, once per\n"
                        + "reserve, and close it each time. Allow several minutes per reserve.\n\n"
                        + "It deletes the game's cached json_*.json before each run so the\n"
                        + "download is fresh - the game rebuilds them, nothing is lost.\n\n"
                        + "It drives the client's own auto_connect, which has not been\n"
                        + "verified against the live API. If a reserve times out, travel\n"
                        + "there yourself and use \"Capture current\" instead.\n\n"
                        + "Start?",
                "Harvest all reserves", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (go != JOptionPane.YES_OPTION) return;

        final int[] all = new int[Reserves.count()];
        for (int i = 0; i < all.length; i++) all[i] = i;
        final boolean[] cancel = { false };
        new Thread(() -> {
            int n = Harvest.runAll(exe, dataDir, all, 240, new Harvest.Progress() {
                @Override public void onStep(String line) {
                    SwingUtilities.invokeLater(() -> appendLog(line));
                }
                @Override public boolean cancelled() { return cancel[0]; }
            });
            final int done = n;
            SwingUtilities.invokeLater(() -> {
                info("Harvest finished: " + done + " reserve" + (done == 1 ? "" : "s")
                        + " kept.\n\nPut the hosts entries back when you are done"
                        + " (\"Set up this PC\").");
                refreshAll();
            });
        }, "reserve-harvest").start();
        appendLog("harvest started - watch this log; close the tool to abort");
    }

    /** Download the artwork and localization that only exist on the CDN. */
    private void mirrorAssets() {
        File exe = new File(gamePath.getText().trim());
        File gameDir = exe.isFile() ? exe.getParentFile() : new File(baseDir, "../game");
        new Thread(() -> {
            try {
                Preservation.prepare(baseDir,gameDir);
                String script=new File(baseDir,"scripts/preserve_assets.ps1").getAbsolutePath();
                File shellSetting=new File(dataDir,"powershell.path");
                String shell=shellSetting.isFile()?new String(Files.readAllBytes(shellSetting.toPath()),StandardCharsets.UTF_8).trim():"pwsh.exe";
                Process process;
                try { process=new ProcessBuilder(shell,"-NoProfile","-File",script).directory(baseDir).redirectErrorStream(true).start(); }
                catch(IOException noPowerShell7) { process=new ProcessBuilder("powershell.exe","-NoProfile","-File",script).directory(baseDir).redirectErrorStream(true).start(); }
                try(java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
                    String line;while((line=reader.readLine())!=null){final String message=line;SwingUtilities.invokeLater(()->appendLog(message));}
                }
                int result=process.waitFor();
                SwingUtilities.invokeLater(()->info("Asset preservation finished (exit "+result+").\n"
                        + "See data\\preservation\\asset-manifest.json for verified files and failures.\n"
                        + "Hosts redirects were left unchanged. Re-run to discover downloaded CSS dependencies."));
            }catch(Exception e){SwingUtilities.invokeLater(()->warn("Asset preservation failed: "+e.getMessage()));}
        }, "asset-mirror").start();
        appendLog("Preparing asset inventory and hashed backups, then downloading through public DNS...");
    }

    /** List what is in mods\, whether it is on, and offer to open the folder. */
    private void showMods() {
        File modsDir = new File(baseDir, "mods");
        List<Mods.Mod> mods = Mods.discover(modsDir);
        StringBuilder sb = new StringBuilder();
        if (mods.isEmpty()) {
            sb.append("No mods in ").append(modsDir.getName()).append("\\ yet.\n\n")
              .append("A mod is a folder with a mod.json in it. Two examples ship\n")
              .append("with the toolkit - copy one and edit it.");
        } else {
            sb.append("Mods in ").append(modsDir.getName()).append("\\   (edit mod.json to turn one on or off)\n\n");
            for (Mods.Mod m : mods) {
                sb.append("  ").append(m).append('\n');
                if (!m.description.isEmpty()) sb.append("        ").append(m.description).append('\n');
            }
            sb.append("\nThey are applied every time you press \"Apply to profile\",\n")
              .append("on top of the unlock options and never to your captured original.");
        }
        Object[] choices = { "Preview current profile", "Open mods folder", "Close" };
        JTextArea text = new JTextArea(sb.toString(), 18, 80);
        text.setEditable(false);
        text.setCaretPosition(0);
        int c = JOptionPane.showOptionDialog(this, new JScrollPane(text), "Mods",
                JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null,
                choices, choices[0]);
        if (c == 0) previewProfile();
        if (c == 1) openFolder(modsDir);
    }

    private String populatedList() {
        if (populated.isEmpty()) return "This snapshot lists no populations at all.";
        StringBuilder sb = new StringBuilder("This one covers: ");
        boolean first = true;
        for (Integer r : populated) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(Reserves.RESERVE_NAMES[r.intValue()]);
        }
        return sb.append('.').toString();
    }

    /** Joining another PC needs its address and account; hosting needs neither. */
    private void syncLanFields() {
        boolean joining = lanRole.getSelectedIndex() == 1;
        lanHostUser.setEnabled(joining);
        lanIp.setToolTipText(joining ? "the host PC's LAN address"
                                     : "this PC's LAN address, for the other player to use");
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** The blocking checks that are currently failing, or null when all pass. */
    private String blockingProblems() {
        StringBuilder sb = new StringBuilder();
        for (Setup.Check c : Setup.checkAll(baseDir, new File(gamePath.getText().trim()),
                server.isRunning())) {
            if (!c.ok && c.blocking && !c.name.equals("Ports 80 and 443")) {
                sb.append("  - ").append(c.name).append(": ").append(c.detail).append('\n');
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private void openFolder(File dir) {
        try {
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            new ProcessBuilder("explorer.exe", dir == null ? baseDir.getAbsolutePath()
                    : dir.getAbsolutePath()).start();
        } catch (IOException ignore) { }
    }

    private void warn(String msg) {
        JOptionPane.showMessageDialog(this, msg, "theHunter Offline", JOptionPane.WARNING_MESSAGE);
    }

    private void info(String msg) {
        JOptionPane.showMessageDialog(this, msg, "theHunter Offline", JOptionPane.INFORMATION_MESSAGE);
    }

    // ----------------------------------------------------------------- test

    /** --test-json file : parse + rewrite + reparse a JSON file, print stats. */
    private static int testJson(String[] args) throws IOException {
        File f = new File(args.length > 1 ? args[1] : "data/" + EmuServer.SNAPSHOT);
        String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        Object a = Json.parse(src);
        String rewritten = Json.write(a, 1);
        Object b = Json.parse(rewritten);
        System.out.println("parsed bytes   : " + src.length());
        System.out.println("rewritten bytes: " + rewritten.length());
        String canonicalA = Json.write(a, 0);
        String canonicalB = Json.write(b, 0);
        System.out.println("canonical equal: " + canonicalA.equals(canonicalB));
        return canonicalA.equals(canonicalB) ? 0 : 2;
    }
}
