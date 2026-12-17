package offline;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;

/**
 * Mints the local CA and the server certificate with nothing but the Java
 * standard library, so no player ever has to run certs\regenerate.cmd or find
 * keytool.
 *
 * Produces the same identity the script does - RSA 2048, SHA-256, a CA with
 * pathlen 1 and a server certificate for every name the game resolves - into
 * the same files: certs\ca.crt (what Windows is asked to trust) and
 * certs\server.p12 (what the emulator serves, password "offline").
 *
 * One deliberate difference: the CA's private key is used once, to sign, and
 * is never written anywhere. A root certificate in the Windows store whose key
 * sits in a folder would let anything that reads that folder impersonate any
 * HTTPS site on this PC. Without the key it can vouch for the one server
 * certificate it already signed and nothing else. Changing the names later
 * means a new CA, which the setup step installs automatically.
 */
final class CertGen {

    static final String PASSWORD = "offline";
    static final String SERVER_ALIAS = "offline";
    static final String CA_ALIAS = "ca";

    /** Every name the game, the launcher and local mode resolve. */
    static final String[] DNS_NAMES = {
            "thehunter.com", "*.thehunter.com",
            "thehunterbeta.com", "*.thehunterbeta.com",
            "thehunterdev.com", "*.thehunterdev.com",
            Setup.LOCAL_DOMAIN, "*." + Setup.LOCAL_DOMAIN,
            "localhost",
    };
    static final byte[] LOOPBACK = { 127, 0, 0, 1 };

    /** A preservation tool should not have a dead man's switch: 100 years. */
    static final long VALID_DAYS = 36500;

    private CertGen() { }

    /** True when certs\ has both files the emulator and the setup step need. */
    static boolean present(File certsDir) {
        return new File(certsDir, "ca.crt").isFile() && new File(certsDir, "server.p12").isFile();
    }

    /**
     * Create a fresh CA and server certificate in certsDir. Existing files are
     * kept as .bak first. The CA must be (re)installed afterwards; the setup
     * step does that.
     *
     * @return a one-line description
     */
    static String generate(File certsDir) throws IOException {
        if (!certsDir.isDirectory() && !certsDir.mkdirs()) throw new IOException("cannot create " + certsDir);
        try {
            SecureRandom random = new SecureRandom();
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048, random);
            KeyPair ca = gen.generateKeyPair();
            KeyPair server = gen.generateKeyPair();

            long now = System.currentTimeMillis();
            // An hour in the past, so a clock a little behind still accepts it.
            Date from = new Date(now - 3_600_000L);
            Date to = new Date(now + VALID_DAYS * 86_400_000L);

            byte[] caName = name("theHunter Offline Preservation", Setup.CA_NAME);
            byte[] caKeyId = keyId(ca.getPublic());
            byte[] caTbs = tbs(serial(random), caName, from, to, caName, ca.getPublic(), seq(
                    extension(OID_BASIC_CONSTRAINTS, true, seq(bool(true), integer(BigInteger.ONE))),
                    extension(OID_KEY_USAGE, true, bits(0x06, 1)),          // keyCertSign, cRLSign
                    extension(OID_SUBJECT_KEY_ID, false, octets(caKeyId))));
            X509Certificate caCert = certificate(caTbs, ca.getPrivate());

            byte[] serverName = name("theHunter Offline Preservation", "gameserver.thehunter.com");
            byte[][] sans = new byte[DNS_NAMES.length + 1][];
            for (int i = 0; i < DNS_NAMES.length; i++) {
                sans[i] = tlv(0x82, DNS_NAMES[i].getBytes(StandardCharsets.US_ASCII));
            }
            sans[DNS_NAMES.length] = tlv(0x87, LOOPBACK);
            byte[] serverTbs = tbs(serial(random), caName, from, to, serverName, server.getPublic(), seq(
                    extension(OID_SUBJECT_ALT_NAME, false, seq(sans)),
                    extension(OID_BASIC_CONSTRAINTS, false, seq()),
                    extension(OID_KEY_USAGE, false, bits(0xA0, 5)),         // digitalSignature, keyEncipherment
                    extension(OID_EXT_KEY_USAGE, false, seq(oid(OID_SERVER_AUTH))),
                    extension(OID_SUBJECT_KEY_ID, false, octets(keyId(server.getPublic()))),
                    extension(OID_AUTHORITY_KEY_ID, false, seq(tlv(0x80, caKeyId)))));
            X509Certificate serverCert = certificate(serverTbs, ca.getPrivate());

            // Prove the pair is what the client will be asked to accept before
            // anything on disk is replaced.
            caCert.verify(ca.getPublic());
            serverCert.verify(ca.getPublic());
            caCert.checkValidity();
            serverCert.checkValidity();

            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry(SERVER_ALIAS, server.getPrivate(), PASSWORD.toCharArray(),
                    new Certificate[] { serverCert, caCert });
            ks.setCertificateEntry(CA_ALIAS, caCert);
            ByteArrayOutputStream p12 = new ByteArrayOutputStream();
            ks.store(p12, PASSWORD.toCharArray());

            backup(new File(certsDir, "ca.crt"));
            backup(new File(certsDir, "server.p12"));
            replace(new File(certsDir, "server.p12"), p12.toByteArray());
            replace(new File(certsDir, "server.crt"), pem(serverCert));
            replace(new File(certsDir, "ca.crt"), pem(caCert));

            return "new certificates valid until "
                    + new SimpleDateFormat("yyyy-MM-dd").format(to) + " for " + DNS_NAMES.length
                    + " names; the CA's private key was not kept";
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("could not create certificates: " + e, e);
        }
    }

    // ------------------------------------------------------------ X.509

    private static final String OID_SHA256_RSA = "1.2.840.113549.1.1.11";
    private static final String OID_CN = "2.5.4.3";
    private static final String OID_O = "2.5.4.10";
    private static final String OID_SUBJECT_KEY_ID = "2.5.29.14";
    private static final String OID_KEY_USAGE = "2.5.29.15";
    private static final String OID_SUBJECT_ALT_NAME = "2.5.29.17";
    private static final String OID_BASIC_CONSTRAINTS = "2.5.29.19";
    private static final String OID_AUTHORITY_KEY_ID = "2.5.29.35";
    private static final String OID_EXT_KEY_USAGE = "2.5.29.37";
    private static final String OID_SERVER_AUTH = "1.3.6.1.5.5.7.3.1";

    private static byte[] tbs(BigInteger serial, byte[] issuer, Date from, Date to, byte[] subject,
                              PublicKey key, byte[] extensions) {
        return seq(
                tlv(0xA0, integer(BigInteger.valueOf(2))),        // v3
                integer(serial),
                algorithm(),
                issuer,
                seq(time(from), time(to)),
                subject,
                key.getEncoded(),                                  // already SubjectPublicKeyInfo DER
                tlv(0xA3, extensions));
    }

    private static X509Certificate certificate(byte[] tbs, PrivateKey signer) throws Exception {
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(signer);
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bitString = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bitString, 1, sig.length);    // 0 unused bits
        byte[] der = seq(tbs, algorithm(), tlv(0x03, bitString));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static byte[] algorithm() {
        return seq(oid(OID_SHA256_RSA), new byte[] { 0x05, 0x00 });
    }

    /** O first, then CN: the DER order of the DN string "CN=..., O=...". */
    private static byte[] name(String organisation, String commonName) {
        return seq(
                tlv(0x31, seq(oid(OID_O), tlv(0x0C, organisation.getBytes(StandardCharsets.UTF_8)))),
                tlv(0x31, seq(oid(OID_CN), tlv(0x0C, commonName.getBytes(StandardCharsets.UTF_8)))));
    }

    private static byte[] extension(String id, boolean critical, byte[] value) {
        return critical ? seq(oid(id), bool(true), octets(value)) : seq(oid(id), octets(value));
    }

    /** RFC 5280 allows any unique key identifier; SHA-1 of the key info is the usual one. */
    private static byte[] keyId(PublicKey key) throws Exception {
        return MessageDigest.getInstance("SHA-1").digest(key.getEncoded());
    }

    private static BigInteger serial(SecureRandom random) {
        byte[] b = new byte[16];
        random.nextBytes(b);
        b[0] &= 0x7F;
        b[0] |= 0x01;                                          // positive and never zero
        return new BigInteger(1, b);
    }

    /** UTCTime until 2049, GeneralizedTime after, as RFC 5280 requires. */
    private static byte[] time(Date d) {
        SimpleDateFormat year = new SimpleDateFormat("yyyy");
        year.setTimeZone(TimeZone.getTimeZone("UTC"));
        boolean utc = Integer.parseInt(year.format(d)) < 2050;
        SimpleDateFormat f = new SimpleDateFormat(utc ? "yyMMddHHmmss'Z'" : "yyyyMMddHHmmss'Z'");
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(utc ? 0x17 : 0x18, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    // -------------------------------------------------------------- DER

    static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int n = content.length;
        if (n < 0x80) {
            out.write(n);
        } else {
            int bytes = n > 0xFFFFFF ? 4 : n > 0xFFFF ? 3 : n > 0xFF ? 2 : 1;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) out.write((n >>> (8 * i)) & 0xFF);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    static byte[] seq(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return tlv(0x30, out.toByteArray());
    }

    private static byte[] integer(BigInteger v) { return tlv(0x02, v.toByteArray()); }
    private static byte[] bool(boolean v) { return new byte[] { 0x01, 0x01, (byte) (v ? 0xFF : 0x00) }; }
    private static byte[] octets(byte[] v) { return tlv(0x04, v); }
    private static byte[] bits(int value, int unused) { return tlv(0x03, new byte[] { (byte) unused, (byte) value }); }

    static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(Integer.parseInt(parts[0]) * 40 + Integer.parseInt(parts[1]));
        for (int i = 2; i < parts.length; i++) {
            long v = Long.parseLong(parts[i]);
            int groups = 1;
            for (long t = v >>> 7; t != 0; t >>>= 7) groups++;
            for (int g = groups - 1; g >= 0; g--) {
                int b = (int) ((v >>> (7 * g)) & 0x7F);
                out.write(g == 0 ? b : b | 0x80);
            }
        }
        return tlv(0x06, out.toByteArray());
    }

    // --------------------------------------------------------------- io

    static byte[] pem(X509Certificate c) throws Exception {
        String body = java.util.Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(c.getEncoded());
        return ("-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static void backup(File f) throws IOException {
        if (f.isFile()) {
            Files.copy(f.toPath(), new File(f.getParentFile(), f.getName() + ".bak").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void replace(File target, byte[] bytes) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp.toPath())) {
            out.write(bytes);
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
