package offline;

import java.io.IOException;
import java.net.InetAddress;
import java.util.*;

/** Catch direct-to-server sessions before the player spends time recording one. */
final class LiveReadiness {
    private LiveReadiness() { }

    static List<String> problems() {
        List<String> out = missingRedirects(Setup.readHosts());
        if (!out.isEmpty()) return out;
        for (String host : requiredHosts()) {
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (!address.getHostAddress().equals("127.0.0.1")) {
                        out.add(host + " does not resolve exclusively to 127.0.0.1; flush DNS and restart the launcher.");
                        break;
                    }
                }
            } catch (IOException e) { out.add(host + " could not be resolved."); }
        }
        return out;
    }

    static List<String> requiredHosts() {
        return Arrays.asList("gameserver.thehunter.com", "api.thehunter.com", "apiv2.thehunter.com",
                "gameserver.thehunterbeta.com", "api.thehunterbeta.com", "apiv2.thehunterbeta.com");
    }

    static List<String> missingRedirects(String text) {
        Map<String, Set<String>> addresses = new HashMap<String, Set<String>>();
        if (text != null) for (String raw : text.split("\r?\n")) {
            String line = raw.split("#", 2)[0].trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            for (int i = 1; i < parts.length; i++) {
                String host = parts[i].toLowerCase(Locale.ROOT);
                if (!addresses.containsKey(host)) addresses.put(host, new HashSet<String>());
                addresses.get(host).add(parts[0]);
            }
        }
        List<String> out = new ArrayList<String>();
        for (String host : requiredHosts()) {
            Set<String> ips = addresses.get(host);
            if (ips == null || ips.size() != 1 || !ips.contains("127.0.0.1"))
                out.add(host + " needs an unambiguous 127.0.0.1 hosts redirect.");
        }
        for (String host : Arrays.asList("www.thehunter.com", "static.thehunter.com", "avatar.thehunter.com",
                "map.thehunter.com", "punchthrough.thehunter.com", "static.thehunterbeta.com",
                "avatar.thehunterbeta.com", "map.thehunterbeta.com")) {
            Set<String> ips = addresses.get(host);
            if (ips != null && (ips.contains("127.0.0.1") || ips.contains("::1")))
                out.add(host + " still has an offline redirect; switch to hosts_live.cmd for live capture.");
        }
        return out;
    }
}
