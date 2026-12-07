#!/usr/bin/env python3
"""
End-to-end test of the Java proxy core against independent Python implementations of
  * an MTProto obfuscated2 *client* (with proxy secret, as Telegram clients do), and
  * a mock Telegram DC (obfuscated2 *server*) reachable over WebSocket and over plain TCP.

Usage: python3 test_core.py <classes_dir>
"""
import base64
import hashlib
import os
import socket
import struct
import subprocess
import sys
import threading
import time

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

SECRET = os.urandom(16)
SECRET_HEX = SECRET.hex()


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def ctr(key, iv):
    return Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor()


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("closed")
        buf += chunk
    return buf


# ---------------------------------------------------------------- client side
def client_handshake(tag, dc_idx):
    while True:
        init = bytearray(os.urandom(64))
        if init[0] == 0xEF or bytes(init[:4]) in (b"HEAD", b"POST", b"GET ", b"\xee" * 4, b"\xdd" * 4,
                                                  b"\x16\x03\x01\x02", b"OPTI") \
                or bytes(init[4:8]) == b"\0\0\0\0":
            continue
        break
    init[56:60] = tag
    init[60:62] = struct.pack("<h", dc_idx)
    enc_kiv = bytes(init[8:56])
    dec_kiv = enc_kiv[::-1]
    enc = ctr(hashlib.sha256(enc_kiv[:32] + SECRET).digest(), enc_kiv[32:])
    dec = ctr(hashlib.sha256(dec_kiv[:32] + SECRET).digest(), dec_kiv[32:])
    enc_init = enc.update(bytes(init))
    init[56:64] = enc_init[56:64]
    return bytes(init), enc, dec


def abridged_packet(payload):
    assert len(payload) % 4 == 0
    n = len(payload) // 4
    if n < 0x7F:
        return bytes([n]) + payload
    return b"\x7f" + n.to_bytes(3, "little") + payload


def intermediate_packet(payload):
    return struct.pack("<I", len(payload)) + payload


# ------------------------------------------------------------ mock DC (server)
class DcSession:
    """Telegram-side obfuscated2 handling for a relay init coming from the proxy."""

    def __init__(self, init):
        assert len(init) == 64
        self.dec = ctr(init[8:40], init[40:56])
        plain = self.dec.update(init)
        self.tag = plain[56:60]
        self.dc_idx = struct.unpack("<h", plain[60:62])[0]
        rev = init[8:56][::-1]
        self.enc = ctr(rev[:32], rev[32:48])


def ws_read_frame(sock):
    h = recv_exact(sock, 2)
    opcode = h[0] & 0xF
    ln = h[1] & 0x7F
    if ln == 126:
        ln = struct.unpack(">H", recv_exact(sock, 2))[0]
    elif ln == 127:
        ln = struct.unpack(">Q", recv_exact(sock, 8))[0]
    mask = recv_exact(sock, 4) if h[1] & 0x80 else None
    data = recv_exact(sock, ln)
    if mask:
        data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    return opcode, data


def ws_frame(data):
    n = len(data)
    if n < 126:
        return bytes([0x82, n]) + data
    if n < 65536:
        return bytes([0x82, 126]) + struct.pack(">H", n) + data
    return bytes([0x82, 127]) + struct.pack(">Q", n) + data


class MockDc:
    def __init__(self, kind):
        self.kind = kind  # "ws" or "tcp"
        self.srv = socket.socket()
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(8)
        self.port = self.srv.getsockname()[1]
        self.sessions = []   # (tag, dc_idx)
        self.received = []   # list of lists of plaintext messages (WS frame boundaries / TCP chunks)
        self.headers = None
        threading.Thread(target=self.loop, daemon=True).start()

    def loop(self):
        while True:
            c, _ = self.srv.accept()
            threading.Thread(target=self.serve, args=(c,), daemon=True).start()

    def serve(self, c):
        try:
            if self.kind == "ws":
                self.serve_ws(c)
            else:
                self.serve_tcp(c)
        except (EOFError, OSError):
            pass
        finally:
            c.close()

    def serve_ws(self, c):
        req = b""
        while b"\r\n\r\n" not in req:
            req += c.recv(4096)
        lines = req.decode().split("\r\n")
        self.headers = {l.split(":", 1)[0].lower(): l.split(":", 1)[1].strip() for l in lines[1:] if ":" in l}
        assert lines[0].startswith("GET /apiws HTTP/1.1"), lines[0]
        key = self.headers["sec-websocket-key"]
        acc = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        c.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                   f"Sec-WebSocket-Accept: {acc}\r\nSec-WebSocket-Protocol: binary\r\n\r\n").encode())
        op, init = ws_read_frame(c)
        assert op == 2
        sess = DcSession(init)
        self.sessions.append((sess.tag, sess.dc_idx))
        msgs = []
        self.received.append(msgs)
        while True:
            op, data = ws_read_frame(c)
            if op == 8:
                return
            plain = sess.dec.update(data)
            msgs.append(plain)
            c.sendall(ws_frame(sess.enc.update(b"ECHO" + plain)))

    def serve_tcp(self, c):
        init = recv_exact(c, 64)
        sess = DcSession(init)
        self.sessions.append((sess.tag, sess.dc_idx))
        msgs = []
        self.received.append(msgs)
        while True:
            data = c.recv(65536)
            if not data:
                return
            plain = sess.dec.update(data)
            msgs.append(plain)
            c.sendall(sess.enc.update(b"ECHO" + plain))


# --------------------------------------------------------------------- tests
def connect_proxy(port):
    s = socket.create_connection(("127.0.0.1", port), timeout=10)
    return s


def run_case(proxy_port, tag, dc_idx, packets, packer_name):
    init, enc, dec = client_handshake(tag, dc_idx)
    s = connect_proxy(proxy_port)
    s.sendall(init + enc.update(b"".join(packets)))
    expected = b"".join(b"ECHO" + p for p in packets)
    got = b""
    while len(got) < len(expected):
        chunk = s.recv(65536)
        if not chunk:
            break
        got += dec.update(chunk)
    s.close()
    assert got == expected, f"{packer_name}: echo mismatch\n got={got[:60]!r}\n exp={expected[:60]!r}"


def main():
    classes = sys.argv[1]
    ws_dc = MockDc("ws")
    tcp_dc = MockDc("tcp")
    proxy_port = free_port()

    # Proxy uses the WS mock for DC2, TCP-fallback mock for DC4 (no WS config for it).
    proc = subprocess.Popen(
        ["java", "-cp", classes, "TestProxyMain", str(proxy_port), SECRET_HEX,
         str(ws_dc.port), str(tcp_dc.port)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        line = proc.stdout.readline().strip()
        assert line == "READY", f"proxy did not start: {line!r}"
        time.sleep(0.3)

        # --- 1. abridged, DC2 via WebSocket, two packets in one TCP write must be split into 2 frames
        p1, p2 = os.urandom(8), os.urandom(32)
        run_case(proxy_port, b"\xef" * 4, 2, [abridged_packet(p1), abridged_packet(p2)], "abridged/ws")
        assert ws_dc.sessions[-1] == (b"\xef" * 4, 2), ws_dc.sessions
        assert ws_dc.received[-1] == [abridged_packet(p1), abridged_packet(p2)] or \
            b"".join(ws_dc.received[-1]) == abridged_packet(p1) + abridged_packet(p2)
        assert len(ws_dc.received[-1]) == 2, f"expected 2 WS frames, got {len(ws_dc.received[-1])}"
        assert ws_dc.headers["host"] == "kws2.web.telegram.org", ws_dc.headers
        assert ws_dc.headers["sec-websocket-protocol"] == "binary"
        print("OK  abridged over WS (2 packets -> 2 frames, headers ok)")

        # --- 2. padded intermediate (dd) with a large 70 KB packet (extended frame lengths), media DC (-2)
        big = os.urandom(70000)
        small = os.urandom(12)
        run_case(proxy_port, b"\xdd" * 4, -2, [intermediate_packet(small), intermediate_packet(big)], "dd/ws")
        assert ws_dc.sessions[-1] == (b"\xdd" * 4, -2), ws_dc.sessions
        assert b"".join(ws_dc.received[-1]) == intermediate_packet(small) + intermediate_packet(big)
        print("OK  padded-intermediate, media DC, 70KB packet over WS")

        # --- 3. intermediate
        run_case(proxy_port, b"\xee" * 4, 2, [intermediate_packet(os.urandom(64))], "intermediate/ws")
        print("OK  intermediate over WS")

        # --- 4. a packet arriving byte by byte (partial reads) must still be split correctly
        init, enc, dec = client_handshake(b"\xef" * 4, 2)
        s = connect_proxy(proxy_port)
        pk = abridged_packet(os.urandom(16))
        data = init + enc.update(pk)
        for i in range(0, len(data), 7):
            s.sendall(data[i:i + 7])
            time.sleep(0.01)
        exp = b"ECHO" + pk
        got = b""
        while len(got) < len(exp):
            got += dec.update(s.recv(4096))
        assert got == exp
        s.close()
        print("OK  fragmented input")

        # --- 5. DC4 is not in the WS config -> TCP fallback with re-encryption
        run_case(proxy_port, b"\xef" * 4, 4, [abridged_packet(os.urandom(20))], "abridged/tcp")
        assert tcp_dc.sessions[-1] == (b"\xef" * 4, 4), tcp_dc.sessions
        print("OK  TCP fallback")

        # --- 6. wrong secret is dropped without an answer
        bad = os.urandom(64)
        s = connect_proxy(proxy_port)
        s.sendall(bad)
        s.settimeout(3)
        try:
            r = s.recv(10)
        except socket.timeout:
            r = b"<timeout>"
        assert r in (b"", b"<timeout>"), r
        s.close()
        print("OK  bad handshake rejected")

        # --- 7. several concurrent sessions
        errs = []

        def worker():
            try:
                run_case(proxy_port, b"\xdd" * 4, 2, [intermediate_packet(os.urandom(100))], "concurrent")
            except Exception as e:  # noqa
                errs.append(e)

        ts = [threading.Thread(target=worker) for _ in range(12)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        assert not errs, errs
        print("OK  12 concurrent sessions")
        print("ALL TESTS PASSED")
    finally:
        proc.kill()
        err = proc.stderr.read()
        if os.environ.get("SHOW_LOG"):
            print("---- proxy log ----\n" + err)


if __name__ == "__main__":
    main()
