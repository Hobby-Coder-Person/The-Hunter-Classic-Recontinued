package offline;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * "Save my account" - the live capture campaign as a guided, three-button
 * flow for someone who has never heard of a hosts file.
 *
 * It is the same verified path the README documents, just driven from here:
 * API-only routing (HostsFile.Mode.LIVE) plus the in-process recorder, which
 * forwards the game's real requests to the official servers and keeps the
 * official replies. Signing in through Steam's own launcher records the
 * account and a Steam token; with that token the tool can then visit each
 * remaining reserve itself (LiveLaunch + CaptureWatch), one at a time,
 * stopping at the first thing it cannot verify.
 *
 * Nothing here changes the official account: it reads the profile the
 * servers send when a reserve is entered. The captures hold sign-in tokens,
 * so the dialog says plainly that the data folder must not be shared.
 */
final class CaptureWizard extends JDialog {

    private final File base;
    private final File dataDir;
    private EmuServer recorder;
    private volatile boolean recording;
    private volatile boolean visiting;
    private volatile boolean stopVisiting;

    private final JLabel accountLabel = new JLabel(" ");
    private final JLabel[] reserveLabels = new JLabel[Reserves.count()];
    private final JLabel stepText = new JLabel(" ");
    private final JTextArea feed = new JTextArea(7, 60);
    private final JButton startButton = new JButton("1.  Start recording");
    private final JButton visitButton = new JButton("2.  Visit the missing reserves for me");
    private final JButton finishButton = new JButton("3.  Finish and go back to offline");
    private final Timer poll;

    CaptureWizard(JFrame owner, File base) {
        super(owner, "Save my account", true);
        this.base = base;
        this.dataDir = new File(base, "data");
        setIconImages(Brand.windowIcons());
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { close(); }
        });

        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));
        root.setBackground(Color.WHITE);

        long days = Brand.daysUntilShutdown();
        JLabel title = new JLabel("Save your hunter before the servers close");
        title.setFont(Brand.font(18f, java.awt.Font.BOLD));
        root.add(left(title));
        root.add(Box.createVerticalStrut(6));
        root.add(left(text("The official servers close on 11 November 2026"
                + (days >= 0 ? " - " + days + (days == 1 ? " day" : " days") + " from now" : "")
                + ". After that, nobody can download a hunter or a reserve's animals again."
                + " This saves yours to this PC. It only reads: nothing about your account is changed.", 560)));
        root.add(Box.createVerticalStrut(12));

        accountLabel.setFont(Brand.font(14f, java.awt.Font.BOLD));
        root.add(left(accountLabel));
        root.add(Box.createVerticalStrut(6));
        JPanel grid = new JPanel(new GridLayout(4, 3, 14, 3));
        grid.setOpaque(false);
        for (int i = 0; i < reserveLabels.length; i++) {
            reserveLabels[i] = new JLabel();
            reserveLabels[i].setFont(Brand.font(13f, java.awt.Font.PLAIN));
            grid.add(reserveLabels[i]);
        }
        root.add(left(grid));
        root.add(Box.createVerticalStrut(14));

        stepText.setFont(Brand.font(13.5f, java.awt.Font.PLAIN));
        root.add(left(stepText));
        root.add(Box.createVerticalStrut(10));

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        buttons.setOpaque(false);
        JPanel stack = new JPanel(new GridLayout(3, 1, 0, 6));
        stack.setOpaque(false);
        for (JButton b : new JButton[] { startButton, visitButton, finishButton }) {
            b.setFont(Brand.font(13.5f, java.awt.Font.BOLD));
            b.setHorizontalAlignment(JButton.LEFT);
            stack.add(b);
        }
        buttons.add(stack);
        root.add(left(buttons));
        startButton.addActionListener(e -> startRecording());
        visitButton.addActionListener(e -> {
            if (visiting) stopVisiting = true;
            else visitMissing();
        });
        finishButton.addActionListener(e -> finish());
        root.add(Box.createVerticalStrut(12));

        feed.setEditable(false);
        feed.setLineWrap(true);
        feed.setWrapStyleWord(true);
        feed.setFont(Brand.font(12f, java.awt.Font.PLAIN));
        JScrollPane scroll = new JScrollPane(feed);
        scroll.setPreferredSize(new Dimension(560, 130));
        root.add(left(scroll));
        root.add(Box.createVerticalStrut(8));
        root.add(left(text("<font color='#5f6368'>Saved accounts include sign-in tokens. Keep this app's \"data\""
                + " folder private - back it up, but don't share it.</font>", 560)));

        setContentPane(root);
        pack();
        setLocationRelativeTo(owner);

        poll = new Timer(2000, e -> refresh());
        poll.start();
        refresh();
    }

    private static JComponentWrapper left(java.awt.Component c) {
        return new JComponentWrapper(c);
    }

    /** Left-aligns a component inside the vertical box, at whatever height its content has now. */
    private static final class JComponentWrapper extends JPanel {
        JComponentWrapper(java.awt.Component c) {
            super(new BorderLayout());
            setOpaque(false);
            add(c, BorderLayout.WEST);
            setAlignmentX(Component.LEFT_ALIGNMENT);
        }

        @Override public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }
    }

    private static JLabel text(String html, int width) {
        JLabel l = new JLabel("<html><div style='width:" + width + "px'>" + html + "</div></html>");
        l.setFont(Brand.font(13f, java.awt.Font.PLAIN));
        return l;
    }

    // ---------------------------------------------------------------- state

    private volatile boolean refreshing;

    /** Gather off the UI thread - the token search reads the capture journals. */
    private void refresh() {
        if (refreshing) return;
        refreshing = true;
        new Thread(() -> {
            try {
                Profiles.Profile account = null;
                for (Profiles.Profile p : Profiles.list(dataDir, null)) if (!p.starter) { account = p; break; }
                Map<Integer, String> have = Harvest.captured(dataDir);
                boolean tokenOk = tokenProblem() == null;
                final Profiles.Profile a = account;
                SwingUtilities.invokeLater(() -> show(a, have, tokenOk));
            } finally {
                refreshing = false;
            }
        }, "wizard-refresh").start();
    }

    private boolean packed;

    private void show(Profiles.Profile account, Map<Integer, String> have, boolean tokenOk) {
        accountLabel.setText(account == null ? "Your account: not saved yet"
                : "Your account: " + account.name + " - saved");
        accountLabel.setIcon(Brand.mark(account != null, 16));
        accountLabel.setForeground(account == null ? Brand.AMBER : Brand.GREEN);

        for (int i = 0; i < reserveLabels.length; i++) {
            boolean ok = have.containsKey(i);
            reserveLabels[i].setText(Reserves.RESERVE_NAMES[i]);
            reserveLabels[i].setIcon(Brand.mark(ok, 14));
            reserveLabels[i].setForeground(ok ? Brand.GREEN_DARK : Brand.MUTED);
            reserveLabels[i].getAccessibleContext().setAccessibleName(
                    Reserves.RESERVE_NAMES[i] + (ok ? ", saved" : ", not saved yet"));
        }

        startButton.setEnabled(!recording && !visiting);
        visitButton.setEnabled(recording && (visiting || tokenOk) && have.size() < Reserves.count());
        visitButton.setText(visiting ? "Stop after this reserve" : "2.  Visit the missing reserves for me");
        finishButton.setEnabled(!visiting);

        if (!recording) {
            stepText.setText("<html><div style='width:560px'>Press <b>Start recording</b>. Windows will ask for"
                    + " permission once. This switches the PC to talk to the real servers through this app"
                    + " so it can keep a copy of what they send.</div></html>");
        } else if (visiting) {
            stepText.setText("<html><div style='width:560px'><b>Visiting reserves...</b> The game opens, loads a"
                    + " reserve and is closed again, once per reserve. Please don't touch it meanwhile.</div></html>");
        } else if (account == null || !tokenOk) {
            stepText.setText("<html><div style='width:560px'><b>Recording.</b> Now open Steam and press <b>Play</b>"
                    + " on theHunter Classic as you normally would. Sign in, choose any reserve, and wait until"
                    + " you can walk around. Then quit the game. This window ticks things off as they are saved."
                    + "</div></html>");
        } else if (have.size() < Reserves.count()) {
            stepText.setText("<html><div style='width:560px'><b>Your account is saved.</b> Press <b>Visit the"
                    + " missing reserves</b> to collect the rest automatically, or travel to them yourself in"
                    + " the game. Press <b>Finish</b> when you're done.</div></html>");
        } else {
            stepText.setText("<html><div style='width:560px'><b>Everything is saved.</b> Press <b>Finish</b> to"
                    + " switch your PC back to offline play.</div></html>");
        }
        if (!packed) {
            packed = true;
            pack();
            setLocationRelativeTo(getOwner());
        }
    }

    /** Null when an unexpired Steam token for a saved account is on record. */
    private String tokenProblem() {
        try {
            LiveLaunch.check(base, 0);
            return null;
        } catch (IOException | RuntimeException e) {
            return e.getMessage();
        }
    }

    private void say(String line) {
        SwingUtilities.invokeLater(() -> {
            feed.append(line + "\n");
            feed.setCaretPosition(feed.getDocument().getLength());
        });
    }

    // -------------------------------------------------------------- actions

    private void startRecording() {
        if (GameLauncher.gameRunning()) {
            warn("Please quit theHunter first, then press Start recording.");
            return;
        }
        busy(true);
        say("Switching to recording mode - if Windows asks for permission, click Yes.");
        new Thread(() -> {
            SystemSetup.Result r = SystemSetup.apply(base, HostsFile.Mode.LIVE);
            if (!r.ok()) {
                SwingUtilities.invokeLater(() -> {
                    busy(false);
                    warn(r.cancelled() ? "Recording was not started - the permission prompt was declined."
                                       : "Recording could not be switched on:\n\n" + r.message);
                    refresh();
                });
                return;
            }
            List<String> problems = LiveReadiness.problems();
            String started = null;
            if (problems.isEmpty()) {
                try {
                    recorder = new EmuServer(base, new File(base, "logs/requests.log"));
                    recorder.setLiveRecording(true);
                    recorder.setListener(this::recorderLine);
                    recorder.start();
                    recording = true;
                } catch (IOException e) {
                    started = "The recorder could not start: " + e.getMessage();
                }
            } else {
                started = "Recording mode isn't fully active yet:\n  " + String.join("\n  ", problems);
            }
            final String problem = started;
            SwingUtilities.invokeLater(() -> {
                busy(false);
                if (problem != null) warn(problem);
                else say("Recording. Open Steam and press Play on theHunter Classic.");
                refresh();
            });
        }, "start-recording").start();
    }

    /** Recorder log lines, translated into what the player wants to know. */
    private void recorderLine(String line) {
        if (line.contains("LIVE snapshot archived")) {
            int at = line.indexOf("LIVE snapshot archived;");
            String rest = at >= 0 ? line.substring(at + "LIVE snapshot archived;".length()).trim() : "";
            String name = rest.contains("(") ? rest.substring(0, rest.indexOf('(')).trim() : rest;
            say("Saved: your hunter and " + (name.isEmpty() ? "this reserve" : name) + ".");
            SwingUtilities.invokeLater(this::refresh);
        } else if (line.contains("EmoteLauncher/token")) {
            say("Signed in through Steam.");
        } else if (line.contains("Hunter_GameClient/connect") || line.contains("/connect")) {
            say("The game is loading a reserve...");
        } else if (line.contains("!!")) {
            say("Note: " + line.substring(line.indexOf("!!") + 2).trim());
        }
    }

    private void visitMissing() {
        if (GameLauncher.gameRunning()) {
            warn("Please quit theHunter first - the visits start it themselves.");
            return;
        }
        String problem = tokenProblem();
        if (problem != null) {
            warn("Sign in through Steam once first (press Play in Steam and enter any reserve).\n\n" + problem);
            return;
        }
        int go = JOptionPane.showConfirmDialog(this,
                "The tool will now start theHunter once for each reserve that is still missing,\n"
                        + "wait until the reserve has loaded, save it, and close the game again.\n"
                        + "Allow a few minutes per reserve and don't use the game meanwhile.\n\n"
                        + "It stops by itself if anything can't be confirmed.",
                "Visit the missing reserves", JOptionPane.OK_CANCEL_OPTION, JOptionPane.INFORMATION_MESSAGE);
        if (go != JOptionPane.OK_OPTION) return;
        visiting = true;
        stopVisiting = false;
        refresh();
        new Thread(() -> {
            File exe = Setup.findGameExe(base);
            File gameDir = exe == null ? null : exe.getParentFile();
            try {
                for (int r = 0; r < Reserves.count() && !stopVisiting; r++) {
                    if (Harvest.captured(dataDir).containsKey(r)) continue;
                    say("Visiting " + Reserves.RESERVE_NAMES[r] + "...");
                    long since = System.currentTimeMillis();
                    try {
                        LiveLaunch.launchReserve(base, r);
                    } catch (IOException e) {
                        say("Stopped: " + e.getMessage());
                        return;
                    }
                    String verified = null;
                    long deadline = since + 240_000L;
                    while (verified == null && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(2000);
                            verified = CaptureWatch.verify(dataDir, gameDir, r, since);
                        } catch (IOException e) {
                            say("Stopped: " + e.getMessage());
                            break;
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    Harvest.closeGame(new Harvest.Progress() {
                        @Override public void onStep(String line) { }
                        @Override public boolean cancelled() { return false; }
                    });
                    if (verified == null) {
                        say("Stopped: " + Reserves.RESERVE_NAMES[r] + " could not be confirmed within four"
                                + " minutes. You can travel there yourself in the game instead.");
                        return;
                    }
                    say("Saved: " + Reserves.RESERVE_NAMES[r] + ".");
                    SwingUtilities.invokeLater(this::refresh);
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                }
                say(stopVisiting ? "Stopped as asked." : "All reserves visited.");
            } finally {
                visiting = false;
                SwingUtilities.invokeLater(this::refresh);
            }
        }, "visit-reserves").start();
    }

    private void finish() {
        if (visiting) return;
        if (GameLauncher.gameRunning()) {
            warn("Please quit theHunter first.");
            return;
        }
        if (!recording && HostsFile.current() != HostsFile.Mode.LIVE) {
            offerAccount();
            poll.stop();
            dispose();
            return;
        }
        busy(true);
        say("Switching back to offline play - if Windows asks for permission, click Yes.");
        new Thread(() -> {
            if (recorder != null) recorder.stop();
            recording = false;
            SystemSetup.Result r = SystemSetup.apply(base, HostsFile.Mode.OFFLINE);
            SwingUtilities.invokeLater(() -> {
                busy(false);
                if (!r.ok()) {
                    warn((r.cancelled() ? "The PC was left in recording mode." : r.message)
                            + "\n\nThe main window will offer to switch back to offline.");
                }
                offerAccount();
                poll.stop();
                dispose();
            });
        }, "finish-recording").start();
    }

    /** After a capture, offer to play as the account that was just saved. */
    private void offerAccount() {
        List<Profiles.Profile> all = Profiles.list(dataDir, null);
        Profiles.Profile active = Profiles.active(dataDir, all);
        for (Profiles.Profile p : all) {
            if (p.starter) continue;
            if (active != null && active.id.equals(p.id)) return;
            int r = JOptionPane.showConfirmDialog(this,
                    "Play offline as " + p.name + " from now on?\n\n"
                            + "You can switch back to the starter hunter any time with Hunter > Change.",
                    "Use your account", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (r == JOptionPane.YES_OPTION) {
                try {
                    Profiles.use(dataDir, p);
                    Settings s = Settings.load(dataDir);
                    s.set("profile", p.id);
                    int own = Reserves.reserveOf(p.file);
                    if (own >= 0) s.set("reserve", own);
                    s.save();
                    new Unlocker(new File(dataDir, EmuServer.SNAPSHOT), new File(base, "mods")).apply(s.options());
                } catch (IOException | RuntimeException e) {
                    warn("Your account is saved, but couldn't be selected: " + e.getMessage());
                }
            }
            return;
        }
    }

    private void close() {
        if (!recording && !visiting) {
            poll.stop();
            dispose();
            return;
        }
        int r = JOptionPane.showConfirmDialog(this,
                "Recording is still on. Finish now and switch back to offline play?",
                "Save my account", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (r == JOptionPane.YES_OPTION) {
            stopVisiting = true;
            finish();
        }
    }

    private void busy(boolean b) {
        setCursor(b ? Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR) : Cursor.getDefaultCursor());
        startButton.setEnabled(!b && !recording);
        finishButton.setEnabled(!b);
        visitButton.setEnabled(!b && recording);
    }

    private void warn(String msg) {
        JOptionPane.showMessageDialog(this, msg, "Save my account", JOptionPane.WARNING_MESSAGE);
    }
}
