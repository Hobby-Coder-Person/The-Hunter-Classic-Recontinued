package offline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * "Back up my hunters": data\ and mods\ into one zip a player can put on a
 * USB stick. Paths inside the zip are relative to the app folder, so restoring
 * is unzipping it back into that folder.
 *
 * Left out: certs\ (made per PC, and a CA key must never travel), logs\, the
 * recorder's scratch folder and temporary files. Written to a .part file and
 * renamed only when complete, so a cancelled or failed backup never looks like
 * a good one.
 */
final class Backup {

    private Backup() { }

    static String write(File base, File zip) throws IOException {
        File part = new File(zip.getPath() + ".part");
        long[] totals = new long[2];
        try (OutputStream raw = Files.newOutputStream(part.toPath());
             ZipOutputStream out = new ZipOutputStream(raw)) {
            for (String top : new String[] { "data", "mods" }) {
                add(out, base, new File(base, top), totals);
            }
            ZipEntry readme = new ZipEntry("BACKUP-README.txt");
            out.putNextEntry(readme);
            out.write(("theHunter Offline backup, made " + new java.util.Date() + "\r\n\r\n"
                    + "To restore: unzip this into the theHunter Offline folder (the one with\r\n"
                    + "\"theHunter Offline.exe\" in it) and let it replace the files.\r\n\r\n"
                    + "Contains saved accounts with sign-in details. Do not share it.\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        Files.move(part.toPath(), zip.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return totals[0] + " files, " + (totals[1] / (1024 * 1024)) + " MB before compression.";
    }

    private static void add(ZipOutputStream out, File base, File f, long[] totals) throws IOException {
        String rel = base.toPath().relativize(f.toPath()).toString().replace('\\', '/');
        if (rel.equals("data/capture/live-work") || rel.endsWith(".tmp") || rel.endsWith(".part")) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids == null) return;
            java.util.Arrays.sort(kids);
            for (File k : kids) add(out, base, k, totals);
            return;
        }
        if (!f.isFile()) return;
        ZipEntry e = new ZipEntry(rel);
        e.setTime(f.lastModified());
        out.putNextEntry(e);
        try (InputStream in = Files.newInputStream(f.toPath())) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.closeEntry();
        totals[0]++;
        totals[1] += f.length();
    }
}
