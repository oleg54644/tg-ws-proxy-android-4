package io.github.tgwsproxy.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;

/**
 * Splits the (already re-encrypted) client stream into individual MTProto transport
 * packets so each can be sent as its own WebSocket frame.
 */
final class MsgSplitter {
    private static final int NEED_MORE = -1;
    private static final int INVALID = 0;

    private static final class Buf {
        byte[] a = new byte[4096];
        int len = 0;

        void append(byte[] src, int off, int n) {
            if (len + n > a.length) a = Arrays.copyOf(a, Math.max(a.length * 2, len + n));
            System.arraycopy(src, off, a, len, n);
            len += n;
        }

        void consume(int n) {
            System.arraycopy(a, n, a, 0, len - n);
            len -= n;
        }
    }

    private final Cipher dec;
    private final int proto;
    private final Buf cipherBuf = new Buf();
    private final Buf plainBuf = new Buf();
    private boolean disabled = false;

    MsgSplitter(byte[] relayInit, int protoInt) {
        byte[] key = Arrays.copyOfRange(relayInit, 8, 40);
        byte[] iv = Arrays.copyOfRange(relayInit, 40, 56);
        this.dec = Mtproto.ctr(key, iv);
        Mtproto.crypt(dec, new byte[64], 0, 64);
        this.proto = protoInt;
    }

    List<byte[]> split(byte[] chunk, int n) {
        List<byte[]> parts = new ArrayList<byte[]>();
        if (n <= 0) return parts;
        if (disabled) {
            parts.add(Arrays.copyOf(chunk, n));
            return parts;
        }
        cipherBuf.append(chunk, 0, n);
        byte[] plain = Mtproto.crypt(dec, chunk, 0, n);
        plainBuf.append(plain, 0, n);

        int offset = 0;
        int bufLen = cipherBuf.len;
        while (offset < bufLen) {
            int pl = nextPacketLen(offset, bufLen - offset);
            if (pl == NEED_MORE) break;
            if (pl <= INVALID) {
                parts.add(Arrays.copyOfRange(cipherBuf.a, offset, bufLen));
                offset = bufLen;
                disabled = true;
                break;
            }
            parts.add(Arrays.copyOfRange(cipherBuf.a, offset, offset + pl));
            offset += pl;
        }
        if (offset > 0) {
            cipherBuf.consume(offset);
            plainBuf.consume(offset);
        }
        return parts;
    }

    List<byte[]> flush() {
        List<byte[]> parts = new ArrayList<byte[]>();
        if (cipherBuf.len > 0) {
            parts.add(Arrays.copyOf(cipherBuf.a, cipherBuf.len));
            cipherBuf.len = 0;
            plainBuf.len = 0;
        }
        return parts;
    }

    private int nextPacketLen(int offset, int avail) {
        if (avail <= 0) return NEED_MORE;
        if (proto == Mtproto.PROTO_ABRIDGED) return abridgedLen(offset, avail);
        if (proto == Mtproto.PROTO_INTERMEDIATE || proto == Mtproto.PROTO_PADDED) {
            return intermediateLen(offset, avail);
        }
        return INVALID;
    }

    private int abridgedLen(int offset, int avail) {
        int first = plainBuf.a[offset] & 0xFF;
        long payloadLen;
        int headerLen;
        if (first == 0x7F || first == 0xFF) {
            if (avail < 4) return NEED_MORE;
            payloadLen = ((plainBuf.a[offset + 1] & 0xFFL)
                    | ((plainBuf.a[offset + 2] & 0xFFL) << 8)
                    | ((plainBuf.a[offset + 3] & 0xFFL) << 16)) * 4;
            headerLen = 4;
        } else {
            payloadLen = (first & 0x7F) * 4L;
            headerLen = 1;
        }
        if (payloadLen <= 0) return INVALID;
        long packetLen = headerLen + payloadLen;
        if (packetLen > Integer.MAX_VALUE / 2) return INVALID;
        if (avail < packetLen) return NEED_MORE;
        return (int) packetLen;
    }

    private int intermediateLen(int offset, int avail) {
        if (avail < 4) return NEED_MORE;
        long payloadLen = ((plainBuf.a[offset] & 0xFFL)
                | ((plainBuf.a[offset + 1] & 0xFFL) << 8)
                | ((plainBuf.a[offset + 2] & 0xFFL) << 16)
                | ((plainBuf.a[offset + 3] & 0xFFL) << 24)) & 0x7FFFFFFFL;
        if (payloadLen <= 0) return INVALID;
        long packetLen = 4 + payloadLen;
        if (packetLen > Integer.MAX_VALUE / 2) return INVALID;
        if (avail < packetLen) return NEED_MORE;
        return (int) packetLen;
    }
}
