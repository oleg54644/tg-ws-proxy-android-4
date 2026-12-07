package io.github.tgwsproxy.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local MTProto proxy: accepts Telegram client connections, and tunnels them to the
 * Telegram DCs over WebSocket (falling back to a Cloudflare domain or plain TCP).
 * Port of the logic of Flowseal/tg-ws-proxy.
 */
public final class ProxyServer {
    private static final double IP_FAIL_COOLDOWN = 300.0;
    private static final double DC_FAIL_COOLDOWN = 60.0;
    private static final int WS_FAIL_TIMEOUT_MS = 2000;
    private static final int WS_TIMEOUT_MS = 5000;
    private static final int MAX_CF_ATTEMPTS = 6;
    private static final String WS_PATH = "/apiws";
    private static final String WS_PATH_TEST = "/apiws_test";

    private static final Map<Integer, String> DC_DEFAULT_IPS = new HashMap<Integer, String>();
    private static final Map<Integer, String> DC_TEST_IPS = new HashMap<Integer, String>();

    static {
        DC_DEFAULT_IPS.put(1, "149.154.175.50");
        DC_DEFAULT_IPS.put(2, "149.154.167.51");
        DC_DEFAULT_IPS.put(3, "149.154.175.100");
        DC_DEFAULT_IPS.put(4, "149.154.167.91");
        DC_DEFAULT_IPS.put(5, "149.154.171.5");
        DC_DEFAULT_IPS.put(203, "91.105.192.100");
        DC_TEST_IPS.put(1, "149.154.175.10");
        DC_TEST_IPS.put(2, "149.154.167.40");
        DC_TEST_IPS.put(3, "149.154.175.117");
    }

    public static final class Stats {
        public final AtomicLong connTotal = new AtomicLong();
        public final AtomicLong connActive = new AtomicLong();
        public final AtomicLong connWs = new AtomicLong();
        public final AtomicLong connCf = new AtomicLong();
        public final AtomicLong connTcp = new AtomicLong();
        public final AtomicLong connBad = new AtomicLong();
        public final AtomicLong wsErrors = new AtomicLong();
        public final AtomicLong bytesUp = new AtomicLong();
        public final AtomicLong bytesDown = new AtomicLong();

        public String summary() {
            return "total=" + connTotal + " active=" + connActive + " ws=" + connWs + " cf=" + connCf
                    + " tcp=" + connTcp + " bad=" + connBad + " ws_err=" + wsErrors
                    + " up=" + human(bytesUp.get()) + " down=" + human(bytesDown.get());
        }
    }

    private static final class Balancer {
        private List<String> domains = new ArrayList<String>();
        private final Map<Integer, String> current = new HashMap<Integer, String>();

        synchronized void update(List<String> list) {
            if (list.equals(domains)) return;
            domains = new ArrayList<String>(list);
            current.clear();
            if (domains.isEmpty()) return;
            for (int dc : new int[]{1, 2, 3, 4, 5, 203}) {
                current.put(dc, domains.get(Mtproto.RND.nextInt(domains.size())));
            }
        }

        synchronized List<String> forDc(int dc) {
            List<String> out = new ArrayList<String>();
            String cur = current.get(dc);
            if (cur != null) out.add(cur);
            List<String> rest = new ArrayList<String>(domains);
            Collections.shuffle(rest);
            for (String d : rest) {
                if (!d.equals(cur)) out.add(d);
            }
            return out;
        }

        synchronized void setCurrent(int dc, String d) {
            current.put(dc, d);
        }
    }

    private final ProxyConfig cfg;
    private final Logger log;
    private final byte[] secret;
    public final Stats stats = new Stats();
    private final Balancer balancer = new Balancer();
    private final Set<String> wsBlacklist = ConcurrentHashMap.newKeySet();
    private final Map<String, Double> dcFailUntil = new ConcurrentHashMap<String, Double>();
    private final Map<String, Double> ipFailUntil = new ConcurrentHashMap<String, Double>();
    private final Set<Socket> active = ConcurrentHashMap.newKeySet();

    private volatile boolean running = false;
    private ServerSocket server;
    private ExecutorService pool;
    private Thread acceptThread;

    public ProxyServer(ProxyConfig cfg, Logger log) {
        this.cfg = cfg;
        this.log = log;
        this.secret = ProxyConfig.fromHex(cfg.secret.trim());
    }

    // ---- lifecycle -------------------------------------------------------------

    public synchronized void start() throws IOException {
        if (running) return;
        if (!ProxyConfig.isValidSecret(cfg.secret)) throw new IOException("invalid secret");

        List<String> user = CfDomains.normalize(cfg.cfDomains);
        final boolean builtin = user.isEmpty();
        balancer.update(builtin ? CfDomains.defaults() : user);

        pool = Executors.newCachedThreadPool(new ThreadFactory() {
            private final AtomicInteger n = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "tgws-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });

        server = bind();
        running = true;

        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "tgws-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        String shownHost = "0.0.0.0".equals(cfg.host) ? "127.0.0.1" : cfg.host;
        i("Listening on " + cfg.host + ":" + getPort());
        i("Link: " + ProxyConfig.link(shownHost, getPort(), cfg.secret));
        i("DC -> IP: " + cfg.dcRedirects);
        i("Fallback: cf=" + (cfg.cfFallback ? (builtin ? "built-in list" : "user domains") : "off")
                + " tcp=" + (cfg.tcpFallback ? "on" : "off"));

        if (cfg.cfFallback && builtin && cfg.cfRefresh) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    List<String> fresh = CfDomains.fetchRemote(log);
                    if (!fresh.isEmpty() && running) {
                        balancer.update(fresh);
                        i("CF domain list updated from GitHub (" + fresh.size() + ")");
                    }
                }
            });
        }
    }

    private ServerSocket bind() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(cfg.host, cfg.port), 128);
        return s;
    }

    public synchronized void stop() {
        if (!running && server == null) return;
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignore) {
            // nothing to do
        }
        for (Socket s : active) closeQuietly(s);
        active.clear();
        if (pool != null) pool.shutdownNow();
        i("Stopped. " + stats.summary());
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        ServerSocket s = server;
        return s != null ? s.getLocalPort() : cfg.port;
    }

    /** Forget WS failure / blacklist state (call when the network changes). */
    public void resetFailures() {
        wsBlacklist.clear();
        dcFailUntil.clear();
        ipFailUntil.clear();
        d("Failure state reset");
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket c = server.accept();
                active.add(c);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            handleClient(c);
                        } finally {
                            active.remove(c);
                            closeQuietly(c);
                        }
                    }
                });
            } catch (Exception e) {
                if (!running) return;
                w("Listener error: " + e + " - restarting listener");
                try {
                    server.close();
                } catch (IOException ignore) {
                    // nothing to do
                }
                while (running) {
                    try {
                        Thread.sleep(1000);
                        server = bind();
                        i("Listener restored");
                        break;
                    } catch (InterruptedException ie) {
                        return;
                    } catch (IOException be) {
                        w("Failed to restart listener: " + be);
                    }
                }
            }
        }
    }

    // ---- client handling -------------------------------------------------------

    private void handleClient(Socket client) {
        stats.connTotal.incrementAndGet();
        stats.connActive.incrementAndGet();
        String label = String.valueOf(client.getRemoteSocketAddress());
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(10000);
            InputStream cin = client.getInputStream();
            OutputStream cout = client.getOutputStream();

            byte[] hs = new byte[Mtproto.HANDSHAKE_LEN];
            readFully(cin, hs);

            Mtproto.Parsed p = Mtproto.tryHandshake(hs, secret);
            if (p == null) {
                stats.connBad.incrementAndGet();
                w("[" + label + "] bad handshake (wrong secret or protocol)");
                return;
            }
            client.setSoTimeout(0);

            int dc = p.dc;
            boolean isMedia = p.media;
            boolean isTest = dc >= 10000;
            if (isTest) dc -= 10000;
            int dcIdx = isMedia ? -dc : dc;
            String mediaTag = isMedia ? " media" : "";
            d("[" + label + "] handshake ok: DC" + dc + mediaTag + " proto=0x" + Integer.toHexString(p.protoInt));

            byte[] relayInit = Mtproto.generateRelayInit(p.protoTag, dcIdx);
            Mtproto.Ctx ctx = Mtproto.buildCtx(p, secret, relayInit);

            String dcKey = dc + (isTest ? "t" : "") + (isMedia ? "m" : "");
            double now = nowSec();
            String wsPath = isTest ? WS_PATH_TEST : WS_PATH;
            String target = cfg.dcRedirects.get(dc);
            List<String> domains = wsDomains(dc, isMedia);

            boolean skipWs = target == null || wsBlacklist.contains(dcKey)
                    || (cfg.cfFallback && now < get(ipFailUntil, target));
            if (skipWs) {
                if (target == null) i("[" + label + "] DC" + dc + " not in config -> fallback");
                else if (wsBlacklist.contains(dcKey)) i("[" + label + "] DC" + dc + mediaTag + " WS blacklisted -> fallback");
                else i("[" + label + "] DC" + dc + mediaTag + " WS host timed out recently -> fallback");
                fallback(client, cin, cout, relayInit, label, dc, isTest, isMedia, ctx, p.protoInt);
                return;
            }

            int timeoutMs = now < get(dcFailUntil, dcKey) ? WS_FAIL_TIMEOUT_MS : WS_TIMEOUT_MS;
            WsClient ws = null;
            boolean redirected = false;
            boolean timedOut = false;
            boolean allRedirects = true;

            for (String domain : domains) {
                i("[" + label + "] DC" + dc + mediaTag + " -> wss://" + domain + wsPath + " via " + target);
                try {
                    ws = WsClient.connect(target, cfg.wsPort, domain, timeoutMs, wsPath, cfg.wsSecure);
                    allRedirects = false;
                    break;
                } catch (WsClient.HandshakeException e) {
                    stats.wsErrors.incrementAndGet();
                    if (e.isRedirect()) {
                        redirected = true;
                        w("[" + label + "] DC" + dc + mediaTag + " got " + e.status + " from " + domain);
                    } else {
                        allRedirects = false;
                        w("[" + label + "] DC" + dc + mediaTag + " WS handshake: " + e.statusLine);
                    }
                } catch (SocketTimeoutException e) {
                    stats.wsErrors.incrementAndGet();
                    timedOut = true;
                    w("[" + label + "] DC" + dc + mediaTag + " WS connect timed out via " + domain);
                    break;
                } catch (IOException e) {
                    stats.wsErrors.incrementAndGet();
                    allRedirects = false;
                    w("[" + label + "] DC" + dc + mediaTag + " WS connect failed: " + e);
                }
            }

            if (ws == null) {
                if (timedOut) {
                    ipFailUntil.put(target, now + IP_FAIL_COOLDOWN);
                    i("[" + label + "] WS host " + target + " timed out, cooldown " + (int) IP_FAIL_COOLDOWN + "s");
                }
                if (redirected && allRedirects) {
                    wsBlacklist.add(dcKey);
                    w("[" + label + "] DC" + dc + mediaTag + " blacklisted for WS (all redirects)");
                } else {
                    dcFailUntil.put(dcKey, now + DC_FAIL_COOLDOWN);
                }
                fallback(client, cin, cout, relayInit, label, dc, isTest, isMedia, ctx, p.protoInt);
                return;
            }

            ipFailUntil.remove(target);
            stats.connWs.incrementAndGet();
            ws.sendBinary(relayInit);
            bridgeWs(client, cin, cout, ws, ctx, newSplitter(relayInit, p.protoInt), label,
                    "DC" + dc + (isMedia ? "m" : ""));
        } catch (SocketTimeoutException e) {
            w("[" + label + "] timeout during handshake");
        } catch (EOFException e) {
            d("[" + label + "] client disconnected");
        } catch (IOException e) {
            d("[" + label + "] I/O: " + e);
        } catch (Exception e) {
            e("[" + label + "] unexpected: " + e);
        } finally {
            stats.connActive.decrementAndGet();
        }
    }

    // ---- fallback --------------------------------------------------------------

    private void fallback(Socket client, InputStream cin, OutputStream cout, byte[] relayInit,
                          String label, int dc, boolean isTest, boolean isMedia,
                          Mtproto.Ctx ctx, int protoInt) throws IOException {
        String mediaTag = isMedia ? " media" : "";
        Map<Integer, String> table = cfg.tcpFallbackIps != null ? cfg.tcpFallbackIps
                : (isTest ? DC_TEST_IPS : DC_DEFAULT_IPS);
        String dst = table.get(dc);

        if (cfg.cfFallback && !isTest) {
            i("[" + label + "] DC" + dc + mediaTag + " -> trying CF proxy");
            int attempts = 0;
            for (String base : balancer.forDc(dc)) {
                if (!running || ++attempts > MAX_CF_ATTEMPTS) break;
                String host = "kws" + dc + "." + base;
                WsClient ws = null;
                try {
                    ws = WsClient.connect(host, cfg.wsPort, host, 8000, WS_PATH, cfg.wsSecure);
                } catch (IOException e) {
                    w("[" + label + "] DC" + dc + mediaTag + " CF proxy failed: " + e);
                    continue;
                }
                balancer.setCurrent(dc, base);
                stats.connCf.incrementAndGet();
                ws.sendBinary(relayInit);
                bridgeWs(client, cin, cout, ws, ctx, newSplitter(relayInit, protoInt), label,
                        "DC" + dc + (isMedia ? "m" : "") + "/cf");
                return;
            }
        }

        if (cfg.tcpFallback && dst != null) {
            i("[" + label + "] DC" + dc + mediaTag + " -> TCP fallback to " + dst + ":" + cfg.tcpFallbackPort);
            Socket remote = new Socket();
            try {
                remote.setTcpNoDelay(true);
                remote.connect(new InetSocketAddress(dst, cfg.tcpFallbackPort), 10000);
            } catch (IOException e) {
                closeQuietly(remote);
                w("[" + label + "] TCP fallback to " + dst + " failed: " + e);
                return;
            }
            active.add(remote);
            try {
                stats.connTcp.incrementAndGet();
                remote.getOutputStream().write(relayInit);
                remote.getOutputStream().flush();
                bridgeTcp(client, cin, cout, remote, ctx, label);
            } finally {
                active.remove(remote);
                closeQuietly(remote);
            }
            return;
        }
        w("[" + label + "] DC" + dc + mediaTag + " no fallback available");
    }

    // ---- bridges ---------------------------------------------------------------

    private void bridgeWs(final Socket client, InputStream cin, final OutputStream cout,
                          final WsClient ws, final Mtproto.Ctx ctx, MsgSplitter splitter,
                          String label, String tag) {
        final AtomicReference<String> reason = new AtomicReference<String>("normal");
        final long start = System.nanoTime();
        final AtomicLong up = new AtomicLong();
        final AtomicLong down = new AtomicLong();

        Future<?> downTask = null;
        try {
            downTask = pool.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] data;
                        while ((data = ws.recv()) != null) {
                            stats.bytesDown.addAndGet(data.length);
                            down.addAndGet(data.length);
                            byte[] plain = Mtproto.crypt(ctx.tgDec, data, 0, data.length);
                            byte[] enc = Mtproto.crypt(ctx.cltEnc, plain, 0, plain.length);
                            cout.write(enc);
                            cout.flush();
                        }
                        reason.compareAndSet("normal", "upstream: ws_close");
                    } catch (Throwable t) {
                        reason.compareAndSet("normal", "upstream: " + t.getClass().getSimpleName());
                    } finally {
                        ws.close();
                        closeQuietly(client);
                    }
                }
            });

            byte[] buf = new byte[65536];
            int n;
            while ((n = cin.read(buf)) > 0) {
                stats.bytesUp.addAndGet(n);
                up.addAndGet(n);
                byte[] plain = Mtproto.crypt(ctx.cltDec, buf, 0, n);
                byte[] enc = Mtproto.crypt(ctx.tgEnc, plain, 0, n);
                if (splitter != null) {
                    List<byte[]> parts = splitter.split(enc, n);
                    if (parts.isEmpty()) continue;
                    if (parts.size() > 1) ws.sendBatch(parts);
                    else ws.sendBinary(parts.get(0));
                } else {
                    ws.sendBinary(enc);
                }
            }
            if (splitter != null) {
                for (byte[] tail : splitter.flush()) ws.sendBinary(tail);
            }
        } catch (Throwable t) {
            reason.compareAndSet("normal", "client: " + t.getClass().getSimpleName());
        } finally {
            ws.close();
            closeQuietly(client);
            if (downTask != null) {
                try {
                    downTask.get(5, TimeUnit.SECONDS);
                } catch (Exception ignore) {
                    // best effort
                }
            }
            double secs = (System.nanoTime() - start) / 1e9;
            i("[" + label + "] " + tag + " session closed (" + reason.get() + "): up "
                    + human(up.get()) + " down " + human(down.get()) + " in " + String.format("%.1f", secs) + "s");
        }
    }

    private void bridgeTcp(final Socket client, InputStream cin, final OutputStream cout,
                           final Socket remote, final Mtproto.Ctx ctx, String label) {
        Future<?> downTask = null;
        try {
            final InputStream rin = remote.getInputStream();
            downTask = pool.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = rin.read(buf)) > 0) {
                            stats.bytesDown.addAndGet(n);
                            byte[] plain = Mtproto.crypt(ctx.tgDec, buf, 0, n);
                            byte[] enc = Mtproto.crypt(ctx.cltEnc, plain, 0, n);
                            cout.write(enc);
                            cout.flush();
                        }
                    } catch (Throwable ignore) {
                        // connection ended
                    } finally {
                        closeQuietly(remote);
                        closeQuietly(client);
                    }
                }
            });
            OutputStream rout = remote.getOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = cin.read(buf)) > 0) {
                stats.bytesUp.addAndGet(n);
                byte[] plain = Mtproto.crypt(ctx.cltDec, buf, 0, n);
                byte[] enc = Mtproto.crypt(ctx.tgEnc, plain, 0, n);
                rout.write(enc);
                rout.flush();
            }
        } catch (Throwable ignore) {
            // connection ended
        } finally {
            closeQuietly(remote);
            closeQuietly(client);
            if (downTask != null) {
                try {
                    downTask.get(5, TimeUnit.SECONDS);
                } catch (Exception ignore) {
                    // best effort
                }
            }
            d("[" + label + "] TCP fallback session closed");
        }
    }

    // ---- helpers ---------------------------------------------------------------

    private static MsgSplitter newSplitter(byte[] relayInit, int protoInt) {
        try {
            return new MsgSplitter(relayInit, protoInt);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static List<String> wsDomains(int dc, boolean isMedia) {
        if (dc == 203) dc = 2;
        if (!isMedia) return Collections.singletonList("kws" + dc + ".web.telegram.org");
        return Arrays.asList("kws" + dc + "-1.web.telegram.org", "kws" + dc + ".web.telegram.org");
    }

    private static double get(Map<String, Double> m, String k) {
        Double v = m.get(k);
        return v == null ? 0.0 : v;
    }

    private static double nowSec() {
        return System.nanoTime() / 1e9;
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignore) {
            // nothing to do
        }
    }

    static String human(long n) {
        double v = n;
        String[] u = {"B", "KB", "MB", "GB"};
        int i = 0;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format("%.1f%s", v, u[i]);
    }

    private void d(String m) {
        if (cfg.verbose) log.log("DEBUG", m);
    }

    private void i(String m) {
        log.log("INFO", m);
    }

    private void w(String m) {
        log.log("WARN", m);
    }

    private void e(String m) {
        log.log("ERROR", m);
    }
}
