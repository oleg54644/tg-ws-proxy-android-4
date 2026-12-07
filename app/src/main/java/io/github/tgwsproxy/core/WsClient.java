package io.github.tgwsproxy.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal blocking RFC 6455 WebSocket client (binary frames only). */
public final class WsClient implements Closeable {
    private static final int OP_CONT = 0x0;
    private static final int OP_TEXT = 0x1;
    private static final int OP_BINARY = 0x2;
    private static final int OP_CLOSE = 0x8;
    private static final int OP_PING = 0x9;
    private static final int OP_PONG = 0xA;
    private static final int MAX_MESSAGE = 16 * 1024 * 1024;

    public static final class HandshakeException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int status;
        public final String statusLine;
        public final String location;

        HandshakeException(int status, String statusLine, String location) {
            super("HTTP " + status + ": " + statusLine);
            this.status = status;
            this.statusLine = statusLine;
            this.location = location;
        }

        public boolean isRedirect() {
            return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final ByteArrayOutputStream frag = new ByteArrayOutputStream();
    private volatile boolean closed = false;

    private WsClient(Socket socket, InputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    /**
     * @param host   address to connect to (IP or hostname)
     * @param domain TLS SNI / certificate name / HTTP Host header
     */
    public static WsClient connect(String host, int port, String domain, int timeoutMs,
                                   String path, boolean secure) throws IOException {
        Socket raw = new Socket();
        try {
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            raw.connect(new InetSocketAddress(host, port), Math.min(timeoutMs, 10000));
            Socket s = raw;
            if (secure) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ss = (SSLSocket) f.createSocket(raw, domain, port, true);
                SSLParameters p = ss.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                ss.setSSLParameters(p);
                ss.setSoTimeout(timeoutMs);
                ss.startHandshake();
                s = ss;
            }
            s.setSoTimeout(timeoutMs);

            byte[] keyBytes = new byte[16];
            Mtproto.RND.nextBytes(keyBytes);
            String wsKey = base64(keyBytes);
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + domain + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: binary\r\n"
                    + "\r\n";
            OutputStream o = s.getOutputStream();
            o.write(req.getBytes("US-ASCII"));
            o.flush();

            BufferedInputStream bin = new BufferedInputStream(s.getInputStream(), 65536);
            String statusLine = readLine(bin);
            if (statusLine == null) throw new HandshakeException(0, "empty response", null);
            Map<String, String> headers = new HashMap<String, String>();
            String line;
            int count = 0;
            while ((line = readLine(bin)) != null && !line.isEmpty()) {
                if (++count > 100) break;
                int i = line.indexOf(':');
                if (i > 0) {
                    headers.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
                }
            }
            String[] parts = statusLine.split(" ", 3);
            int status = 0;
            try {
                if (parts.length >= 2) status = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignore) {
                // status stays 0
            }
            if (status != 101) {
                throw new HandshakeException(status, statusLine, headers.get("location"));
            }
            s.setSoTimeout(0);
            return new WsClient(s, bin, o);
        } catch (IOException e) {
            closeQuietly(raw);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(raw);
            throw e;
        }
    }

    private static final String B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /** Tiny standard Base64 encoder (java.util.Base64 needs API 26, we support API 24). */
    static String base64(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int b0 = d[i] & 0xFF;
            int b1 = i + 1 < d.length ? d[i + 1] & 0xFF : 0;
            int b2 = i + 2 < d.length ? d[i + 2] & 0xFF : 0;
            sb.append(B64.charAt(b0 >> 2));
            sb.append(B64.charAt(((b0 & 3) << 4) | (b1 >> 4)));
            sb.append(i + 1 < d.length ? B64.charAt(((b1 & 15) << 2) | (b2 >> 6)) : '=');
            sb.append(i + 2 < d.length ? B64.charAt(b2 & 63) : '=');
        }
        return sb.toString();
    }

    /** Reads a CRLF terminated line; returns null at EOF before any byte. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') sb.setLength(n - 1);
                return sb.toString();
            }
            sb.append((char) c);
            if (sb.length() > 16384) throw new IOException("header line too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    public void sendBinary(byte[] data) throws IOException {
        sendFrame(OP_BINARY, data, 0, data.length);
    }

    public void sendBatch(List<byte[]> parts) throws IOException {
        if (closed) throw new IOException("WebSocket closed");
        synchronized (writeLock) {
            for (byte[] p : parts) out.write(buildFrame(OP_BINARY, p, 0, p.length));
            out.flush();
        }
    }

    private void sendFrame(int opcode, byte[] data, int off, int len) throws IOException {
        if (closed) throw new IOException("WebSocket closed");
        byte[] frame = buildFrame(opcode, data, off, len);
        synchronized (writeLock) {
            out.write(frame);
            out.flush();
        }
    }

    /** Returns the next binary message, or null once the peer closed the connection. */
    public byte[] recv() throws IOException {
        while (!closed) {
            int b0 = in.read();
            int b1 = in.read();
            if (b0 < 0 || b1 < 0) throw new EOFException("ws eof");
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            long len = b1 & 0x7F;
            if (len == 126) {
                byte[] x = readFully(2);
                len = ((x[0] & 0xFF) << 8) | (x[1] & 0xFF);
            } else if (len == 127) {
                byte[] x = readFully(8);
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | (x[i] & 0xFF);
            }
            if (len < 0 || len > MAX_MESSAGE) throw new IOException("WS frame too large: " + len);
            byte[] mask = null;
            if ((b1 & 0x80) != 0) mask = readFully(4);
            byte[] payload = readFully((int) len);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            if (opcode == OP_CLOSE) {
                closed = true;
                closeQuietly(socket);
                return null;
            }
            if (opcode == OP_PING) {
                try {
                    sendFrame(OP_PONG, payload, 0, payload.length);
                } catch (IOException ignore) {
                    // the next read will fail
                }
                continue;
            }
            if (opcode == OP_PONG) continue;
            if (opcode == OP_CONT || opcode == OP_TEXT || opcode == OP_BINARY) {
                if (fin && frag.size() == 0) return payload;
                frag.write(payload, 0, payload.length);
                if (frag.size() > MAX_MESSAGE) throw new IOException("WS message too large");
                if (!fin) continue;
                byte[] msg = frag.toByteArray();
                frag.reset();
                return msg;
            }
        }
        return null;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("ws eof");
            off += r;
        }
        return b;
    }

    static byte[] buildFrame(int opcode, byte[] data, int off, int len) {
        int hdr = len < 126 ? 2 : (len < 65536 ? 4 : 10);
        byte[] f = new byte[hdr + 4 + len];
        f[0] = (byte) (0x80 | opcode);
        if (len < 126) {
            f[1] = (byte) (0x80 | len);
        } else if (len < 65536) {
            f[1] = (byte) (0x80 | 126);
            f[2] = (byte) (len >> 8);
            f[3] = (byte) len;
        } else {
            f[1] = (byte) (0x80 | 127);
            long l = len;
            for (int i = 0; i < 8; i++) f[2 + i] = (byte) (l >>> (56 - 8 * i));
        }
        byte[] mask = new byte[4];
        Mtproto.RND.nextBytes(mask);
        System.arraycopy(mask, 0, f, hdr, 4);
        for (int i = 0; i < len; i++) f[hdr + 4 + i] = (byte) (data[off + i] ^ mask[i & 3]);
        return f;
    }

    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(socket);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignore) {
            // nothing to do
        }
    }
}
