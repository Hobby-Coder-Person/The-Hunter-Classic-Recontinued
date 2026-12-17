package offline;

import java.io.IOException;
import java.security.Security;
import java.util.*;
import javax.net.ssl.*;

/** Opt-in compatibility for the shipped CEF 1.1364 browser, in a dedicated local JVM. */
final class LegacyTls {
    private LegacyTls() { }
    static boolean enabled() { return Boolean.getBoolean("offline.legacyTls"); }

    static void prepare(String bindAddress) throws IOException {
        if (!enabled()) return;
        if (!"127.0.0.1".equals(bindAddress))
            throw new IOException("Legacy browser TLS is restricted to the 127.0.0.1 listener.");
        // JSSE's algorithm policy is process-wide. Never edit java.security on disk.
        // Official upstream HTTPS uses curl with TLS 1.2+, outside this JVM.
        String policy = Security.getProperty("jdk.tls.disabledAlgorithms");
        if (policy == null) throw new IOException("Cannot read the JVM TLS policy.");
        List<String> keep = new ArrayList<String>();
        for (String part : policy.split(",")) {
            String name = part.trim();
            if (!name.equals("TLSv1") && !name.equals("TLSv1.1")) keep.add(name);
        }
        Security.setProperty("jdk.tls.disabledAlgorithms", String.join(", ", keep));
    }

    static HttpsConfiguratorAdapter configurator(SSLContext context) {
        return new HttpsConfiguratorAdapter(context);
    }

    static final class HttpsConfiguratorAdapter extends com.sun.net.httpserver.HttpsConfigurator {
        HttpsConfiguratorAdapter(SSLContext context) { super(context); }
        @Override public void configure(com.sun.net.httpserver.HttpsParameters parameters) {
            SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
            if (enabled()) {
                Set<String> supported = new HashSet<String>(Arrays.asList(getSSLContext().getSupportedSSLParameters().getProtocols()));
                List<String> protocols = new ArrayList<String>();
                for (String version : Arrays.asList("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1"))
                    if (supported.contains(version)) protocols.add(version);
                ssl.setProtocols(protocols.toArray(new String[0]));
            }
            parameters.setSSLParameters(ssl);
        }
    }
}
