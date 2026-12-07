package io.github.tgwsproxy.core;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Runtime configuration of the proxy core. */
public final class ProxyConfig {
    public String host = "127.0.0.1";
    public int port = 1443;
    /** 32 hex characters. */
    public String secret = "";
    /** DC id -> IP of the Telegram DC used for the WebSocket TLS connection. */
    public Map<Integer, String> dcRedirects = defaultDcRedirects();
    public boolean cfFallback = true;
    /** User-provided Cloudflare domains. Empty = built-in list. */
    public List<String> cfDomains = new ArrayList<String>();
    /** Refresh the built-in CF domain list from GitHub on start. */
    public boolean cfRefresh = true;
    public boolean tcpFallback = true;
    public boolean verbose = false;

    // Advanced / test knobs (not exposed in the UI).
    public int wsPort = 443;
    public boolean wsSecure = true;
    public int tcpFallbackPort = 443;
    public Map<Integer, String> tcpFallbackIps = null;

    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern HEX32 = Pattern.compile("^[0-9a-fA-F]{32}$");

    public static Map<Integer, String> defaultDcRedirects() {
        Map<Integer, String> m = new LinkedHashMap<Integer, String>();
        m.put(2, "149.154.167.220");
        m.put(4, "149.154.167.220");
        return m;
    }

    public static String defaultDcText() {
        return "2:149.154.167.220\n4:149.154.167.220";
    }

    /**
     * Parses text like "2:149.154.167.220" (entries separated by newlines, commas or spaces).
     * Empty text gives an empty map.
     */
    public static Map<Integer, String> parseDcIps(String text) {
        Map<Integer, String> m = new LinkedHashMap<Integer, String>();
        if (text == null) return m;
        for (String entry : text.split("[\\s,;]+")) {
            entry = entry.trim();
            if (entry.isEmpty()) continue;
            int i = entry.indexOf(':');
            if (i <= 0) throw new IllegalArgumentException(entry);
            int dc;
            try {
                dc = Integer.parseInt(entry.substring(0, i));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(entry);
            }
            String ip = entry.substring(i + 1);
            if (!IPV4.matcher(ip).matches()) throw new IllegalArgumentException(entry);
            m.put(dc, ip);
        }
        return m;
    }

    public static boolean isValidSecret(String s) {
        return s != null && HEX32.matcher(s.trim()).matches();
    }

    public static String randomSecret() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        return toHex(b);
    }

    public static List<String> splitDomains(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        for (String s : text.split("[\\s,;]+")) {
            s = s.trim();
            if (!s.isEmpty() && !out.contains(s.toLowerCase())) out.add(s.toLowerCase());
        }
        return out;
    }

    public static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    public static byte[] fromHex(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4) | Character.digit(s.charAt(2 * i + 1), 16));
        }
        return b;
    }

    /** tg://proxy link for Telegram ("dd" = padded intermediate / secure mode). */
    public static String link(String host, int port, String secret) {
        return "tg://proxy?server=" + host + "&port=" + port + "&secret=dd" + secret;
    }
}
