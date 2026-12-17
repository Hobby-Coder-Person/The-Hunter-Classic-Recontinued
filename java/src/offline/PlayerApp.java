package offline;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The window a player sees: one status line, one Play button, and the three
 * choices that matter (who, where, how unlocked). Everything else - hosts
 * entries, certificates, the emulator, Steam - is done for them when they
 * press Play, with plain-language explanations when something needs them.
 *
 * The original all-in-one window is still here as "Advanced tools", sharing
 * this window's emulator, for preservation and protocol work.
 */
final class PlayerApp extends JFrame {

    private final File base;
    private final File dataDir;
    private final EmuServer server;
    private final Settings settings;

    /** Recent emulator log lines, for the problem report. */
    private final Deque<String> recentLog = new ArrayDeque<String>();
    private String lastFailure;

    private final EmuServer.Listener logListener = line -> {
        synchronized (recentLog) {
            recentLog.addLast(line);
            while (recentLog.size() > 200) recentLog.removeFirst();
        }
    };

    private volatile State state;
    private volatile boolean busy;
    private volatile boolean hunting;

    // widgets
    private final StatusDot dot = new StatusDot();
    private final JLabel statusTitle = new JLabel(" ");
    private final JLabel statusDetail = new JLabel(" ");
    private final JButton statusAction = new JButton();
    private final JLabel hunterLabel = new JLabel(" ");
    private final JComboBox<String> reserveBox = new JComboBox<String>();
    private final JRadioButton rbUnlocked = new JRadioButton("Everything unlocked");
    private final JRadioButton rbAsIs = new JRadioButton("Exactly as saved");
    private final JLabel huntLabel = new JLabel(" ");
    private final JLabel graphicsLabel = new JLabel(" ");
    private final JLabel modsLabel = new JLabel(" ");
    private final BigButton play = new BigButton("Play offline");
    private final JLabel playHint = new JLabel(" ");
    private final JPanel banner = new JPanel(new BorderLayout(12, 0));
    private final JLabel bannerText = new JLabel();
    private final JButton bannerButton = new JButton("Save my account...");
    private Runnable statusFix;
    private boolean updatingWidgets;

    /** Everything the window needs to know, gathered off the UI thread. */
    static final class State {
        boolean certs, caTrusted, portsFree, steam, gameRunning, servable;
        HostsFile.Mode hosts = HostsFile.Mode.OFF;
        String portHolder;
        File exe;
        List<Profiles.Profile> profiles = new ArrayList<Profiles.Profile>();
        Profiles.Profile active;
        Set<Integer> worlds = new HashSet<Integer>();
        int profileReserve = -1;
        int modsOn, modsTotal, modsBroken;
        String modClash;
        int accountsSaved;

        boolean setUp() {
            return certs && caTrusted && (hosts == HostsFile.Mode.OFFLINE || hosts == HostsFile.Mode.LOCAL);
        }
    }

    PlayerApp(File base) {
        super(Brand.NAME);
        this.base = base;
        this.dataDir = new File(base, "data");
        this.server = new EmuServer(base, new File(base, "logs/requests.log"));
        this.settings = Settings.load(dataDir);
        server.setListener(logListener);
        server.setResume(settings.bool("resume", true));

        setIconImages(Brand.windowIcons());
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { quit(); }
        });

        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Color.WHITE);
        root.add(header(), BorderLayout.NORTH);
        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBorder(BorderFactory.createEmptyBorder(14, 22, 8, 22));
        body.add(statusCard());
        body.add(Box.createVerticalStrut(14));
        body.add(choices());
        body.add(Box.createVerticalStrut(16));
        body.add(playArea());
        body.add(Box.createVerticalStrut(14));
        body.add(bannerArea());
        root.add(body, BorderLayout.CENTER);
        root.add(footer(), BorderLayout.SOUTH);
        setContentPane(root);

        pack();
        setMinimumSize(new Dimension(640, getHeight()));
        setSize(new Dimension(Math.max(700, getWidth()), getHeight()));
        setLocationRelativeTo(null);
        showChecking();
        refresh();
    }

    // ================================================================ layout

    private JComponent header() {
        JPanel h = new JPanel(new BorderLayout(14, 0));
        h.setBackground(Brand.FOREST);
        h.setBorder(BorderFactory.createEmptyBorder(14, 20, 14, 20));
        JLabel icon = new JLabel(new javax.swing.ImageIcon(Brand.icon(44)));
        h.add(icon, BorderLayout.WEST);
        JPanel text = new JPanel();
        text.setOpaque(false);
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("theHunter Classic - Offline");
        title.setFont(Brand.font(21f, java.awt.Font.BOLD));
        title.setForeground(Color.WHITE);
        JLabel sub = new JLabel("Play theHunter Classic on this PC, without the online servers.");
        sub.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        sub.setForeground(Brand.CREAM);
        text.add(title);
        text.add(sub);
        h.add(text, BorderLayout.CENTER);
        JButton help = linkButton("Help", Brand.CREAM);
        help.addActionListener(e -> showHelp());
        h.add(help, BorderLayout.EAST);
        return h;
    }

    private JComponent statusCard() {
        JPanel card = new JPanel(new BorderLayout(12, 0));
        card.setBackground(new Color(0xF6, 0xF7, 0xF4));
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(0xDD, 0xDF, 0xD8)),
                BorderFactory.createEmptyBorder(12, 14, 12, 14)));
        card.add(dot, BorderLayout.WEST);
        JPanel text = new JPanel();
        text.setOpaque(false);
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        statusTitle.setFont(Brand.font(16f, java.awt.Font.BOLD));
        statusDetail.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        statusDetail.setForeground(Brand.MUTED);
        text.add(statusTitle);
        text.add(Box.createVerticalStrut(2));
        text.add(statusDetail);
        card.add(text, BorderLayout.CENTER);
        statusAction.setFont(Brand.font(13f, java.awt.Font.BOLD));
        statusAction.addActionListener(e -> { if (statusFix != null) statusFix.run(); });
        JPanel right = new JPanel(new GridBagLayout());
        right.setOpaque(false);
        right.add(statusAction);
        card.add(right, BorderLayout.EAST);
        card.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, card.getPreferredSize().height + 20));
        return card;
    }

    private JComponent choices() {
        JPanel p = new JPanel(new GridBagLayout());
        p.setOpaque(false);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);

        hunterLabel.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        JButton changeHunter = new JButton("Change...");
        changeHunter.addActionListener(e -> chooseProfile());
        addRow(p, 0, "Hunter", hunterLabel, changeHunter,
                "The hunter you play as: the starter hunter that comes with the game, or an account you saved.");

        reserveBox.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        reserveBox.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                                    boolean selected, boolean focus) {
                Component c = super.getListCellRendererComponent(list, value, index, selected, focus);
                if (!selected && String.valueOf(value).contains("no animals")) c.setForeground(Brand.MUTED);
                return c;
            }
        });
        reserveBox.addActionListener(e -> reserveChosen());
        addRow(p, 1, "Reserve", reserveBox, null,
                "Where you start. Reserves marked \"no animals saved\" load, but nothing lives there.");

        ButtonGroup g = new ButtonGroup();
        g.add(rbUnlocked);
        g.add(rbAsIs);
        for (JRadioButton rb : new JRadioButton[] { rbUnlocked, rbAsIs }) {
            rb.setOpaque(false);
            rb.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
            rb.addActionListener(e -> presetChosen());
        }
        rbUnlocked.setToolTipText("Lots of money, every species licence, all boost packs and plenty of ammo."
                + " Skills and weapon experience stay as they are.");
        rbAsIs.setToolTipText("Your hunter exactly as it was saved, with nothing added.");
        JPanel presets = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        presets.setOpaque(false);
        presets.add(rbUnlocked);
        presets.add(Box.createHorizontalStrut(14));
        presets.add(rbAsIs);
        JButton customise = new JButton("Customise...");
        customise.addActionListener(e -> customise());
        addRow(p, 2, "Gear", presets, customise, null);

        modsLabel.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        JButton mods = new JButton("Choose...");
        mods.addActionListener(e -> chooseMods());
        addRow(p, 3, "Mods", modsLabel, mods, "Optional changes such as more animals or quieter footsteps.");

        huntLabel.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        JButton hunt = new JButton("Change...");
        hunt.addActionListener(e -> huntOptions());
        addRow(p, 4, "Hunt", huntLabel, hunt, "Time of day, weather, how far away animals appear, and where you start.");

        graphicsLabel.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        JButton gfx = new JButton("Change...");
        gfx.addActionListener(e -> graphicsOptions());
        addRow(p, 5, "Graphics", graphicsLabel, gfx, "Resolution, window or fullscreen, and picture quality.");

        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, p.getPreferredSize().height));
        return p;
    }

    private void addRow(JPanel p, int row, String label, JComponent middle, JComponent right, String tip) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridy = row;
        c.insets = new Insets(5, 0, 5, 12);
        c.anchor = GridBagConstraints.WEST;
        c.gridx = 0;
        JLabel l = new JLabel(label);
        l.setFont(Brand.font(13.5f, java.awt.Font.BOLD));
        l.setForeground(Brand.MUTED);
        l.setPreferredSize(new Dimension(70, l.getPreferredSize().height));
        p.add(l, c);
        c.gridx = 1;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        p.add(middle, c);
        c.gridx = 2;
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        c.insets = new Insets(5, 0, 5, 0);
        if (right != null) p.add(right, c);
        if (tip != null) {
            l.setToolTipText(tip);
            middle.setToolTipText(tip);
        }
        l.setLabelFor(middle);
    }

    private JComponent playArea() {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        play.setAlignmentX(Component.CENTER_ALIGNMENT);
        play.addActionListener(e -> play());
        play.getAccessibleContext().setAccessibleName("Play theHunter offline");
        playHint.setAlignmentX(Component.CENTER_ALIGNMENT);
        playHint.setFont(Brand.font(12.5f, java.awt.Font.PLAIN));
        playHint.setForeground(Brand.MUTED);
        p.add(play);
        p.add(Box.createVerticalStrut(8));
        p.add(playHint);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, p.getPreferredSize().height));
        return p;
    }

    private JComponent bannerArea() {
        banner.setBackground(new Color(0xFF, 0xF4, 0xE0));
        banner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 4, 0, 0, Brand.AMBER),
                BorderFactory.createEmptyBorder(10, 12, 10, 12)));
        bannerText.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        banner.add(bannerText, BorderLayout.CENTER);
        bannerButton.addActionListener(e -> openCaptureWizard());
        JPanel right = new JPanel(new GridBagLayout());
        right.setOpaque(false);
        right.add(bannerButton);
        banner.add(right, BorderLayout.EAST);
        banner.setAlignmentX(Component.LEFT_ALIGNMENT);
        banner.setVisible(Brand.daysUntilShutdown() >= 0);
        banner.setMaximumSize(new Dimension(Integer.MAX_VALUE, 90));
        return banner;
    }

    private JComponent footer() {
        JPanel f = new JPanel(new BorderLayout());
        f.setBackground(new Color(0xF2, 0xF3, 0xF0));
        f.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, new Color(0xDD, 0xDF, 0xD8)),
                BorderFactory.createEmptyBorder(6, 14, 6, 14)));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        left.setOpaque(false);
        JButton online = linkButton("Play online again (undo setup)", Brand.BLUE);
        online.addActionListener(e -> undoSetup());
        JButton report = linkButton("Problem report", Brand.BLUE);
        report.addActionListener(e -> problemReport());
        JButton more = linkButton("More...", Brand.BLUE);
        more.addActionListener(e -> moreMenu().show(more, 0, -moreMenu().getPreferredSize().height));
        left.add(online);
        left.add(sep());
        left.add(report);
        left.add(sep());
        left.add(more);
        f.add(left, BorderLayout.WEST);
        JLabel version = new JLabel("v" + Brand.VERSION);
        version.setForeground(Brand.MUTED);
        version.setFont(Brand.font(11.5f, java.awt.Font.PLAIN));
        f.add(version, BorderLayout.EAST);
        return f;
    }

    private static JLabel sep() {
        JLabel l = new JLabel("·");
        l.setForeground(Brand.MUTED);
        return l;
    }

    private static JButton linkButton(String text, Color color) {
        JButton b = new JButton(text);
        b.setFont(Brand.font(12.5f, java.awt.Font.PLAIN));
        b.setForeground(color);
        b.setBorderPainted(false);
        b.setContentAreaFilled(false);
        b.setFocusPainted(true);
        b.setOpaque(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setMargin(new Insets(2, 4, 2, 4));
        return b;
    }

    // ================================================================ state

    private void showChecking() {
        setStatus(Brand.MUTED, "Checking this PC...", "This takes a second or two.", null, null);
        play.setEnabled(false);
    }

    /** Re-read everything in the background, then repaint. */
    void refresh() {
        new Thread(() -> {
            State s = gather();
            SwingUtilities.invokeLater(() -> apply(s));
        }, "player-refresh").start();
    }

    private State gather() {
        State s = new State();
        File certs = new File(base, "certs");
        s.certs = CertGen.present(certs);
        s.caTrusted = s.certs && SystemSetup.caTrusted(new File(certs, "ca.crt"));
        s.hosts = HostsFile.current();
        s.portsFree = server.isRunning() || Setup.portsFree();
        if (!s.portsFree) s.portHolder = Setup.whoHasPort(Setup.portFree(80) ? 443 : 80);
        String saved = settings.get("gameExe", null);
        s.exe = saved != null && new File(saved).isFile() ? new File(saved) : Setup.findGameExe(base);
        s.steam = Setup.steamRunning();
        s.gameRunning = GameLauncher.gameRunning();
        s.profiles = Profiles.list(dataDir, s.exe == null ? null : s.exe.getParentFile());
        s.active = Profiles.active(dataDir, s.profiles);
        s.servable = Profiles.anyServable(dataDir);
        for (Profiles.Profile p : s.profiles) if (!p.starter) s.accountsSaved++;
        s.worlds.addAll(Harvest.captured(dataDir).keySet());
        File orig = new File(dataDir, EmuServer.SNAPSHOT + ".orig");
        File profileFile = orig.isFile() ? orig : s.profiles.isEmpty() ? null : s.profiles.get(0).file;
        if (profileFile != null) {
            s.worlds.addAll(Reserves.populatedReserves(profileFile));
            s.profileReserve = Reserves.reserveOf(profileFile);
        }
        List<Mods.Mod> mods = Mods.discover(new File(base, "mods"));
        for (Mods.Mod m : mods) {
            s.modsTotal++;
            if (m.enabled) s.modsOn++;
            if (m.error != null) s.modsBroken++;
        }
        for (int i = 0; i < mods.size() && s.modClash == null; i++) {
            for (int j = i + 1; j < mods.size(); j++) {
                if (mods.get(i).enabled && mods.get(j).enabled && conflicting(mods.get(i), mods.get(j))) {
                    s.modClash = "“" + mods.get(i).name + "” and “" + mods.get(j).name + "”";
                    break;
                }
            }
        }
        return s;
    }

    private void apply(State s) {
        state = s;
        updatingWidgets = true;
        try {
            // Hunter
            String who;
            if (s.active != null) {
                who = "<html><b>" + esc(s.active.name) + "</b> &nbsp;<font color='#5f6368'>"
                        + esc(s.active.detail) + "</font></html>";
            } else if (s.servable) {
                File orig = new File(dataDir, EmuServer.SNAPSHOT + ".orig");
                String h = Profiles.handleOf(orig.isFile() ? orig : new File(dataDir, EmuServer.SNAPSHOT));
                who = "<html><b>" + esc(h == null ? "Custom profile" : h)
                        + "</b> &nbsp;<font color='#5f6368'>a profile you added yourself</font></html>";
            } else if (!s.profiles.isEmpty()) {
                who = "<html><b>" + esc(s.profiles.get(0).name) + "</b> &nbsp;<font color='#5f6368'>"
                        + esc(s.profiles.get(0).detail) + "</font></html>";
            } else {
                who = "<html><font color='#b00020'>No hunter found</font></html>";
            }
            hunterLabel.setText(who);

            // Reserves
            int chosen = settings.reserve();
            if (chosen < 0) chosen = currentServedReserve(s);
            reserveBox.removeAllItems();
            for (int i = 0; i < Reserves.count(); i++) {
                reserveBox.addItem(Reserves.RESERVE_NAMES[i]
                        + (s.worlds.contains(i) ? "" : "   (no animals saved)"));
            }
            if (chosen >= 0) reserveBox.setSelectedIndex(chosen);

            rbUnlocked.setSelected(settings.unlocked());
            rbAsIs.setSelected(!settings.unlocked());
            huntLabel.setText(huntSummary());
            graphicsLabel.setText(GfxOptions.summary(settings));
            modsLabel.setText(s.modsTotal == 0 ? "None installed"
                    : s.modsOn + " of " + s.modsTotal + " turned on"
                      + (s.modsBroken > 0 ? "  (" + s.modsBroken + " with a problem)" : ""));
        } finally {
            updatingWidgets = false;
        }
        updateBanner(s);
        updateStatus(s);
    }

    /** The reserve the served profile currently starts on, or the profile's own. */
    private int currentServedReserve(State s) {
        File served = new File(dataDir, EmuServer.SNAPSHOT);
        int r = served.isFile() ? Reserves.reserveOf(served) : -1;
        return r >= 0 ? r : s.profileReserve;
    }

    private void updateStatus(State s) {
        playHint.setText(" ");
        if (hunting) {
            setStatus(Brand.GREEN, "theHunter is running",
                    "Keep this window open while you play. You can minimise it.", null, null);
            play.setEnabled(false);
            playHint.setText("Progress is not saved between hunts yet - only where you were standing.");
            return;
        }
        play.setEnabled(!busy);
        if (s.exe == null) {
            setStatus(Brand.RED, "Can't find theHunter on this PC",
                    "Install theHunter Classic from Steam, or show this app where theHunter.exe is.",
                    "Find theHunter.exe...", this::pickGame);
            play.setEnabled(false);
        } else if (!s.servable && s.profiles.isEmpty()) {
            setStatus(Brand.RED, "No hunter profile found",
                    "In Steam, right-click theHunter Classic > Properties > Installed Files > Verify integrity.",
                    "Check again", this::refresh);
            play.setEnabled(false);
        } else if (s.gameRunning) {
            setStatus(Brand.BLUE, "theHunter is already open",
                    "Close the game first if you want to start it offline from here.", "Check again", this::refresh);
            play.setEnabled(false);
        } else if (s.hosts == HostsFile.Mode.LIVE) {
            setStatus(Brand.AMBER, "This PC is still in recording mode",
                    "That was for saving your account. Switch back to play offline.",
                    "Switch to offline", () -> runSetup(HostsFile.Mode.OFFLINE, null));
        } else if (!s.setUp()) {
            setStatus(Brand.AMBER, "One-time setup needed",
                    "This PC needs to send theHunter to this app instead of the closed servers.",
                    "Set up now", () -> runSetup(HostsFile.Mode.OFFLINE, null));
            playHint.setText("Play will do the setup first. Windows will ask for permission once.");
        } else if (s.modClash != null) {
            setStatus(Brand.AMBER, "Two mods can't be used together",
                    esc(s.modClash) + " are both turned on. Turn one of them off.",
                    "Fix mods...", this::chooseMods);
        } else if (!s.portsFree) {
            setStatus(Brand.RED, "Another program is in the way",
                    (s.portHolder == null ? "Something" : esc(s.portHolder))
                            + " is using the network ports this app needs (80 and 443).",
                    "What do I do?", () -> explainPorts(s.portHolder));
            play.setEnabled(false);
        } else if (!s.steam) {
            setStatus(Brand.GREEN, "Ready to play",
                    "Steam isn't open - Play will start it for you (the game needs it to check you own it).",
                    null, null);
        } else {
            setStatus(Brand.GREEN, "Ready to play", "Everything is set up. Pick a reserve and press Play.", null, null);
        }
    }

    private void updateBanner(State s) {
        long days = Brand.daysUntilShutdown();
        if (days < 0) {
            banner.setVisible(false);
            return;
        }
        int reserves = Harvest.captured(dataDir).size();
        String when = days == 0 ? "today" : "in " + days + (days == 1 ? " day" : " days");
        if (s.accountsSaved > 0 && reserves >= Reserves.count()) {
            bannerText.setText("<html><b>Your account and all " + Reserves.count()
                    + " reserves are saved.</b><br>The official servers close " + when
                    + " (11 November 2026). Back up this folder somewhere safe.</html>");
            bannerButton.setText("Open saver...");
        } else {
            bannerText.setText("<html><b>The official servers close " + when + " (11 November 2026).</b><br>"
                    + (s.accountsSaved > 0
                        ? "Your account is saved. " + reserves + " of " + Reserves.count()
                          + " reserves have their animals saved - visit the rest while you can."
                        : "Save your own hunter and the reserves' animals while you still can.")
                    + "</html>");
            bannerButton.setText("Save my account...");
        }
        banner.setVisible(true);
    }

    private void setStatus(Color color, String title, String detail, String action, Runnable fix) {
        dot.setColor(color);
        statusTitle.setText(title);
        statusTitle.setForeground(color.darker());
        statusDetail.setText("<html>" + detail + "</html>");
        statusFix = fix;
        statusAction.setVisible(action != null);
        if (action != null) statusAction.setText(action);
        statusAction.setEnabled(!busy || action == null);
    }

    private void setBusy(boolean b, String title, String detail) {
        busy = b;
        if (b) {
            setStatus(Brand.BLUE, title, detail, null, null);
            play.setEnabled(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        } else {
            setCursor(Cursor.getDefaultCursor());
            refresh();
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ============================================================== choices

    private void reserveChosen() {
        if (updatingWidgets || reserveBox.getSelectedIndex() < 0) return;
        settings.set("reserve", reserveBox.getSelectedIndex());
        saveSettings();
        State s = state;
        if (s != null && !s.worlds.contains(reserveBox.getSelectedIndex())) {
            playHint.setText("No animals were saved for this reserve, so it will be empty.");
        } else {
            playHint.setText(" ");
        }
    }

    private void presetChosen() {
        if (updatingWidgets) return;
        settings.set(Settings.PRESET, rbAsIs.isSelected() ? Settings.PRESET_AS_IS : Settings.PRESET_UNLOCKED);
        saveSettings();
    }

    private void saveSettings() {
        try {
            settings.save();
        } catch (IOException e) {
            warn("Your choices could not be saved:\n" + e.getMessage()
                    + "\n\nIs this folder read-only? Move the app to a folder you own, such as Documents.");
        }
    }

    private void chooseProfile() {
        State s = state;
        if (s == null) return;
        if (s.profiles.isEmpty()) {
            info("There are no hunters to choose from yet.\n\n"
                    + "The starter hunter comes from the game's own files. If it is missing, ask Steam to\n"
                    + "verify theHunter Classic's files. Your own account can be saved with\n"
                    + "\"Save my account\" until 11 November 2026.");
            return;
        }
        JPanel list = new JPanel();
        list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
        ButtonGroup g = new ButtonGroup();
        List<JRadioButton> buttons = new ArrayList<JRadioButton>();
        for (Profiles.Profile p : s.profiles) {
            JRadioButton rb = new JRadioButton("<html><b>" + esc(p.name) + "</b><br><font color='#5f6368'>"
                    + esc(p.detail) + "</font></html>");
            rb.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
            rb.setSelected(s.active != null && s.active.id.equals(p.id));
            g.add(rb);
            buttons.add(rb);
            list.add(rb);
            list.add(Box.createVerticalStrut(6));
        }
        if (s.active == null && !buttons.isEmpty() && !s.servable) buttons.get(0).setSelected(true);
        JLabel note = new JLabel("<html><div style='width:360px'>Switching hunter keeps the old one: it stays in this"
                + " list and can be picked again at any time.</div></html>");
        note.setForeground(Brand.MUTED);
        list.add(note);
        int ok = JOptionPane.showConfirmDialog(this, list, "Choose your hunter",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        for (int i = 0; i < buttons.size(); i++) {
            if (!buttons.get(i).isSelected()) continue;
            Profiles.Profile chosen = s.profiles.get(i);
            if (s.active != null && s.active.id.equals(chosen.id)) return;
            try {
                Profiles.use(dataDir, chosen);
                settings.set("profile", chosen.id);
                // A new hunter starts on their own reserve unless one was picked.
                int own = Reserves.reserveOf(chosen.file);
                if (own >= 0) settings.set("reserve", own);
                saveSettings();
                rebuildProfile(false);
            } catch (IOException e) {
                warn("That hunter could not be selected:\n" + e.getMessage());
            }
            refresh();
            return;
        }
    }

    private void customise() {
        Unlocker.Options o = settings.options();
        Unlocker.Options d = new Unlocker.Options();
        if (!settings.unlocked()) o = d;
        JCheckBox wallet = new JCheckBox("Money", o.wallet);
        JSpinner em = new JSpinner(new SpinnerNumberModel(o.walletEm, 0L, 2_000_000_000L, 1_000_000L));
        JSpinner gm = new JSpinner(new SpinnerNumberModel(o.walletGm, 0L, 2_000_000_000L, 1_000_000L));
        JCheckBox ammo = new JCheckBox("Ammo and consumables, each stack topped up to", o.ammo);
        JSpinner units = new JSpinner(new SpinnerNumberModel(o.ammoUnits, 1L, 9_999L, 1L));
        JCheckBox licences = new JCheckBox("A hunting licence for every species", o.licenses);
        JCheckBox boosts = new JCheckBox("All boost packs", o.boosts);
        JCheckBox membership = new JCheckBox("Full membership (access to every reserve)", o.membership);
        JCheckBox services = new JCheckBox("Unlimited ammo and fuel subscriptions (may not work everywhere)", o.services);

        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 2, 3, 6);
        c.gridx = 0; c.gridy = 0; p.add(wallet, c);
        JPanel money = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        money.add(new JLabel("em$")); money.add(em);
        money.add(new JLabel("  gm$")); money.add(gm);
        c.gridx = 1; p.add(money, c);
        c.gridx = 0; c.gridy = 1; p.add(ammo, c);
        c.gridx = 1; p.add(units, c);
        c.gridwidth = 2; c.gridx = 0;
        c.gridy = 2; p.add(licences, c);
        c.gridy = 3; p.add(boosts, c);
        c.gridy = 4; p.add(membership, c);
        c.gridy = 5; p.add(services, c);
        JLabel note = new JLabel("<html><div style='width:420px'>Skills and weapon experience always stay exactly as"
                + " earned - they are the hunting itself, not a purchase.</div></html>");
        note.setForeground(Brand.MUTED);
        c.gridy = 6; c.insets = new Insets(10, 2, 0, 2); p.add(note, c);

        Object[] buttons = { "Save", "Reset to defaults", "Cancel" };
        int r = JOptionPane.showOptionDialog(this, p, "Everything unlocked - customise",
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, buttons, buttons[0]);
        if (r == 2 || r < 0) return;
        Unlocker.Options n = r == 1 ? d : new Unlocker.Options();
        if (r == 0) {
            n.wallet = wallet.isSelected();
            n.walletEm = ((Number) em.getValue()).longValue();
            n.walletGm = ((Number) gm.getValue()).longValue();
            n.ammo = ammo.isSelected();
            n.ammoUnits = ((Number) units.getValue()).longValue();
            n.licenses = licences.isSelected();
            n.boosts = boosts.isSelected();
            n.membership = membership.isSelected();
            n.services = services.isSelected();
        }
        Unlocker.Options current = settings.options();
        n.reserve = current.reserve;
        n.lan = current.lan;
        n.lanHostIp = current.lanHostIp;
        n.lanMaxPlayers = current.lanMaxPlayers;
        n.lanHostUserId = current.lanHostUserId;
        settings.storeOptions(n, false);
        saveSettings();
        refresh();
    }

    private void chooseMods() {
        File modsDir = new File(base, "mods");
        List<Mods.Mod> mods = Mods.discover(modsDir);
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        List<JCheckBox> boxes = new ArrayList<JCheckBox>();
        if (mods.isEmpty()) {
            p.add(new JLabel("No mods are installed. A mod is a folder with a mod.json inside the mods folder."));
        }
        for (Mods.Mod m : mods) {
            String desc = m.error != null ? "<font color='#b00020'>This mod has a problem: " + esc(m.error) + "</font>"
                    : "<font color='#5f6368'>" + esc(m.description) + "</font>";
            JCheckBox cb = new JCheckBox("<html><div style='width:420px'><b>" + esc(m.name) + "</b><br>"
                    + desc + "</div></html>", m.enabled);
            cb.setFont(Brand.font(13f, java.awt.Font.PLAIN));
            cb.setEnabled(m.error == null || m.enabled);
            boxes.add(cb);
            p.add(cb);
            p.add(Box.createVerticalStrut(6));
        }
        // Two mods that declare a conflict cannot both be on: the profile build
        // refuses the pair. Ticking one switches the other off, and says so.
        JLabel clash = new JLabel(" ");
        clash.setForeground(Brand.AMBER);
        clash.setFont(Brand.font(12.5f, java.awt.Font.BOLD));
        for (int i = 0; i < mods.size(); i++) {
            final int me = i;
            boxes.get(i).addActionListener(e -> {
                if (!boxes.get(me).isSelected()) { clash.setText(" "); return; }
                for (int j = 0; j < mods.size(); j++) {
                    if (j != me && boxes.get(j).isSelected() && conflicting(mods.get(me), mods.get(j))) {
                        boxes.get(j).setSelected(false);
                        clash.setText("Turned off \"" + mods.get(j).name + "\" - it can't be used together with \""
                                + mods.get(me).name + "\".");
                    }
                }
            });
        }
        for (int i = 0; i < mods.size(); i++) {
            for (int j = i + 1; j < mods.size(); j++) {
                if (boxes.get(i).isSelected() && boxes.get(j).isSelected() && conflicting(mods.get(i), mods.get(j))) {
                    clash.setText("\"" + mods.get(i).name + "\" and \"" + mods.get(j).name
                            + "\" can't both be on - untick one.");
                }
            }
        }
        p.add(clash, 0);
        JScrollPane scroll = new JScrollPane(p);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setPreferredSize(new Dimension(520, Math.min(380, p.getPreferredSize().height + 10)));
        Object[] buttons = { "Save", "Open mods folder", "Cancel" };
        int r = JOptionPane.showOptionDialog(this, scroll, "Mods",
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, buttons, buttons[0]);
        if (r == 1) {
            openFolder(modsDir);
            return;
        }
        if (r != 0) return;
        for (int i = 0; i < mods.size(); i++) {
            for (int j = i + 1; j < mods.size(); j++) {
                if (boxes.get(i).isSelected() && boxes.get(j).isSelected() && conflicting(mods.get(i), mods.get(j))) {
                    warn("\"" + mods.get(i).name + "\" and \"" + mods.get(j).name + "\" can't both be on.\n\n"
                            + "Nothing was saved - open Mods again and untick one of them.");
                    return;
                }
            }
        }
        StringBuilder failed = new StringBuilder();
        for (int i = 0; i < mods.size(); i++) {
            Mods.Mod m = mods.get(i);
            boolean want = boxes.get(i).isSelected();
            if (want == m.enabled) continue;
            try {
                Mods.setEnabled(m.file, want);
            } catch (IOException | RuntimeException e) {
                failed.append("  ").append(m.name).append(": ").append(e.getMessage()).append('\n');
            }
        }
        if (failed.length() > 0) warn("Some mods could not be changed:\n\n" + failed);
        refresh();
    }

    private static boolean conflicting(Mods.Mod a, Mods.Mod b) {
        return a.conflicts.contains(b.id) || b.conflicts.contains(a.id);
    }

    // ============================================================ hunt / gfx

    private static final String[] TIME_NAMES = { "As I left it last time", "Dawn (05:30)", "Morning (09:00)",
            "Midday (12:00)", "Afternoon (15:00)", "Dusk (19:30)", "Night (23:00)" };
    private static final int[] TIME_MINUTES = { -1, 330, 540, 720, 900, 1170, 1380 };

    private String huntSummary() {
        long t = settings.number("hunt.time", -1);
        String time = "as you left it";
        for (int i = 1; i < TIME_MINUTES.length; i++) if (TIME_MINUTES[i] == t) time = TIME_NAMES[i].toLowerCase();
        if (t >= 0 && time.equals("as you left it")) time = String.format("%02d:%02d", t / 60, t % 60);
        String weather = settings.number("hunt.weather", -1) == 0 ? ", clear skies" : "";
        String where = settings.bool("resume", true) ? "" : ", from the lodge";
        int spawn = (int) GfxOptions.clamp(settings.number("hunt.spawnDist", 0), 0, 2);
        return "Start " + time + weather + where
                + (spawn > 0 ? ", animals within " + (spawn == 1 ? "250" : "300") + " m" : "");
    }

    private void huntOptions() {
        JComboBox<String> time = new JComboBox<String>(TIME_NAMES);
        long t = settings.number("hunt.time", -1);
        time.setSelectedIndex(0);
        for (int i = 0; i < TIME_MINUTES.length; i++) if (TIME_MINUTES[i] == t) time.setSelectedIndex(i);
        JComboBox<String> weather = new JComboBox<String>(new String[] { "As I left it last time", "Clear skies" });
        weather.setSelectedIndex(settings.number("hunt.weather", -1) == 0 ? 1 : 0);
        JComboBox<String> spawn = new JComboBox<String>(GfxOptions.SPAWN);
        spawn.setSelectedIndex((int) GfxOptions.clamp(settings.number("hunt.spawnDist", 0), 0, 2));
        JCheckBox resume = new JCheckBox("Start where I was standing when I last quit", settings.bool("resume", true));

        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(4, 2, 4, 8);
        int row = 0;
        for (Object[] r : new Object[][] { { "Time of day", time }, { "Weather", weather },
                { "Animals appear within", spawn } }) {
            c.gridx = 0; c.gridy = row; p.add(new JLabel((String) r[0]), c);
            c.gridx = 1; p.add((JComponent) r[1], c);
            row++;
        }
        c.gridx = 0; c.gridy = row++; c.gridwidth = 2; p.add(resume, c);
        JLabel note = new JLabel("<html><div style='width:420px'>A wider radius lets the game place animals farther"
                + " from you, so more of the reserve's animals are around at once. It uses a little more CPU."
                + " The game's own default is 200 m.<br><br>Time and weather apply when the hunt starts; the day"
                + " and the weather then carry on changing as usual.</div></html>");
        note.setForeground(Brand.MUTED);
        c.gridy = row; c.insets = new Insets(10, 2, 0, 2); p.add(note, c);
        int r = JOptionPane.showConfirmDialog(this, p, "Hunt options", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION) return;
        settings.set("hunt.time", TIME_MINUTES[time.getSelectedIndex()]);
        settings.set("hunt.weather", weather.getSelectedIndex() == 1 ? 0 : -1);
        settings.set("hunt.spawnDist", spawn.getSelectedIndex());
        settings.set("resume", resume.isSelected());
        saveSettings();
        server.setResume(resume.isSelected());
        huntLabel.setText(huntSummary());
    }

    private void graphicsOptions() {
        State s = state;
        GfxOptions.Current now = GfxOptions.current(s == null || s.exe == null ? null : s.exe.getParentFile());
        boolean custom = settings.bool("gfx.custom", false);
        JRadioButton own = new JRadioButton("Use the game's own settings (change them in the game's options)", !custom);
        JRadioButton mine = new JRadioButton("Use these settings every time I press Play:", custom);
        ButtonGroup g = new ButtonGroup();
        g.add(own);
        g.add(mine);

        // Resolutions this monitor offers, largest first, plus whatever is saved.
        java.util.TreeSet<String> sizes = new java.util.TreeSet<String>((a, b) -> {
            String[] x = a.split("×"), y = b.split("×");
            int d = Integer.parseInt(y[0]) * Integer.parseInt(y[1]) - Integer.parseInt(x[0]) * Integer.parseInt(x[1]);
            return d != 0 ? d : a.compareTo(b);
        });
        try {
            for (java.awt.DisplayMode m : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDisplayModes()) {
                if (m.getWidth() >= 1024 && m.getHeight() >= 600) sizes.add(m.getWidth() + "×" + m.getHeight());
            }
        } catch (RuntimeException headless) { }
        long w = settings.number("gfx.width", now.width == null ? 1920 : now.width);
        long h = settings.number("gfx.height", now.height == null ? 1080 : now.height);
        sizes.add(w + "×" + h);
        JComboBox<String> size = new JComboBox<String>(sizes.toArray(new String[0]));
        size.setSelectedItem(w + "×" + h);
        JComboBox<String> mode = new JComboBox<String>(new String[] { "In a window", "Fullscreen" });
        mode.setSelectedIndex(settings.bool("gfx.fullscreen", now.fullscreen != null && now.fullscreen) ? 1 : 0);
        JComboBox<String> texture = new JComboBox<String>(GfxOptions.QUALITY);
        JComboBox<String> shadow = new JComboBox<String>(GfxOptions.QUALITY);
        JComboBox<String> scene = new JComboBox<String>(GfxOptions.QUALITY);
        texture.setSelectedIndex((int) GfxOptions.clamp(settings.number("gfx.texture", now.texture == null ? 2 : now.texture), 0, 2));
        shadow.setSelectedIndex((int) GfxOptions.clamp(settings.number("gfx.shadow", now.shadow == null ? 2 : now.shadow), 0, 2));
        scene.setSelectedIndex((int) GfxOptions.clamp(settings.number("gfx.scene", now.scene == null ? 2 : now.scene), 0, 2));
        JComboBox<String> aniso = new JComboBox<String>(GfxOptions.ANISO);
        aniso.setSelectedIndex((int) GfxOptions.clamp(settings.number("gfx.aniso", 5), 0, 5));
        JComboBox<String> msaa = new JComboBox<String>(new String[] { "Off", "x2", "x4", "x8" });
        long ms = settings.number("gfx.msaa", now.msaa == null ? 0 : now.msaa);
        msaa.setSelectedIndex(ms == 8 ? 3 : ms == 4 ? 2 : ms == 2 ? 1 : 0);
        JCheckBox vsync = new JCheckBox("V-sync (no tearing; caps the frame rate)",
                settings.bool("gfx.vsync", now.vsync == null || now.vsync));
        JComboBox<String> preset = new JComboBox<String>(new String[] { "Choose a preset...", "Low (old PCs)",
                "Medium", "High", "Ultra (high + sharpest textures + anti-aliasing)" });
        preset.addActionListener(e -> {
            int i = preset.getSelectedIndex();
            if (i <= 0) return;
            int q = Math.min(i - 1, 2);
            texture.setSelectedIndex(q);
            shadow.setSelectedIndex(q);
            scene.setSelectedIndex(q);
            aniso.setSelectedIndex(new int[] { 0, 3, 4, 5 }[i - 1]);
            msaa.setSelectedIndex(i == 4 ? 2 : 0);
            mine.setSelected(true);
        });

        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 2, 3, 8);
        c.gridwidth = 2;
        c.gridy = 0; p.add(own, c);
        c.gridy = 1; p.add(mine, c);
        c.gridwidth = 1;
        int row = 2;
        for (Object[] r : new Object[][] { { "Preset", preset }, { "Window", mode }, { "Resolution", size },
                { "Texture quality", texture }, { "Shadow quality", shadow }, { "Scene detail (trees, grass)", scene },
                { "Texture sharpness (anisotropic)", aniso }, { "Anti-aliasing (MSAA)", msaa } }) {
            c.gridx = 0; c.gridy = row; c.insets = new Insets(3, 24, 3, 8); p.add(new JLabel((String) r[0]), c);
            c.gridx = 1; c.insets = new Insets(3, 2, 3, 8); p.add((JComponent) r[1], c);
            row++;
        }
        c.gridx = 0; c.gridy = row++; c.gridwidth = 2; c.insets = new Insets(3, 20, 3, 8); p.add(vsync, c);
        String started = now.texture == null ? "unknown (play once first)"
                : GfxOptions.QUALITY[(int) GfxOptions.clamp(now.texture, 0, 2)] + " textures, "
                  + GfxOptions.QUALITY[(int) GfxOptions.clamp(now.shadow, 0, 2)] + " shadows, "
                  + GfxOptions.QUALITY[(int) GfxOptions.clamp(now.scene, 0, 2)] + " scene, anisotropic "
                  + GfxOptions.ANISO[(int) GfxOptions.clamp(now.aniso, 0, 5)] + ", MSAA " + (now.msaa == 0 ? "off" : "x" + now.msaa)
                  + ", " + now.width + "×" + now.height + (now.fullscreen ? " fullscreen" : " windowed");
        JLabel note = new JLabel("<html><div style='width:440px'>Last hunt started with: " + esc(started)
                + ".<br><br>Blurry, smeared ground usually means low texture sharpness - try x16."
                + " If the game won't start after a change, choose \"Use the game's own settings\".</div></html>");
        note.setForeground(Brand.MUTED);
        c.gridy = row; c.insets = new Insets(10, 2, 0, 2); p.add(note, c);

        int r = JOptionPane.showConfirmDialog(this, p, "Graphics", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION) return;
        settings.set("gfx.custom", mine.isSelected());
        String[] wh = String.valueOf(size.getSelectedItem()).split("×");
        settings.set("gfx.width", Long.parseLong(wh[0]));
        settings.set("gfx.height", Long.parseLong(wh[1]));
        settings.set("gfx.fullscreen", mode.getSelectedIndex() == 1);
        settings.set("gfx.texture", texture.getSelectedIndex());
        settings.set("gfx.shadow", shadow.getSelectedIndex());
        settings.set("gfx.scene", scene.getSelectedIndex());
        settings.set("gfx.aniso", aniso.getSelectedIndex());
        settings.set("gfx.msaa", new int[] { 0, 2, 4, 8 }[msaa.getSelectedIndex()]);
        settings.set("gfx.vsync", vsync.isSelected());
        saveSettings();
        graphicsLabel.setText(GfxOptions.summary(settings));
    }

    // ================================================================= more

    private javax.swing.JPopupMenu moreMenu;

    private javax.swing.JPopupMenu moreMenu() {
        if (moreMenu != null) return moreMenu;
        javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
        add(m, "Back up my hunters and saved reserves...", this::backup);
        if (System.getProperty("jpackage.app-path") != null) add(m, "Put a shortcut on the desktop", this::desktopShortcut);
        add(m, "In-game trainer menu (free-fly camera)...", this::trainerMenu);
        add(m, "Hunting assist (ESP / aimbot)...", this::openAssist);
        m.addSeparator();
        add(m, "Open the mods folder", () -> openFolder(new File(base, "mods")));
        add(m, "Open the game folder", () -> {
            State s = state;
            if (s != null && s.exe != null) openFolder(s.exe.getParentFile());
        });
        add(m, "Open this app's folder", () -> openFolder(base));
        m.addSeparator();
        add(m, "Advanced tools", this::openAdvanced);
        moreMenu = m;
        return m;
    }

    private static void add(javax.swing.JPopupMenu m, String text, Runnable r) {
        javax.swing.JMenuItem item = new javax.swing.JMenuItem(text);
        item.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        item.addActionListener(e -> r.run());
        m.add(item);
    }

    /** Zip data\ and mods\ to a place the player picks. */
    private void backup() {
        File docs = new File(System.getProperty("user.home"), "Documents");
        JFileChooser fc = new JFileChooser(docs.isDirectory() ? docs : null);
        fc.setDialogTitle("Save a backup of your hunters, saved reserves, settings and mods");
        fc.setSelectedFile(new File(fc.getCurrentDirectory(), "theHunter-Offline-backup-"
                + new SimpleDateFormat("yyyy-MM-dd").format(new Date()) + ".zip"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File out = fc.getSelectedFile();
        if (!out.getName().toLowerCase().endsWith(".zip")) out = new File(out.getPath() + ".zip");
        if (out.exists() && JOptionPane.showConfirmDialog(this, out.getName() + " already exists. Replace it?",
                "Back up", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        final File target = out;
        setBusy(true, "Backing up...", "Copying your hunters, saved reserves and mods into " + esc(target.getName()) + ".");
        new Thread(() -> {
            String result;
            try {
                result = Backup.write(base, target);
            } catch (IOException e) {
                result = null;
                final String why = e.getMessage();
                SwingUtilities.invokeLater(() -> warn("The backup could not be written:\n" + why));
            }
            final String done = result;
            SwingUtilities.invokeLater(() -> {
                setBusy(false, null, null);
                if (done != null) {
                    info("Backup saved:\n" + target + "\n\n" + done + "\n\nKeep it somewhere safe, such as a USB stick or"
                            + " cloud drive. It contains sign-in details from saved accounts - don't share it.\n\n"
                            + "To restore: unzip it into this app's folder.");
                }
            });
        }, "backup").start();
    }

    private void desktopShortcut() {
        String exe = System.getProperty("jpackage.app-path");
        String ps = "$d=[Environment]::GetFolderPath('Desktop'); $s=(New-Object -ComObject WScript.Shell).CreateShortcut("
                + "(Join-Path $d 'theHunter Offline.lnk')); $s.TargetPath=" + SystemSetup.psQuote(exe)
                + "; $s.WorkingDirectory=" + SystemSetup.psQuote(base.getAbsolutePath())
                + "; $s.IconLocation=" + SystemSetup.psQuote(exe + ",0")
                + "; $s.Description='Play theHunter Classic offline'; $s.Save()";
        String out = Setup.exec(20000, "powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ps);
        if (out != null && out.trim().isEmpty()) info("A \"theHunter Offline\" shortcut is now on your desktop.");
        else warn("The shortcut could not be created." + (out == null ? "" : "\n\n" + out.trim()));
    }

    private void trainerMenu() {
        State s = state;
        if (s == null || s.exe == null) {
            warn("Find theHunter first.");
            return;
        }
        File game = s.exe.getParentFile();
        if (GameLauncher.gameRunning()) {
            warn("Quit theHunter first - its files can't be changed while it runs.");
            return;
        }
        boolean on = TrainerInstall.installed(game);
        String text = "The in-game trainer menu adds, inside the game:\n"
                + "  - a free-fly camera (look around the reserve from the air)\n"
                + "  - stance and HUD shortcuts\n\n"
                + "Open it in the game by pressing the UP and DOWN arrow keys together.\n\n"
                + "It is currently " + (on ? "ON." : "OFF.");
        if (!on && !TrainerInstall.available(base)) {
            warn(text + "\n\nThe trainer's files are missing from this copy of the app.");
            return;
        }
        Object[] opts = { on ? "Turn it off" : "Turn it on", "Cancel" };
        int r = JOptionPane.showOptionDialog(this, text, "In-game trainer menu", JOptionPane.DEFAULT_OPTION,
                JOptionPane.INFORMATION_MESSAGE, null, opts, opts[0]);
        if (r != 0) return;
        try {
            info(on ? TrainerInstall.uninstall(game) : TrainerInstall.install(base, game));
        } catch (IOException e) {
            warn("That didn't work:\n" + e.getMessage());
        }
    }

    private void openAssist() {
        new AssistDialog(this, base, server, settings).setVisible(true);
    }

    private void pickGame() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Where is theHunter.exe? (usually ...\\steamapps\\common\\theHunter\\game)");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("theHunter.exe", "exe"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().equalsIgnoreCase("theHunter.exe")) {
            warn("That is not theHunter.exe. It is in the \"game\" folder inside theHunter's Steam folder.");
            return;
        }
        settings.set("gameExe", f.getAbsolutePath());
        saveSettings();
        refresh();
    }

    // ================================================================= play

    private void play() {
        State s = state;
        if (s == null || busy || hunting) return;
        if (!s.setUp()) {
            int go = JOptionPane.showConfirmDialog(this, setupExplanation(),
                    "First, a one-time setup", JOptionPane.OK_CANCEL_OPTION, JOptionPane.INFORMATION_MESSAGE);
            if (go != JOptionPane.OK_OPTION) return;
            runSetup(HostsFile.Mode.OFFLINE, this::play);
            return;
        }
        if (!s.steam) {
            int go = JOptionPane.showConfirmDialog(this,
                    "Steam needs to be open - theHunter uses it to check that you own the game.\n\n"
                            + "Start Steam now? If it asks you to sign in, do that, then press Play again.",
                    "Start Steam", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (go != JOptionPane.OK_OPTION) return;
            if (!GameLauncher.startSteam()) {
                warn("Steam could not be started. Open it yourself, then press Play again.");
                return;
            }
            waitForSteamThenPlay();
            return;
        }
        File exe = s.exe;
        int reserve = reserveBox.getSelectedIndex();
        setBusy(true, "Getting your hunt ready...", "Preparing your hunter and starting the offline server.");
        new Thread(() -> {
            String problem = prepare(s, reserve);
            SwingUtilities.invokeLater(() -> {
                if (problem != null) {
                    busy = false;
                    setCursor(Cursor.getDefaultCursor());
                    lastFailure = problem;
                    warn(problem);
                    refresh();
                    return;
                }
                launch(exe);
            });
        }, "prepare-hunt").start();
    }

    /** Profile, mods and emulator. Returns a message for the player when something is wrong. */
    private String prepare(State s, int reserve) {
        try {
            if (!new File(dataDir, EmuServer.SNAPSHOT + ".orig").isFile()) {
                Profiles.Profile first = s.profiles.isEmpty() ? null : s.profiles.get(0);
                if (first == null && !s.servable) return "There is no hunter profile to play with.";
                if (first != null) Profiles.use(dataDir, first);
            }
            if (reserve >= 0) settings.set("reserve", reserve);
            settings.save();
            String modProblem = rebuildProfile(true);
            if (modProblem != null) return modProblem;
        } catch (IOException e) {
            return "Your hunter could not be prepared:\n" + e.getMessage();
        }
        try {
            server.setCapture(settings.bool("recordProtocol", true));
            server.start();
        } catch (IOException e) {
            String who = Setup.portFree(80) ? Setup.whoHasPort(443) : Setup.whoHasPort(80);
            return "The offline server could not start.\n\n" + portAdvice(who);
        }
        return null;
    }

    /**
     * Build the served profile from the original, the player's options and
     * the enabled mods. A broken mod is reported instead of silently skipped.
     *
     * @return null on success, or a message
     */
    private String rebuildProfile(boolean forPlay) throws IOException {
        File snapshot = new File(dataDir, EmuServer.SNAPSHOT);
        backupOnce(snapshot);
        try {
            String summary = new Unlocker(snapshot, new File(base, "mods")).apply(settings.options());
            if (summary != null && !summary.isEmpty()) {
                logListener.onLine("profile rebuilt: " + summary.replace('\n', ' '));
            }
            return null;
        } catch (IllegalArgumentException | IllegalStateException e) {
            if (!forPlay) throw new IOException(e.getMessage(), e);
            final int[] choice = { JOptionPane.CANCEL_OPTION };
            try {
                SwingUtilities.invokeAndWait(() -> {
                    Object[] opts = { "Play without mods", "Cancel" };
                    choice[0] = JOptionPane.showOptionDialog(this,
                            "One of your mods has a problem, so it can't be used:\n\n" + e.getMessage()
                                    + "\n\nTurn it off under Mods > Choose..., or play without mods this time.",
                            "Mod problem", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, opts, opts[0]);
                });
            } catch (Exception ignore) { }
            if (choice[0] != 0) return "Not started - a mod needs fixing first.";
            new Unlocker(snapshot, null).apply(settings.options());
            return null;
        }
    }

    /** The first time this window rebuilds a profile, keep what was there. */
    private void backupOnce(File snapshot) {
        File keep = new File(dataDir, EmuServer.SNAPSHOT + ".before-player-app.bak");
        if (snapshot.isFile() && !keep.exists()) {
            try {
                Files.copy(snapshot.toPath(), keep.toPath());
            } catch (IOException ignore) { }
        }
    }

    private void launch(File exe) {
        try {
            server.setResume(settings.bool("resume", true));
            server.setHuntStart((int) settings.number("hunt.time", -1), (int) settings.number("hunt.weather", -1));
            List<String> switches = GfxOptions.switches(settings);
            if (!switches.isEmpty()) logListener.onLine("launch switches: " + String.join(" ", switches));
            long at = GameLauncher.launch(exe, false, switches);
            hunting = true;
            busy = false;
            setCursor(Cursor.getDefaultCursor());
            setStatus(Brand.BLUE, "Starting theHunter...",
                    "This can take a minute. Keep this window open while you play.", null, null);
            play.setEnabled(false);
            GameLauncher.watch(exe, at, new GameLauncher.Watcher() {
                @Override public void running() {
                    SwingUtilities.invokeLater(() -> { if (state != null) updateStatus(state); });
                }
                @Override public void closed() {
                    SwingUtilities.invokeLater(() -> { hunting = false; refresh(); });
                }
                @Override public void earlyExit(String message, String netlogTail) {
                    SwingUtilities.invokeLater(() -> {
                        hunting = false;
                        lastFailure = message + (netlogTail == null ? "" : "\n\nLast lines of the game's log:\n" + netlogTail);
                        refresh();
                        explainEarlyExit(message, netlogTail);
                    });
                }
            });
        } catch (IOException e) {
            busy = false;
            setCursor(Cursor.getDefaultCursor());
            lastFailure = "launch failed: " + e;
            warn("theHunter could not be started:\n" + e.getMessage());
            refresh();
        }
    }

    private void waitForSteamThenPlay() {
        setBusy(true, "Waiting for Steam...", "If Steam asks you to sign in, do that now.");
        new Thread(() -> {
            boolean up = false;
            for (int i = 0; i < 90 && !up; i++) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                up = Setup.steamRunning();
            }
            // Steam's process appears well before it has signed in.
            if (up) try { Thread.sleep(12000); } catch (InterruptedException e) { return; }
            final boolean ok = up;
            SwingUtilities.invokeLater(() -> {
                busy = false;
                setCursor(Cursor.getDefaultCursor());
                if (!ok) {
                    warn("Steam didn't start. Open Steam yourself, then press Play again.");
                    refresh();
                    return;
                }
                new Thread(() -> {
                    State s = gather();
                    SwingUtilities.invokeLater(() -> { apply(s); play(); });
                }, "player-refresh").start();
            });
        }, "wait-steam").start();
    }

    private void explainEarlyExit(String message, String netlogTail) {
        StringBuilder sb = new StringBuilder(message).append("\n\n");
        String tail = netlogTail == null ? "" : netlogTail;
        if (netlogTail == null) {
            sb.append("The game stopped before it wrote anything. The usual reasons:\n"
                    + "  - Steam is not signed in. Open Steam, sign in, and try again.\n"
                    + "  - Your antivirus blocked the game. Allow theHunter.exe and try again.");
        } else if (tail.contains("connect") || tail.toLowerCase().contains("ssl") || tail.toLowerCase().contains("cert")) {
            sb.append("It could not talk to this app. Try \"Advanced tools > Repair setup\", then Play again.");
        } else {
            sb.append("Try once more. If it keeps happening, press \"Problem report\" and share the file it makes.");
        }
        Object[] opts = { "OK", "Problem report" };
        int r = JOptionPane.showOptionDialog(this, sb.toString(), "theHunter closed",
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, opts, opts[0]);
        if (r == 1) problemReport();
    }

    // ================================================================ setup

    private static String setupExplanation() {
        return "theHunter was built to talk to its online servers. This one-time setup tells\n"
                + "your PC to send that conversation to this app instead.\n\n"
                + "Windows will ask: \"Do you want to allow this app to make changes to your device?\"\n"
                + "Click Yes. That is the only question.\n\n"
                + "What it changes: a few lines in the Windows hosts file, and a security certificate\n"
                + "that only this app can use. \"Play online again\" at the bottom undoes both.";
    }

    /** Run the elevated step, then optionally continue with next. */
    private void runSetup(HostsFile.Mode mode, Runnable next) {
        if (busy) return;
        String what = mode == HostsFile.Mode.OFF ? "Switching your PC back to normal..."
                : mode == HostsFile.Mode.LIVE ? "Switching to recording mode..." : "Setting up this PC...";
        setBusy(true, what, "If Windows asks for permission, click Yes.");
        new Thread(() -> {
            if (mode != HostsFile.Mode.OFFLINE && mode != HostsFile.Mode.LOCAL) server.stop();
            SystemSetup.Result r = SystemSetup.apply(base, mode);
            SwingUtilities.invokeLater(() -> {
                busy = false;
                setCursor(Cursor.getDefaultCursor());
                if (r.cancelled()) {
                    info(r.message + "\n\nYou can try again whenever you like.");
                    refresh();
                    return;
                }
                if (!r.ok()) {
                    lastFailure = r.message;
                    warn("The setup didn't finish:\n\n" + r.message
                            + "\n\nIf security software asked about the hosts file, allow it and try again.");
                    refresh();
                    return;
                }
                if (next != null) {
                    new Thread(() -> {
                        State s = gather();
                        SwingUtilities.invokeLater(() -> { apply(s); next.run(); });
                    }, "player-refresh").start();
                } else {
                    refresh();
                }
            });
        }, "system-setup").start();
    }

    private void undoSetup() {
        if (busy) return;
        if (hunting) {
            warn("Quit theHunter first.");
            return;
        }
        int go = JOptionPane.showConfirmDialog(this,
                "This switches your PC back to normal, so theHunter uses the official servers again\n"
                        + "(until they close on 11 November 2026).\n\n"
                        + "Your hunters, saved reserves and settings all stay in this folder.\n"
                        + "Press Play here any time to go back offline.\n\n"
                        + "Windows will ask for permission once.",
                "Play online again", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (go != JOptionPane.OK_OPTION) return;
        runSetup(HostsFile.Mode.OFF, () -> {
            if (SystemSetup.anyInUserStore()) {
                int r = JOptionPane.showConfirmDialog(this,
                        "An older copy of the offline certificate is also installed for your Windows user.\n"
                                + "Remove it too? Windows will ask you to confirm.",
                        "Tidy up", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
                if (r == JOptionPane.YES_OPTION) SystemSetup.removeFromUserStore();
            }
            info("Done. theHunter will use the official servers again.");
            refresh();
        });
    }

    private void explainPorts(String holder) {
        info(portAdvice(holder));
    }

    private static String portAdvice(String holder) {
        String h = holder == null ? "" : holder.toLowerCase();
        String fix;
        if (h.contains("system") || h.contains("pid 4")) {
            fix = "Windows' own web server (IIS) is probably switched on. Open \"Turn Windows features on or off\"\n"
                    + "and untick \"Internet Information Services\", or stop the \"World Wide Web Publishing\n"
                    + "Service\" in Services.";
        } else if (h.contains("thehunter offline") || h.contains("javaw") || h.contains("java.exe")) {
            fix = "Another copy of this app is probably still open. Close it (check the taskbar and the\n"
                    + "notification area) and try again.";
        } else if (h.contains("skype")) {
            fix = "Close Skype, or in Skype's settings turn off using ports 80 and 443.";
        } else if (h.contains("docker") || h.contains("httpd") || h.contains("nginx") || h.contains("xampp")) {
            fix = "A local web server is running. Stop it while you play.";
        } else {
            fix = "Close that program while you play, then try again.";
        }
        return "Another program is already using network port 80 or 443, which this app needs:\n\n    "
                + (holder == null ? "(Windows wouldn't say which program)" : holder) + "\n\n" + fix;
    }

    // ================================================================ extras

    private void openCaptureWizard() {
        if (hunting) {
            warn("Quit the offline game first.");
            return;
        }
        server.stop();
        new CaptureWizard(this, base).setVisible(true);
        refresh();
    }

    private void openAdvanced() {
        App advanced = new App(base, server);
        advanced.setIconImages(Brand.windowIcons());
        advanced.setLocationRelativeTo(this);
        advanced.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) {
                server.setListener(logListener);     // the advanced window had taken it over
                refresh();
            }
        });
        advanced.setVisible(true);
    }

    private void showHelp() {
        File guide = new File(base, "START HERE.txt");
        String text;
        try {
            text = guide.isFile() ? new String(Files.readAllBytes(guide.toPath()), StandardCharsets.UTF_8)
                                  : Help.TEXT;
        } catch (IOException e) {
            text = Help.TEXT;
        }
        JTextArea a = new JTextArea(text, 26, 78);
        a.setEditable(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        a.setCaretPosition(0);
        JOptionPane.showMessageDialog(this, new JScrollPane(a), "Help", JOptionPane.PLAIN_MESSAGE);
    }

    /** A text file a player can send someone, with nothing secret in it. */
    private void problemReport() {
        StringBuilder sb = new StringBuilder();
        sb.append(Brand.NAME).append(" problem report - v").append(Brand.VERSION).append('\n');
        sb.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z").format(new Date())).append("\n\n");
        sb.append("Windows: ").append(System.getProperty("os.name")).append(' ')
          .append(System.getProperty("os.version")).append('\n');
        sb.append("Java: ").append(System.getProperty("java.version")).append(" (")
          .append(System.getProperty("java.vendor")).append(")\n");
        sb.append("Packaged app: ").append(System.getProperty("jpackage.app-path") != null).append("\n\n");
        File exe = state == null ? null : state.exe;
        for (Setup.Check c : Setup.checkAll(base, exe, server.isRunning())) sb.append(c).append('\n');
        sb.append("Hosts mode: ").append(HostsFile.current()).append('\n');
        State s = state;
        if (s != null) {
            sb.append("Hunter: ").append(s.active == null ? "custom/none" : s.active.id).append('\n');
            sb.append("Profiles available: ").append(s.profiles.size()).append('\n');
            sb.append("Worlds with animals: ").append(s.worlds).append('\n');
            sb.append("Mods on: ").append(s.modsOn).append('/').append(s.modsTotal)
              .append(", broken: ").append(s.modsBroken).append('\n');
        }
        sb.append("Reserve setting: ").append(settings.reserve()).append(", unlocked: ")
          .append(settings.unlocked()).append("\n\n");
        if (lastFailure != null) sb.append("Last problem:\n").append(lastFailure).append("\n\n");
        sb.append("Recent server log:\n");
        synchronized (recentLog) {
            int skip = Math.max(0, recentLog.size() - 60);
            for (String line : recentLog) if (skip-- <= 0) sb.append("  ").append(line).append('\n');
        }
        // Session identifiers and tokens are 40 hex characters; none belong in a shared file.
        String text = sb.toString().replaceAll("\\b[0-9a-fA-F]{40}\\b", "<redacted>");
        File logs = new File(base, "logs");
        File out = new File(logs, "problem-report-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".txt");
        try {
            if (!logs.isDirectory()) logs.mkdirs();
            Files.write(out.toPath(), text.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8));
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new java.awt.datatransfer.StringSelection(text), null);
            new ProcessBuilder("notepad.exe", out.getAbsolutePath()).start();
            info("A problem report was saved and copied to your clipboard:\n" + out
                    + "\n\nIt contains no passwords or account tokens. Paste it wherever you're asking for help.");
        } catch (IOException | IllegalStateException e) {
            JTextArea a = new JTextArea(text, 24, 80);
            a.setEditable(false);
            JOptionPane.showMessageDialog(this, new JScrollPane(a), "Problem report", JOptionPane.PLAIN_MESSAGE);
        }
    }

    private void quit() {
        if (hunting || GameLauncher.gameRunning()) {
            int r = JOptionPane.showConfirmDialog(this,
                    "theHunter is still running and needs this window to stay open.\n\nClose anyway?",
                    Brand.NAME, JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (r != JOptionPane.YES_OPTION) return;
        }
        AssistDialog.stopHelper();
        server.stop();
        dispose();
        System.exit(0);
    }

    private static void openFolder(File dir) {
        try {
            if (!dir.isDirectory()) dir.mkdirs();
            new ProcessBuilder("explorer.exe", dir.getAbsolutePath()).start();
        } catch (IOException ignore) { }
    }

    private void warn(String msg) {
        JOptionPane.showMessageDialog(this, msg, Brand.NAME, JOptionPane.WARNING_MESSAGE);
    }

    private void info(String msg) {
        JOptionPane.showMessageDialog(this, msg, Brand.NAME, JOptionPane.INFORMATION_MESSAGE);
    }

    EmuServer server() { return server; }

    // ============================================================= widgets

    /** The coloured circle at the start of the status card. */
    static final class StatusDot extends JComponent {
        private Color color = Brand.MUTED;

        StatusDot() {
            setPreferredSize(new Dimension(18, 18));
            setOpaque(false);
        }

        void setColor(Color c) {
            color = c;
            repaint();
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int d = 14;
            int y = Math.max(0, (getHeight() - d) / 2);
            g2.setColor(color);
            g2.fillOval(2, y, d, d);
            g2.dispose();
        }
    }

    /** A large, obviously clickable green button; Windows' look-and-feel ignores button colours. */
    static final class BigButton extends JButton {
        private boolean hover;

        BigButton(String text) {
            super(text);
            setFont(Brand.font(19f, java.awt.Font.BOLD));
            setForeground(Color.WHITE);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(300, 56));
            setMaximumSize(new Dimension(300, 56));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Color fill = !isEnabled() ? new Color(0xB8, 0xBC, 0xB5)
                    : getModel().isPressed() ? Brand.GREEN_DARK.darker()
                    : hover ? Brand.GREEN_DARK : Brand.GREEN;
            g2.setColor(fill);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
            if (isFocusOwner()) {
                g2.setColor(new Color(255, 255, 255, 170));
                g2.setStroke(new java.awt.BasicStroke(2f));
                g2.drawRoundRect(4, 4, getWidth() - 9, getHeight() - 9, 10, 10);
            }
            // a play triangle before the label
            java.awt.FontMetrics fm = g2.getFontMetrics(getFont());
            String text = getText();
            int tri = 14;
            int gap = 12;
            int total = tri + gap + fm.stringWidth(text);
            int x = (getWidth() - total) / 2;
            int cy = getHeight() / 2;
            g2.setColor(getForeground());
            g2.fillPolygon(new int[] { x, x, x + tri }, new int[] { cy - 9, cy + 9, cy }, 3);
            g2.setFont(getFont());
            g2.drawString(text, x + tri + gap, cy + (fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    // ================================================================ entry

    /** Held for the life of the process: one launcher per folder, or two fight over ports 80/443. */
    private static java.nio.channels.FileLock instanceLock;

    static void open(File base) {
        try {
            File data = new File(base, "data");
            if (!data.isDirectory()) data.mkdirs();
            java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(new File(data, ".launcher.lock").toPath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            instanceLock = ch.tryLock();
        } catch (IOException | java.nio.channels.OverlappingFileLockException e) {
            instanceLock = null;
        }
        if (instanceLock == null) {
            SwingUtilities.invokeLater(() -> {
                JOptionPane.showMessageDialog(null, "theHunter Offline is already open.\n\n"
                        + "Look for its window on the taskbar. Only one copy can run at a time.",
                        Brand.NAME, JOptionPane.INFORMATION_MESSAGE);
                System.exit(0);
            });
            return;
        }
        SwingUtilities.invokeLater(() -> {
            PlayerApp app = new PlayerApp(base);
            app.setVisible(true);
            app.play.requestFocusInWindow();
        });
    }
}
