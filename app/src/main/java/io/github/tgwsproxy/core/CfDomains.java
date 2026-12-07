package io.github.tgwsproxy.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Cloudflare-proxied domains used as a WebSocket fallback (same list format as
 * Flowseal/tg-ws-proxy: domains are stored with a light letter-shift encoding).
 */
public final class CfDomains {
    private static final String[] ENCODED = {
            "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com",
            "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com",
            "dmohrsgmohcrwb.com", "vwbmtmoi.com", "khgrre.com", "ulihssf.com", "tmhqsdqmfpmk.com",
            "xwuwoqbm.com", "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com",
            "zaftuzsftqdq.com"
    };
    private static final String SUFFIX = ".co.uk";
    private static final String REMOTE_HOST = "raw.githubusercontent.com";
    private static final String REMOTE_IP = "185.199.109.133";
    private static final String REMOTE_PATH = "/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt";
    private static final int MIN_VALID = 3;

    private CfDomains() {}

    static String decode(String s) {
        if (!s.endsWith(".com")) return s;
        String p = s.substring(0, s.length() - 4);
        int n = 0;
        for (int i = 0; i < p.length(); i++) {
            if (Character.isLetter(p.charAt(i))) n++;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.isLetter(c)) {
                int base = c > '`' ? 97 : 65;
                sb.append((char) (Math.floorMod(c - base - n, 26) + base));
            } else {
                sb.append(c);
            }
        }
        return sb.append(SUFFIX).toString();
    }

    public static List<String> defaults() {
        List<String> out = new ArrayList<String>();
        for (String s : ENCODED) out.add(decode(s));
        return out;
    }

    static boolean isValidDomain(String d) {
        if (d == null || d.isEmpty() || d.length() > 253) return false;
        if (d.startsWith(".") || d.endsWith(".")) return false;
        String[] labels = d.split("\\.", -1);
        if (labels.length < 2) return false;
        for (String l : labels) {
            if (l.isEmpty() || l.length() > 63) return false;
            if (l.startsWith("-") || l.endsWith("-")) return false;
            for (int i = 0; i < l.length(); i++) {
                char c = l.charAt(i);
                if (!(Character.isLetterOrDigit(c) && c < 128) && c != '-') return false;
            }
        }
        String tld = labels[labels.length - 1];
        if (tld.length() < 2) return false;
        boolean alpha = false;
        for (int i = 0; i < tld.length(); i++) {
            if (Character.isLetter(tld.charAt(i))) alpha = true;
        }
        return alpha;
    }

    public static List<String> normalize(List<String> in) {
        Set<String> seen = new LinkedHashSet<String>();
        for (String d : in) {
            String x = d.trim().toLowerCase(Locale.ROOT);
            if (isValidDomain(x)) seen.add(x);
        }
        return new ArrayList<String>(seen);
    }

    /** Downloads the current list from GitHub. Returns an empty list on any failure. */
    public static List<String> fetchRemote(Logger log) {
        String path = REMOTE_PATH + "?" + Long.toHexString(Mtproto.RND.nextLong());
        String body = null;
        try {
            body = httpsGet(REMOTE_IP, REMOTE_HOST, path);
        } catch (IOException e) {
            log.log("DEBUG", "CF list via pinned IP failed: " + e);
        }
        if (body == null) {
            try {
                body = httpsGet(REMOTE_HOST, REMOTE_HOST, path);
            } catch (IOException e) {
                log.log("WARN", "Failed to fetch CF domain list: " + e);
                return new ArrayList<String>();
            }
        }
        List<String> decoded = new ArrayList<String>();
        for (String line : body.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            decoded.add(decode(line));
        }
        List<String> pool = normalize(decoded);
        if (pool.size() < MIN_VALID) {
            log.log("WARN", "Ignoring fetched CF domain list (valid=" + pool.size() + ")");
            return new ArrayList<String>();
        }
        return pool;
    }

    private static String httpsGet(String connectHost, String host, String path) throws IOException {
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(connectHost, 443), 8000);
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) f.createSocket(raw, host, 443, true);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(p);
            s.setSoTimeout(10000);
            s.startHandshake();
            OutputStream o = s.getOutputStream();
            // HTTP/1.0 so the server cannot answer with chunked encoding.
            o.write(("GET " + path + " HTTP/1.0\r\nHost: " + host
                    + "\r\nUser-Agent: tg-ws-proxy\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
            o.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) {
                bos.write(buf, 0, r);
                if (bos.size() > 262144) throw new IOException("response too large");
            }
            String resp = new String(bos.toByteArray(), "UTF-8");
            int sep = resp.indexOf("\r\n\r\n");
            if (sep < 0 || !resp.startsWith("HTTP/")) throw new IOException("bad response");
            String status = resp.substring(0, resp.indexOf("\r\n"));
            if (!status.contains(" 200")) throw new IOException(status);
            return resp.substring(sep + 4);
        } finally {
            try {
                raw.close();
            } catch (IOException ignore) {
                // nothing to do
            }
        }
    }
}
