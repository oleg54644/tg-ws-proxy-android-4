import io.github.tgwsproxy.core.Logger;
import io.github.tgwsproxy.core.ProxyConfig;
import io.github.tgwsproxy.core.ProxyServer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Starts the real ProxyServer against plain-TCP mock Telegram endpoints (for tests/test_core.py).
 * args: listenPort secretHex wsPort tcpFallbackPort mode   (mode: ws | tcp)
 */
public class TestProxyMain {
    public static void main(String[] a) throws Exception {
        ProxyConfig cfg = new ProxyConfig();
        cfg.host = "127.0.0.1";
        cfg.port = Integer.parseInt(a[0]);
        cfg.secret = a[1];
        cfg.wsPort = Integer.parseInt(a[2]);
        cfg.wsSecure = false;
        cfg.tcpFallbackPort = Integer.parseInt(a[3]);
        cfg.verbose = true;
        cfg.cfFallback = false;
        cfg.cfRefresh = false;
        Map<Integer, String> dc = new LinkedHashMap<Integer, String>();
        dc.put(2, "127.0.0.1");
        cfg.dcRedirects = dc;
        Map<Integer, String> tcp = new LinkedHashMap<Integer, String>();
        tcp.put(2, "127.0.0.1");
        tcp.put(4, "127.0.0.1");
        cfg.tcpFallbackIps = tcp;

        ProxyServer s = new ProxyServer(cfg, new Logger() {
            public void log(String level, String msg) {
                System.err.println(level + " " + msg);
            }
        });
        s.start();
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
