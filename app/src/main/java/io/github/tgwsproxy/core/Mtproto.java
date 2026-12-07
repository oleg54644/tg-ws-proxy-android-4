package io.github.tgwsproxy.core;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** MTProto obfuscated2 transport: handshake parsing, relay init generation, key setup. */
final class Mtproto {
    static final int HANDSHAKE_LEN = 64;
    static final int SKIP = 8;
    static final int PREKEY = 32;
    static final int KEY = 32;
    static final int IV = 16;
    static final int TAG_POS = 56;
    static final int DC_POS = 60;

    static final int PROTO_ABRIDGED = 0xEFEFEFEF;
    static final int PROTO_INTERMEDIATE = 0xEEEEEEEE;
    static final int PROTO_PADDED = 0xDDDDDDDD;

    private static final byte[] TAG_ABRIDGED = {(byte) 0xEF, (byte) 0xEF, (byte) 0xEF, (byte) 0xEF};
    private static final byte[] TAG_INTERMEDIATE = {(byte) 0xEE, (byte) 0xEE, (byte) 0xEE, (byte) 0xEE};
    private static final byte[] TAG_SECURE = {(byte) 0xDD, (byte) 0xDD, (byte) 0xDD, (byte) 0xDD};

    private static final byte[][] RESERVED_STARTS = {
            {0x48, 0x45, 0x41, 0x44}, // HEAD
            {0x50, 0x4F, 0x53, 0x54}, // POST
            {0x47, 0x45, 0x54, 0x20}, // GET
            {(byte) 0xEE, (byte) 0xEE, (byte) 0xEE, (byte) 0xEE},
            {(byte) 0xDD, (byte) 0xDD, (byte) 0xDD, (byte) 0xDD},
            {0x16, 0x03, 0x01, 0x02},
            {0x4F, 0x50, 0x54, 0x49}, // OPTI
    };

    static final SecureRandom RND = new SecureRandom();

    private Mtproto() {}

    static final class Parsed {
        int dc;
        boolean media;
        int protoInt;
        byte[] protoTag;
        /** handshake[8..56): prekey(32) + iv(16) */
        byte[] decPrekeyIv;
        /** client->proxy decryptor, already advanced past the 64-byte init */
        Cipher cltDec;
    }

    static final class Ctx {
        Cipher cltDec;  // decrypt data from client
        Cipher cltEnc;  // encrypt data to client
        Cipher tgEnc;   // encrypt data to Telegram
        Cipher tgDec;   // decrypt data from Telegram
    }

    static byte[] sha256(byte[] a, byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(a);
            md.update(b);
            return md.digest();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static Cipher ctr(byte[] key, byte[] iv) {
        try {
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return c;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] crypt(Cipher c, byte[] in, int off, int len) {
        if (len == 0) return new byte[0];
        byte[] out = c.update(in, off, len);
        if (out == null || out.length != len) {
            throw new IllegalStateException("unexpected CTR output length");
        }
        return out;
    }

    static byte[] reverse(byte[] a) {
        byte[] r = new byte[a.length];
        for (int i = 0; i < a.length; i++) r[i] = a[a.length - 1 - i];
        return r;
    }

    /** Returns null when the secret or protocol does not match. */
    static Parsed tryHandshake(byte[] hs, byte[] secret) {
        byte[] prekeyIv = Arrays.copyOfRange(hs, SKIP, SKIP + PREKEY + IV);
        byte[] prekey = Arrays.copyOfRange(prekeyIv, 0, PREKEY);
        byte[] iv = Arrays.copyOfRange(prekeyIv, PREKEY, PREKEY + IV);
        byte[] key = sha256(prekey, secret);

        Cipher dec = ctr(key, iv);
        byte[] d = crypt(dec, hs, 0, hs.length);

        byte[] tag = Arrays.copyOfRange(d, TAG_POS, TAG_POS + 4);
        int protoInt;
        if (Arrays.equals(tag, TAG_ABRIDGED)) protoInt = PROTO_ABRIDGED;
        else if (Arrays.equals(tag, TAG_INTERMEDIATE)) protoInt = PROTO_INTERMEDIATE;
        else if (Arrays.equals(tag, TAG_SECURE)) protoInt = PROTO_PADDED;
        else return null;

        int dcIdx = (short) ((d[DC_POS] & 0xFF) | ((d[DC_POS + 1] & 0xFF) << 8));

        Parsed p = new Parsed();
        p.dc = Math.abs(dcIdx);
        p.media = dcIdx < 0;
        p.protoInt = protoInt;
        p.protoTag = tag;
        p.decPrekeyIv = prekeyIv;
        p.cltDec = dec;
        return p;
    }

    static byte[] generateRelayInit(byte[] protoTag, int dcIdx) {
        byte[] rnd = new byte[HANDSHAKE_LEN];
        while (true) {
            RND.nextBytes(rnd);
            if ((rnd[0] & 0xFF) == 0xEF) continue;
            if (startsReserved(rnd)) continue;
            if (rnd[4] == 0 && rnd[5] == 0 && rnd[6] == 0 && rnd[7] == 0) continue;
            break;
        }

        byte[] encKey = Arrays.copyOfRange(rnd, SKIP, SKIP + PREKEY);
        byte[] encIv = Arrays.copyOfRange(rnd, SKIP + PREKEY, SKIP + PREKEY + IV);
        Cipher enc = ctr(encKey, encIv);

        byte[] tailPlain = new byte[8];
        System.arraycopy(protoTag, 0, tailPlain, 0, 4);
        tailPlain[4] = (byte) dcIdx;
        tailPlain[5] = (byte) (dcIdx >> 8);
        byte[] r2 = new byte[2];
        RND.nextBytes(r2);
        tailPlain[6] = r2[0];
        tailPlain[7] = r2[1];

        byte[] full = crypt(enc, rnd, 0, rnd.length);
        byte[] result = rnd.clone();
        for (int i = 0; i < 8; i++) {
            byte keystream = (byte) (full[56 + i] ^ rnd[56 + i]);
            result[56 + i] = (byte) (tailPlain[i] ^ keystream);
        }
        return result;
    }

    private static boolean startsReserved(byte[] rnd) {
        for (byte[] r : RESERVED_STARTS) {
            if (rnd[0] == r[0] && rnd[1] == r[1] && rnd[2] == r[2] && rnd[3] == r[3]) return true;
        }
        return false;
    }

    static Ctx buildCtx(Parsed p, byte[] secret, byte[] relayInit) {
        Ctx c = new Ctx();
        c.cltDec = p.cltDec;

        byte[] revPrekeyIv = reverse(p.decPrekeyIv);
        byte[] cltEncKey = sha256(Arrays.copyOfRange(revPrekeyIv, 0, PREKEY), secret);
        byte[] cltEncIv = Arrays.copyOfRange(revPrekeyIv, PREKEY, PREKEY + IV);
        c.cltEnc = ctr(cltEncKey, cltEncIv);

        byte[] relayEncKey = Arrays.copyOfRange(relayInit, SKIP, SKIP + PREKEY);
        byte[] relayEncIv = Arrays.copyOfRange(relayInit, SKIP + PREKEY, SKIP + PREKEY + IV);
        byte[] relayRev = reverse(Arrays.copyOfRange(relayInit, SKIP, SKIP + PREKEY + IV));
        byte[] relayDecKey = Arrays.copyOfRange(relayRev, 0, KEY);
        byte[] relayDecIv = Arrays.copyOfRange(relayRev, KEY, KEY + IV);

        c.tgEnc = ctr(relayEncKey, relayEncIv);
        c.tgDec = ctr(relayDecKey, relayDecIv);
        crypt(c.tgEnc, new byte[HANDSHAKE_LEN], 0, HANDSHAKE_LEN); // skip the init we already sent
        return c;
    }
}
