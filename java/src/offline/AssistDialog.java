package offline;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Hunting assist: the ESP overlay and aim assist in assist\hunter-assist.exe.
 *
 * OFFLINE ONLY, enforced here and again in the helper:
 *  - the running theHunter.exe must have been started by this launcher, i.e.
 *    its command line carries this process's offline session token, so it is
 *    connected to the local emulator and not to anyone's server;
 *  - the emulator must be serving offline, not recording a live session;
 *  - the hosts file must send theHunter to this PC (the helper checks too).
 * The official servers still host real players and competitions until
 * 11 November 2026; this never runs anywhere they could be affected.
 */
final class AssistDialog extends JDialog {

    private static Process running;
    private static final StringBuilder LOG = new StringBuilder();

    private final File base;
    private final Settings settings;
    private final EmuServer server;
    private final JTextArea log = new JTextArea(9, 64);
    private final JButton start = new JButton("Start");
    private final JButton stop = new JButton("Stop");
    private final JCheckBox esp = new JCheckBox("ESP: show animals through trees and terrain, with distance");
    private final JCheckBox aim = new JCheckBox("Aim assist: while the aim key is held, turn toward the nearest animal");
    private final JComboBox<String> key = new JComboBox<String>(new String[] {
            "Right mouse button (aim)", "Mouse side button 1", "Mouse side button 2", "Left Alt", "Caps Lock" });
    private static final int[] KEYS = { 0x02, 0x05, 0x06, 0xA4, 0x14 };
    private final JSlider smooth = new JSlider(1, 10, 4);
    private final JSlider cone = new JSlider(3, 45, 12);
    private final JSlider dist = new JSlider(50, 1000, 400);

    AssistDialog(JFrame owner, File base, EmuServer server, Settings settings) {
        super(owner, "Hunting assist (offline only)", false);
        this.base = base;
        this.server = server;
        this.settings = settings;
        setIconImages(Brand.windowIcons());

        esp.setSelected(settings.bool("assist.esp", true));
        aim.setSelected(settings.bool("assist.aim", false));
        int k = (int) settings.number("assist.key", 0x02);
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i] == k) key.setSelectedIndex(i);
        smooth.setValue((int) GfxOptions.clamp(settings.number("assist.smooth", 4), 1, 10));
        cone.setValue((int) GfxOptions.clamp(settings.number("assist.cone", 12), 3, 45));
        dist.setValue((int) GfxOptions.clamp(settings.number("assist.maxdist", 400), 50, 1000));

        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createEmptyBorder(12, 14, 8, 14));
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 2, 3, 6);
        c.gridx = 0; c.gridy = 0; c.gridwidth = 2;
        JLabel intro = new JLabel("<html><div style='width:470px'>Draws a box over every animal near you and can"
                + " steer your aim for you. It reads the game's memory from outside and moves the mouse the way you"
                + " would - nothing in the game is changed.<br><br><b>Offline only.</b> It refuses to run unless the"
                + " game was started from this window against the offline server, so it can never be used against"
                + " other players. Run the game <b>in a window</b> (Graphics) - an overlay can't draw over"
                + " exclusive fullscreen.</div></html>");
        p.add(intro, c);
        c.gridy++; p.add(esp, c);
        c.gridy++; p.add(aim, c);
        c.gridwidth = 1;
        addRow(p, c, "Aim key", key);
        addRow(p, c, "Aim smoothness (1 = snap)", smooth);
        addRow(p, c, "Only animals within this many degrees of the crosshair", cone);
        addRow(p, c, "Maximum distance (metres)", dist);
        for (JSlider s : new JSlider[] { smooth, cone, dist }) {
            s.setPaintLabels(true);
            s.setMajorTickSpacing(s == dist ? 250 : s == cone ? 14 : 3);
        }
        c.gridx = 0; c.gridy++; c.gridwidth = 2;
        log.setEditable(false);
        log.setFont(Brand.font(12f, java.awt.Font.PLAIN));
        log.setText(LOG.toString());
        p.add(new JScrollPane(log), c);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton check = new JButton("Check only");
        check.setToolTipText("Find the animals and the camera, report, and stop - nothing is drawn or moved.");
        start.addActionListener(e -> launch(false));
        check.addActionListener(e -> launch(true));
        stop.addActionListener(e -> stopHelper());
        buttons.add(check);
        buttons.add(start);
        buttons.add(stop);
        getContentPane().add(p, BorderLayout.CENTER);
        getContentPane().add(buttons, BorderLayout.SOUTH);
        pack();
        setLocationRelativeTo(owner);
        syncButtons();
    }

    private static void addRow(JPanel p, GridBagConstraints c, String label, java.awt.Component comp) {
        c.gridy++;
        c.gridx = 0;
        p.add(new JLabel(label), c);
        c.gridx = 1;
        p.add(comp, c);
    }

    private void syncButtons() {
        boolean on = running != null && running.isAlive();
        start.setEnabled(!on);
        stop.setEnabled(on);
    }

    private void say(String line) {
        synchronized (LOG) {
            LOG.append(line).append('\n');
            if (LOG.length() > 20000) LOG.delete(0, LOG.length() - 20000);
            // Also kept on disk, so a problem report or a helper can read what happened.
            try {
                File f = new File(base, "logs/assist.log");
                if (!f.getParentFile().isDirectory()) f.getParentFile().mkdirs();
                java.nio.file.Files.write(f.toPath(), (java.time.LocalTime.now().withNano(0) + "  " + line + "\r\n")
                        .getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException ignore) { }
        }
        SwingUtilities.invokeLater(() -> {
            log.append(line + "\n");
            log.setCaretPosition(log.getDocument().getLength());
        });
    }

    private void remember() {
        settings.set("assist.esp", esp.isSelected());
        settings.set("assist.aim", aim.isSelected());
        settings.set("assist.key", KEYS[key.getSelectedIndex()]);
        settings.set("assist.smooth", smooth.getValue());
        settings.set("assist.cone", cone.getValue());
        settings.set("assist.maxdist", dist.getValue());
        try { settings.save(); } catch (IOException ignore) { }
    }

    private void launch(boolean probe) {
        remember();
        File exe = new File(base, "assist/hunter-assist.exe");
        if (!exe.isFile()) {
            warn("The hunting assist program is missing from this copy of the app:\n" + exe);
            return;
        }
        if (!probe && !esp.isSelected() && !aim.isSelected()) {
            warn("Tick ESP, aim assist, or both.");
            return;
        }
        String refusal = offlineRefusal();
        if (refusal != null) {
            warn(refusal);
            return;
        }
        Long pid = ourGame();
        if (pid == null) {
            warn("theHunter isn't running from this window.\n\nPress Play offline in the main window, wait until you"
                    + " are standing in the reserve, then come back here.");
            return;
        }
        List<String> cmd = new ArrayList<String>();
        cmd.add(exe.getAbsolutePath());
        cmd.add("--pid");
        cmd.add(Long.toString(pid));
        cmd.add("--position-file");
        cmd.add(server.assistPositionFile().getAbsolutePath());
        if (probe) cmd.add("--probe");
        if (!probe && esp.isSelected()) cmd.add("--esp");
        if (!probe && aim.isSelected()) cmd.add("--aim");
        cmd.add("--aim-key");
        cmd.add(Integer.toString(KEYS[key.getSelectedIndex()]));
        cmd.add("--smooth");
        cmd.add(Integer.toString(smooth.getValue()));
        cmd.add("--aim-cone");
        cmd.add(Integer.toString(cone.getValue()));
        cmd.add("--max-dist");
        cmd.add(Integer.toString(dist.getValue()));
        try {
            stopHelper();
            Process p = new ProcessBuilder(cmd).directory(exe.getParentFile()).redirectErrorStream(true).start();
            running = p;
            say("--- " + (probe ? "checking" : "starting") + " (game pid " + pid + ")");
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) say(line);
                } catch (IOException ignore) { }
                try { say("--- stopped (exit " + p.waitFor() + ")"); } catch (InterruptedException ignore) { }
                SwingUtilities.invokeLater(this::syncButtons);
            }, "assist-output");
            t.setDaemon(true);
            t.start();
        } catch (IOException e) {
            warn("The hunting assist could not start:\n" + e.getMessage());
        }
        syncButtons();
    }

    static void stopHelper() {
        Process p = running;
        if (p != null && p.isAlive()) p.destroy();
        running = null;
    }

    /** Null when everything says offline; otherwise why not. */
    private String offlineRefusal() {
        if (!server.isRunning()) return "Start the game with Play offline first - the offline server isn't running.";
        if (server.isLive()) return "This window is recording a live session. The hunting assist only runs offline.";
        HostsFile.Mode m = HostsFile.current();
        if (m != HostsFile.Mode.OFFLINE && m != HostsFile.Mode.LOCAL) {
            return "This PC isn't set to offline play, so the game could be talking to the official servers.\n"
                    + "The hunting assist only runs offline.";
        }
        return null;
    }

    /** The pid of a theHunter.exe started by this launcher (carrying our session token), or null. */
    private static Long ourGame() {
        String out = Setup.exec(15000, "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "Get-CimInstance Win32_Process -Filter \"Name='theHunter.exe'\" | ForEach-Object { \"$($_.ProcessId)|$($_.CommandLine)\" }");
        if (out == null) return null;
        for (String line : out.split("\r?\n")) {
            int bar = line.indexOf('|');
            if (bar <= 0) continue;
            if (!line.substring(bar).contains("/" + EmuServer.SESSION_ID + "/")) continue;
            try {
                return Long.valueOf(line.substring(0, bar).trim());
            } catch (NumberFormatException ignore) { }
        }
        return null;
    }

    private void warn(String msg) {
        JOptionPane.showMessageDialog(this, msg, "Hunting assist", JOptionPane.WARNING_MESSAGE);
    }
}
