package offline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * The in-game trainer menu (trainer\py\trainer) on and off, without Python.
 *
 * A Java port of trainer\install.py that produces byte-for-byte the same
 * result, so either can undo the other: the package is copied to
 * game\py\trainer\, gui_manager.py is backed up once to gui_manager.py.orig,
 * and a guarded import between the same two marker lines is appended.
 * Uninstall restores the .orig exactly.
 */
final class TrainerInstall {

    static final String BEGIN = "# --- theHunter trainer (offline-tool) - begin ---";
    static final String END = "# --- theHunter trainer (offline-tool) - end ---";
    /** Exactly install.py's BLOCK, which opens with a blank line. */
    static final String BLOCK = "\n\n" + BEGIN + "\n"
            + "# Added by offline-tool/trainer/install.py. Remove with:\n"
            + "#     python install.py --uninstall\n"
            + "# The import is guarded: if the trainer is missing or raises, the engine's GUI\n"
            + "# still comes up, because a mod menu is never worth a game that will not start.\n"
            + "try:\n"
            + "    import trainer\n"
            + "    trainer.install()\n"
            + "except Exception:\n"
            + "    try:\n"
            + "        import traceback\n"
            + "        hunter.printerr(\"trainer failed to load:\\n\" + traceback.format_exc())\n"
            + "    except Exception:\n"
            + "        pass\n"
            + END + "\n";

    private TrainerInstall() { }

    static File source(File base) {
        return new File(base, "trainer/py/trainer");
    }

    static boolean available(File base) {
        return new File(source(base), "__init__.py").isFile();
    }

    /** Hooked into gui_manager.py, with the package present. */
    static boolean installed(File gameDir) {
        File manager = new File(gameDir, "py/gui_manager.py");
        try {
            return new File(gameDir, "py/trainer/__init__.py").isFile() && manager.isFile()
                    && new String(Files.readAllBytes(manager.toPath()), StandardCharsets.UTF_8).contains(BEGIN);
        } catch (IOException e) {
            return false;
        }
    }

    static String install(File base, File gameDir) throws IOException {
        File py = new File(gameDir, "py");
        File manager = new File(py, "gui_manager.py");
        if (!manager.isFile()) throw new IOException("no gui_manager.py in " + py + " - is this the game folder?");
        File src = source(base);
        if (!available(base)) throw new IOException("the trainer files are missing from " + src);
        File target = new File(py, "trainer");

        // The player's own settings survive a reinstall; signatures.json is
        // updated from the shipped copy so client-update pattern fixes take effect.
        byte[] config = read(new File(target, "config.json"));
        delete(target);
        copy(src, target);
        if (config != null) Files.write(new File(target, "config.json").toPath(), config);

        File backup = new File(py, "gui_manager.py.orig");
        if (!backup.isFile()) Files.copy(manager.toPath(), backup.toPath());
        String body = new String(Files.readAllBytes(manager.toPath()), StandardCharsets.UTF_8);
        if (!body.contains(BEGIN)) {
            String trimmed = rstripNewlines(body);
            Files.write(manager.toPath(), (trimmed + "\n" + BLOCK).getBytes(StandardCharsets.UTF_8));
        }
        // Clear any stale Python 2.7 bytecode cache so the hooked gui_manager.py is loaded.
        new File(py, "gui_manager.pyc").delete();
        return "in-game menu installed - press UP and DOWN together in the game to open it";
    }

    static String uninstall(File gameDir) throws IOException {
        File py = new File(gameDir, "py");
        File manager = new File(py, "gui_manager.py");
        File backup = new File(py, "gui_manager.py.orig");
        if (backup.isFile()) {
            Files.copy(backup.toPath(), manager.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.delete(backup.toPath());
        } else if (manager.isFile()) {
            String body = new String(Files.readAllBytes(manager.toPath()), StandardCharsets.UTF_8);
            int b = body.indexOf(BEGIN), e = body.indexOf(END);
            if (b >= 0 && e > b) {
                String head = rstripNewlines(body.substring(0, b)) + "\n";
                String tail = body.substring(e + END.length());
                while (tail.startsWith("\n")) tail = tail.substring(1);
                Files.write(manager.toPath(), (head + tail).getBytes(StandardCharsets.UTF_8));
            }
        }
        // The game's Python 2.7 caches the hooked module; a stale .pyc would keep it.
        new File(py, "gui_manager.pyc").delete();
        // Like install.py: the package goes, the player's settings and log stay.
        File[] kids = new File(py, "trainer").listFiles();
        if (kids != null) {
            for (File k : kids) {
                String n = k.getName();
                if (n.equals("config.json") || n.equals("trainer.log")) continue;
                delete(k);
            }
        }
        return "in-game menu removed; the game's own files are back as Steam shipped them";
    }

    // ------------------------------------------------------------------- io

    /** Python's str.rstrip("\n"): Java's "\n+$" also matches before a final newline. */
    static String rstripNewlines(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '\n') end--;
        return s.substring(0, end);
    }

    private static byte[] read(File f) throws IOException {
        return f.isFile() ? Files.readAllBytes(f.toPath()) : null;
    }

    private static void copy(File from, File to) throws IOException {
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("cannot create " + to);
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String n = k.getName();
            // Runtime artefacts never travel: they describe another machine.
            if (n.equals("__pycache__") || n.equals("gui_capture") || n.equals("trainer.log")
                    || n.equals("config.json") || n.endsWith(".pyc") || n.endsWith(".pyo")) continue;
            if (k.isDirectory()) copy(k, new File(to, n));
            else Files.copy(k.toPath(), new File(to, n).toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void delete(File f) throws IOException {
        if (!f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) delete(k);
        if (!f.delete()) throw new IOException("cannot delete " + f + " - is the game still running?");
    }
}
