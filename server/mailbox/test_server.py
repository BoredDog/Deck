"""Tests for the Deck mailbox. Run: python3 -m unittest -v test_server.py"""
import base64
import http.client
import io
import json
import os
import socket
import sys
import tempfile
import threading
import time
import types
import unittest
from urllib.parse import quote, urlencode

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server  # noqa: E402

TOKEN = "test-token-0123456789abcdef"
BOX = "145e0dce2c533b8b5f1d0b0fde5e860a"
LIMITS = ("MAX_BODY", "MAX_RESPONSE", "QUEUE_MSGS", "QUEUE_BYTES", "TOTAL_BYTES", "MAX_BOXES", "MAX_WAIT", "MAX_CONNECTIONS")


def box(i):
    return f"{i:032x}"


class MailboxTest(unittest.TestCase):
    def setUp(self):
        self.saved = {k: getattr(server, k) for k in LIMITS + ("now", "BACKUP_DIR", "TRANSFER_DIR", "MAX_TRANSFER",
                                                               "MAX_TRANSFERS", "MAX_DOWNLOAD", "disk_usage")}
        self.tmp = tempfile.TemporaryDirectory()
        server.BACKUP_DIR = self.backup = os.path.join(self.tmp.name, "backup")
        self.outside = os.path.join(self.tmp.name, "outside")
        os.mkdir(self.backup)
        os.mkdir(self.outside)
        server.TRANSFER_DIR = self.transfers = os.path.join(self.tmp.name, "transfers")
        server.disk_usage = lambda path: types.SimpleNamespace(free=1 << 50)
        self.start()

    def start(self):
        self.store = server.Store(os.path.join(self.tmp.name, "mailbox.sqlite3"))
        self.srv = server.Server(("127.0.0.1", 0), self.store, TOKEN)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def stop(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.store.db.close()

    def tearDown(self):
        self.stop()
        for k, v in self.saved.items():
            setattr(server, k, v)
        self.tmp.cleanup()

    def req(self, method, path, body=None, headers=None, token=TOKEN, timeout=10):
        h = {"Authorization": f"Bearer {token}"} if token is not None else {}
        h.update(headers or {})
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            c.request(method, path, body=body, headers=h)
            r = c.getresponse()
            return r.status, r.read()
        finally:
            c.close()

    def raw(self, data):
        """Send raw bytes, return the status code of the reply."""
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall(data)
            return int(s.recv(1024).split(b" ", 2)[1])

    def post(self, body, b=BOX, to="mac", slot=None, prefix="/v1"):
        status, out = self.req("POST", f"{prefix}/box/{b}/{to}", body, {"X-Deck-Slot": slot} if slot else None)
        return status, (json.loads(out)["id"] if status == 200 else None)

    def get(self, b=BOX, to="mac", after=0, wait=0):
        status, out = self.req("GET", f"/v1/box/{b}/{to}?after={after}&wait={wait}", timeout=60)
        self.assertEqual(status, 200)
        return [(m["id"], base64.b64decode(m["body"])) for m in json.loads(out)["messages"]]

    # --- auth, routing, methods

    def test_health_both_prefixes(self):
        self.assertEqual(self.req("GET", "/v1/health"), (200, b"ok\n"))
        self.assertEqual(self.req("GET", "/deck/v1/health"), (200, b"ok\n"))

    def test_auth(self):
        for token in (None, "wrong", TOKEN + "x", TOKEN[:-1], "é"):
            self.assertEqual(self.req("GET", "/v1/health", token=token)[0], 401, token)
        self.assertEqual(self.req("POST", f"/v1/box/{BOX}/mac", b"x", token=None)[0], 401)
        self.assertEqual(self.req("GET", "/v1/health", headers={"Authorization": TOKEN})[0], 401)

    def test_404(self):
        for path in (f"/v1/box/{BOX.upper()}/mac", f"/v1/box/{BOX[:-1]}/mac", f"/v1/box/{BOX}0/mac",
                     f"/v1/box/{BOX}/other", f"/v1/box/{BOX}/mac/", "/v1/healthz", "/", "/deck",
                     f"/deck/deck/v1/box/{BOX}/mac", f"/v2/box/{BOX}/mac"):
            self.assertEqual(self.req("GET", path)[0], 404, path)

    def test_405(self):
        for method in ("PUT", "PATCH", "OPTIONS", "HEAD", "BREW"):
            self.assertEqual(self.req(method, f"/v1/box/{BOX}/mac")[0], 405, method)
        self.assertEqual(self.req("POST", "/v1/health", b"")[0], 405)
        self.assertEqual(self.req("DELETE", "/v1/health")[0], 405)

    # --- post / get / delete

    def test_post_get_order_and_prefixes(self):
        ids = [self.post(b"one")[1], self.post(b"\x00\xff" * 10, prefix="/deck/v1")[1], self.post(b"three")[1]]
        self.assertEqual(ids, sorted(ids))
        self.assertEqual(self.get(), list(zip(ids, [b"one", b"\x00\xff" * 10, b"three"])))
        self.assertEqual(self.get(after=ids[0]), list(zip(ids[1:], [b"\x00\xff" * 10, b"three"])))
        self.assertEqual(self.get(after=ids[2]), [])
        self.assertEqual(self.get(to="phone"), [])          # queues are separate
        self.assertEqual(self.get(b=box(1)), [])            # boxes are separate
        status, out = self.req("GET", f"/deck/v1/box/{BOX}/mac")
        self.assertEqual((status, len(json.loads(out)["messages"])), (200, 3))

    def test_bad_query(self):
        self.assertEqual(self.req("GET", f"/v1/box/{BOX}/mac?after=x")[0], 400)
        self.assertEqual(self.req("DELETE", f"/v1/box/{BOX}/mac")[0], 400)  # upto required

    def test_slot_replace(self):
        self.post(b"snap1", to="phone", slot="snapshot")
        _, other = self.post(b"plain", to="phone")
        self.post(b"snapA", to="mac", slot="snapshot")  # other queue: untouched
        _, last = self.post(b"snap2", to="phone", slot="snapshot")
        self.assertEqual(self.get(to="phone"), [(other, b"plain"), (last, b"snap2")])
        self.assertEqual([b for _, b in self.get(to="mac")], [b"snapA"])
        for bad in ("Snap", "a1", "x" * 17, "a-b"):
            self.assertEqual(self.post(b"x", slot=bad)[0], 400, bad)

    def test_delete_upto(self):
        ids = [self.post(f"m{i}".encode())[1] for i in range(3)]
        self.assertEqual(self.req("DELETE", f"/v1/box/{BOX}/mac?upto={ids[1]}"), (204, b""))
        self.assertEqual(self.get(), [(ids[2], b"m2")])
        self.assertEqual(self.req("DELETE", f"/deck/v1/box/{BOX}/mac?upto={ids[2]}")[0], 204)
        self.assertEqual(self.get(), [])
        # ids keep rising after everything was deleted
        self.assertGreater(self.post(b"new")[1], ids[2])

    # --- body size and length checks

    def test_413_without_reading_body(self):
        head = (f"POST /v1/box/{BOX}/mac HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {TOKEN}\r\n"
                f"Content-Length: {server.MAX_BODY + 1}\r\n\r\n").encode()
        self.assertEqual(self.raw(head), 413)  # answered at once, no body sent
        server.MAX_BODY = 10
        self.assertEqual(self.post(b"x" * 11)[0], 413)
        self.assertEqual(self.post(b"x" * 10)[0], 200)

    def test_bad_content_length(self):
        base = f"POST /v1/box/{BOX}/mac HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {TOKEN}\r\n"
        self.assertEqual(self.raw((base + "\r\n").encode()), 411)
        self.assertEqual(self.raw((base + "Transfer-Encoding: chunked\r\n\r\n").encode()), 411)
        for bad in ("abc", "-1", "1e3", " ", "99999999999999999"):
            self.assertEqual(self.raw((base + f"Content-Length: {bad}\r\n\r\n").encode()), 400, bad)
        # body shorter than promised: client closes its side
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall((base + "Content-Length: 10\r\n\r\nabc").encode())
            s.shutdown(socket.SHUT_WR)
            self.assertIn(b" 400 ", s.recv(1024))
        self.assertEqual(self.get(), [])

    # --- long-poll

    def test_long_poll_wakes_on_post(self):
        threading.Timer(0.5, lambda: self.post(b"late")).start()
        t = time.monotonic()
        msgs = self.get(wait=20)
        self.assertEqual([b for _, b in msgs], [b"late"])
        self.assertLess(time.monotonic() - t, 5)

    def test_long_poll_ignores_other_queue(self):
        threading.Timer(0.3, lambda: self.post(b"other", to="phone")).start()
        t = time.monotonic()
        self.assertEqual(self.get(wait=1), [])
        self.assertGreaterEqual(time.monotonic() - t, 0.9)

    def test_long_poll_times_out_and_clamps(self):
        t = time.monotonic()
        self.assertEqual(self.get(wait=1), [])
        self.assertGreaterEqual(time.monotonic() - t, 0.9)
        server.MAX_WAIT = 1
        t = time.monotonic()
        self.assertEqual(self.get(wait=999), [])
        self.assertLess(time.monotonic() - t, 5)
        t = time.monotonic()
        self.assertEqual(self.get(wait=-5), [])
        self.assertLess(time.monotonic() - t, 0.5)
        self.assertEqual(self.store.waiters, {})  # no leftover per-queue state

    def test_wait_returns_at_once_when_messages_exist(self):
        self.post(b"here")
        t = time.monotonic()
        self.assertEqual(len(self.get(wait=20)), 1)
        self.assertLess(time.monotonic() - t, 1)

    # --- limits

    def test_queue_message_limit(self):
        server.QUEUE_MSGS = 3
        for i in range(3):
            self.assertEqual(self.post(b"x")[0], 200)
        self.assertEqual(self.post(b"x")[0], 507)
        self.assertEqual(self.post(b"x", slot="s")[0], 507)  # failed POST changes nothing
        self.assertEqual(len(self.get()), 3)
        self.assertEqual(self.post(b"x", to="phone")[0], 200)  # limit is per queue

    def test_slot_replace_frees_room(self):
        server.QUEUE_MSGS = 2
        self.post(b"a")
        self.post(b"s1", slot="snapshot")
        self.assertEqual(self.post(b"s2", slot="snapshot")[0], 200)
        self.assertEqual([b for _, b in self.get()], [b"a", b"s2"])

    def test_queue_byte_limit(self):
        server.QUEUE_BYTES = 100
        self.assertEqual(self.post(b"x" * 60)[0], 200)
        self.assertEqual(self.post(b"x" * 41)[0], 507)
        self.assertEqual(self.post(b"x" * 40)[0], 200)

    def test_total_byte_limit(self):
        server.TOTAL_BYTES = 100
        self.assertEqual(self.post(b"x" * 60)[0], 200)
        self.assertEqual(self.post(b"x" * 41, b=box(1), to="phone")[0], 507)  # counts every queue
        self.assertEqual(self.post(b"x" * 41, slot="s")[0], 507)  # failed POST changes nothing
        self.assertEqual(len(self.get()), 1)
        self.assertEqual(self.post(b"x" * 40, b=box(1))[0], 200)

    def test_limits(self):
        self.assertEqual((server.MAX_BODY, server.MAX_RESPONSE, server.TOTAL_BYTES), (8 << 20, 12 << 20, 1 << 30))

    def test_box_limit(self):
        for i in range(16):
            self.assertEqual(self.post(b"x", b=box(i))[0], 200)
        self.assertEqual(self.post(b"x", b=box(16))[0], 507)
        self.assertEqual(self.post(b"x", b=box(3), to="phone")[0], 200)  # known box still fine
        self.req("DELETE", f"/v1/box/{box(0)}/mac?upto=999999")
        self.assertEqual(self.post(b"x", b=box(16))[0], 200)  # an emptied box frees its place

    def test_response_cap(self):
        server.MAX_RESPONSE = 500  # each 150-byte body is 200 base64 chars + 32 overhead
        ids = [self.post(bytes([i]) * 150)[1] for i in range(3)]
        self.assertEqual([i for i, _ in self.get()], ids[:2])
        self.assertEqual([i for i, _ in self.get(after=ids[1])], ids[2:])
        server.MAX_RESPONSE = 10
        self.assertEqual([i for i, _ in self.get()], ids[:1])  # oversized message comes alone

    def test_connection_cap(self):
        self.stop()
        server.MAX_CONNECTIONS = 2
        self.start()
        waiters = [threading.Thread(target=self.get, kwargs={"wait": 2}) for _ in range(2)]
        for w in waiters:
            w.start()
        time.sleep(0.3)
        with self.assertRaises((ConnectionError, http.client.RemoteDisconnected)):
            self.req("GET", "/v1/health")
        for w in waiters:
            w.join()
        self.assertEqual(self.req("GET", "/v1/health")[0], 200)

    # --- expiry

    def test_expiry(self):
        real = time.time
        server.now = lambda: real() - 15 * 86400
        self.post(b"old")
        server.now = lambda: real() - 13 * 86400
        _, young = self.post(b"young")
        server.now = real
        self.assertEqual(self.store.cleanup(), 1)
        self.assertEqual(self.get(), [(young, b"young")])

    # --- logging

    def test_logs_hide_box_token_and_body(self):
        captured, old = io.StringIO(), sys.stderr
        sys.stderr = captured
        try:
            self.post(b"SECRETBODY", slot="snapshot")
            self.get()
            self.req("DELETE", f"/v1/box/{BOX}/mac?upto=1")
            self.req("GET", f"/v1/box/{BOX}/mac", token="nope")
            self.raw(f"GET /v1/box/{BOX}/mac HTTP/9.9 junk\r\n\r\n".encode())
        finally:
            sys.stderr = old
        log = captured.getvalue()
        self.assertIn("POST /v1/box/<box>/mac 200", log)
        self.assertIn("GET /v1/box/<box>/mac 401", log)
        self.assertIn("DELETE /v1/box/<box>/mac 204", log)
        for secret in (BOX, TOKEN, "SECRETBODY", "snapshot"):
            self.assertNotIn(secret, log)


    # --- backups

    def put(self, data, path="Photos/2026/12/a.jpg", device="Nord 4", offset=0, total=None,
            mtime=1_700_000_000_123, prefix="/v1", token=TOKEN):
        q = urlencode({"device": device, "path": path, "offset": offset,
                       "total": len(data) if total is None else total, "mtime": mtime}, quote_via=quote)
        status, out = self.req("PUT", f"{prefix}/backup/file?{q}", data, token=token)
        return status, (json.loads(out) if out.startswith(b"{") else out)

    def bstatus(self, path="Photos/2026/12/a.jpg", device="Nord 4"):
        status, out = self.req("GET", "/v1/backup/status?" + urlencode({"device": device, "path": path}))
        return status, (json.loads(out) if out.startswith(b"{") else out)

    def files(self, top):
        return sorted(os.path.relpath(os.path.join(d, f), top) for d, _, fs in os.walk(top) for f in fs)

    def test_backup_chunks_and_mtime(self):
        data = os.urandom(25)
        self.assertEqual(self.bstatus(), (200, {"state": "none", "size": 0}))
        self.assertEqual(self.put(data[:10], total=25), (200, {"state": "partial", "size": 10}))
        self.assertEqual(self.bstatus(), (200, {"state": "partial", "size": 10}))
        self.assertEqual(self.put(data[10:20], offset=10, total=25), (200, {"state": "partial", "size": 20}))
        self.assertEqual(self.put(data[20:], offset=20, total=25, prefix="/deck/v1"), (200, {"state": "done", "size": 25}))
        final = os.path.join(self.backup, "Nord 4", "Photos", "2026", "12", "a.jpg")
        with open(final, "rb") as f:
            self.assertEqual(f.read(), data)
        self.assertEqual(os.stat(final).st_mtime, 1_700_000_000.123)
        self.assertEqual(self.files(self.backup), ["Nord 4/Photos/2026/12/a.jpg"])  # no .part left
        self.assertEqual(self.bstatus(), (200, {"state": "done", "size": 25}))

    def test_backup_resume_after_wrong_offset(self):
        self.put(b"0123456789", total=20)
        self.assertEqual(self.put(b"xxxxx", offset=5, total=20), (409, {"size": 10}))
        self.assertEqual(self.put(b"xxxxx", offset=15, total=20), (409, {"size": 10}))
        self.assertEqual(self.put(b"abcdefghij", offset=10, total=20), (200, {"state": "done", "size": 20}))
        with open(os.path.join(self.backup, "Nord 4/Photos/2026/12/a.jpg"), "rb") as f:
            self.assertEqual(f.read(), b"0123456789abcdefghij")

    def test_backup_dedupe_and_exists(self):
        self.put(b"original")
        final = os.path.join(self.backup, "Nord 4/Photos/2026/12/a.jpg")
        before = os.stat(final)
        self.assertEqual(self.put(b"OTHER123"), (200, {"state": "done", "size": 8}))  # same size and mtime: kept as is
        self.assertEqual(self.put(b"OTHER123", mtime=5), (409, {"exists": True}))  # same name and size, another file
        self.assertEqual(self.put(b"longer one"), (409, {"exists": True}))
        with open(final, "rb") as f:
            self.assertEqual(f.read(), b"original")
        self.assertEqual(os.stat(final).st_mtime, before.st_mtime)
        self.assertEqual(self.put(b"longer one", path="Photos/2026/12/a (2).jpg")[0], 200)
        self.assertEqual(len(self.files(self.backup)), 2)

    def test_backup_bad_names(self):
        bad = [("..", "a"), (".", "a"), (".hidden", "a"), ("", "a"), ("x" * 41, "a"), ("Nord/4", "a"),
               ("Nord\\4", "a"), ("Nord's", "a"), ("Nord 4", "../x"), ("Nord 4", "a/../../x"), ("Nord 4", ".."),
               ("Nord 4", "/etc/passwd"), ("Nord 4", "a\\b"), ("Nord 4", "..\\x"), ("Nord 4", ".bashrc"),
               ("Nord 4", "a/.git/x"), ("Nord 4", "a//b"), ("Nord 4", "a/"), ("Nord 4", ""), ("Nord 4", "a\0b"),
               ("Nord 4", "/".join("a" * 9)), ("Nord 4", "x" * 201), ("Nord 4", "é" * 126), ("Nord 4", "x.part")]
        for device, path in bad:
            self.assertEqual(self.put(b"x", path=path, device=device)[0], 400, (device, path))
            self.assertEqual(self.bstatus(path=path, device=device)[0], 400, (device, path))
        for q in ("path=a", "device=Mac", "device=Mac&path=..%2Fx", "device=Mac&path=%ff", "device=%2e%2e&path=a"):
            self.assertEqual(self.req("GET", f"/v1/backup/status?{q}")[0], 400, q)
        # missing or non-numeric offset/total/mtime
        self.assertEqual(self.req("PUT", "/v1/backup/file?device=Mac&path=a&offset=0&total=1", b"x")[0], 400)
        self.assertEqual(self.req("PUT", "/v1/backup/file?device=Mac&path=a&offset=x&total=1&mtime=0", b"x")[0], 400)
        self.assertEqual(self.files(self.backup), [])
        self.assertEqual([f for f in self.files(self.tmp.name) if not f.startswith("mailbox.")], [])  # nor anywhere else
        # the edges that are allowed
        self.assertEqual(self.put(b"x", path="/".join("a" * 8), device="x" * 40)[0], 200)
        self.assertEqual(self.put(b"x", path="ü" * 120, device="A-b_c.d 1")[0], 200)
        self.assertEqual(self.put(b"x", path="x" * 200)[0], 200)

    def test_backup_symlinks_refused(self):
        os.symlink(self.outside, os.path.join(self.backup, "Nord 4"))           # device folder
        os.makedirs(os.path.join(self.backup, "Mac"))
        os.symlink(self.outside, os.path.join(self.backup, "Mac", "Shared"))     # folder inside
        os.symlink(os.path.join(self.outside, "f"), os.path.join(self.backup, "Mac", "f"))  # final file
        os.symlink(os.path.join(self.outside, "g"), os.path.join(self.backup, "Mac", "g.part"))  # .part file
        for device, path in (("Nord 4", "a.jpg"), ("Mac", "Shared/a.jpg"), ("Mac", "Shared/x/a.jpg"),
                             ("Mac", "f"), ("Mac", "g")):
            self.assertEqual(self.put(b"data", path=path, device=device)[0], 400, path)
            self.assertEqual(self.bstatus(path=path, device=device)[0], 400, path)
        self.assertEqual(os.listdir(self.outside), [])

    def test_backup_limits(self):
        server.disk_usage = lambda path: types.SimpleNamespace(free=server.MIN_FREE + 5)
        self.assertEqual(self.put(b"123456")[0], 507)
        self.assertEqual(self.files(self.backup), [])
        self.assertEqual(self.put(b"12345")[0], 200)
        self.assertEqual(self.put(b"x", path="big", total=(20 << 30) + 1)[0], 413)
        self.assertEqual(self.put(b"x", path="ok", total=20 << 30)[1], {"state": "partial", "size": 1})
        self.assertEqual(self.put(b"xx", path="b", total=1)[0], 400)            # past total
        self.assertEqual(self.put(b"", path="b", total=1)[0], 400)              # empty chunk
        self.assertEqual(self.put(b"x", path="b", mtime=-1)[0], 400)
        server.MAX_BODY = 10
        self.assertEqual(self.put(b"x" * 11, path="b")[0], 413)
        self.assertEqual(self.raw(b"PUT /v1/backup/file?device=M&path=a&offset=0&total=1&mtime=0 HTTP/1.1\r\n"
                                  b"Authorization: Bearer " + TOKEN.encode() + b"\r\n\r\n"), 411)

    def test_backup_concurrent_put_same_path(self):
        self.put(b"abcd", total=8)
        q = "device=Nord%204&path=Photos%2F2026%2F12%2Fa.jpg&offset=4&total=8&mtime=1700000000123"
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall(f"PUT /v1/backup/file?{q} HTTP/1.1\r\nAuthorization: Bearer {TOKEN}\r\n"
                      "Content-Length: 4\r\n\r\ne".encode())
            time.sleep(0.3)
            self.assertEqual(self.put(b"EFGH", offset=4, total=8), (409, {"size": 4}))
            self.assertEqual(self.put(b"x", path="other.jpg")[0], 200)  # other paths aren't blocked
            s.sendall(b"fgh")
            self.assertIn(b" 200 ", s.recv(1024))
        self.assertEqual(self.bstatus(), (200, {"state": "done", "size": 8}))
        with open(os.path.join(self.backup, "Nord 4/Photos/2026/12/a.jpg"), "rb") as f:
            self.assertEqual(f.read(), b"abcdefgh")
        self.assertEqual(self.server_busy(), set())

    def server_busy(self):
        with self.srv.busy_lock:
            return set(self.srv.busy)

    def test_backup_short_body_keeps_what_arrived(self):
        self.put(b"abcd", total=8)
        q = "device=Nord%204&path=Photos%2F2026%2F12%2Fa.jpg&offset=4&total=8&mtime=1700000000123"
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall(f"PUT /v1/backup/file?{q} HTTP/1.1\r\nAuthorization: Bearer {TOKEN}\r\n"
                      "Content-Length: 4\r\n\r\nef".encode())
            s.shutdown(socket.SHUT_WR)
            self.assertIn(b" 400 ", s.recv(1024))
        self.assertEqual(self.bstatus(), (200, {"state": "partial", "size": 6}))
        self.assertEqual(self.put(b"gh", offset=6, total=8)[1], {"state": "done", "size": 8})

    def test_backup_resume_needs_same_mtime(self):
        self.assertEqual(self.put(b"0123", total=8, mtime=1_000), (200, {"state": "partial", "size": 4}))
        part = os.path.join(self.backup, "Nord 4/Photos/2026/12/a.jpg.part")
        self.assertEqual(os.stat(part).st_mtime, 1.0)  # the .part keeps the client's mtime between chunks
        self.assertEqual(self.put(b"wxyz", offset=4, total=8, mtime=2_000), (409, {"exists": True}))  # another file
        self.assertEqual(self.put(b"wxyz", offset=0, total=4, mtime=2_000), (409, {"exists": True}))
        self.assertEqual(self.put(b"4567", offset=4, total=8, mtime=1_000), (200, {"state": "done", "size": 8}))
        with open(os.path.join(self.backup, "Nord 4/Photos/2026/12/a.jpg"), "rb") as f:
            self.assertEqual(f.read(), b"01234567")

    def test_backup_part_cleanup(self):
        folder = os.path.join(self.backup, "Mac", "Shared")
        os.makedirs(folder)
        week = 7 * 86400
        self.put(b"abc", device="Mac", path="Shared/live.jpg", total=10, mtime=0)  # a 1970 photo, written just now
        for name in ("old.jpg.part", "kept.jpg"):
            open(os.path.join(folder, name), "w").close()
            os.utime(os.path.join(folder, name), (0, 0))
        target = os.path.join(self.outside, "victim.part")
        open(target, "w").close()
        os.symlink(self.outside, os.path.join(self.backup, "Mac", "link"))  # not followed
        self.assertEqual(server.cleanup_parts(), 0)  # an old photo time isn't an old upload: ctime is the last write
        server.now = lambda: time.time() + week - 60
        self.assertEqual(server.cleanup_parts(), 0)
        server.now = lambda: time.time() + week + 60
        self.assertEqual(server.cleanup_parts(), 2)
        self.assertEqual(os.listdir(folder), ["kept.jpg"])
        self.assertTrue(os.path.exists(target))

    def test_backup_auth_methods_and_setup(self):
        self.assertEqual(self.put(b"x", token=None)[0], 401)
        self.assertEqual(self.put(b"x", token="wrong")[0], 401)
        self.assertEqual(self.req("GET", "/v1/backup/status?device=M&path=a", token=None)[0], 401)
        self.assertEqual(self.files(self.backup), [])
        for method, kind in (("POST", "file"), ("GET", "file"), ("DELETE", "file"), ("PUT", "status"), ("POST", "status")):
            self.assertEqual(self.req(method, f"/v1/backup/{kind}?device=M&path=a", b"")[0], 405, (method, kind))
        self.assertEqual(self.req("GET", "/v1/backup/other")[0], 404)
        server.BACKUP_DIR = os.path.join(self.tmp.name, "missing")
        self.assertEqual(self.bstatus()[0], 503)

    def test_backup_logs_hide_names(self):
        captured, old = io.StringIO(), sys.stderr
        sys.stderr = captured
        try:
            self.put(b"SECRETBODY", path="SECRETPATH/x.jpg", device="SECRETDEV")
            self.bstatus(path="SECRETPATH/x.jpg", device="SECRETDEV")
            self.raw(b"PUT /v1/backup/file?device=SECRETDEV&path=SECRETPATH HTTP/9.9 junk\r\n\r\n")
            self.raw(b"PUT /deck/v1/backup/SECRETDEV/SECRETPATH HTTP/9.9 junk\r\n\r\n")
        finally:
            sys.stderr = old
        log = captured.getvalue()
        self.assertIn("PUT /v1/backup/<backup> 200", log)
        self.assertIn("GET /v1/backup/<backup> 200", log)
        for secret in ("SECRET", TOKEN):
            self.assertNotIn(secret, log)

    # --- transfers (Deck Drop relay)

    def xnew(self, size, token=TOKEN):
        status, out = self.req("POST", f"/v1/transfer?size={size}", b"", token=token)
        return status, (json.loads(out).get("id") if status == 200 else None)

    def xput(self, tid, body, offset):
        status, out = self.req("PUT", f"/v1/transfer/{tid}?offset={offset}", body)
        return status, (json.loads(out) if out.startswith(b"{") else None)

    def test_transfer_round_trip_and_delete(self):
        status, tid = self.xnew(10)
        self.assertEqual(status, 200)
        self.assertRegex(tid, r"^[0-9a-f]{32}$")
        self.assertNotEqual(tid, self.xnew(10)[1])  # random, never reused
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}"), (409, b'{"size":0}'))  # not finished yet
        self.assertEqual(self.xput(tid, b"01234", 0), (200, {"size": 5}))
        self.assertEqual(self.xput(tid, b"xx", 0), (409, {"size": 5}))  # wrong offset: resume from here
        self.assertEqual(self.xput(tid, b"56789", 5), (200, {"size": 10}))
        self.assertEqual(self.xput(tid, b"x", 10)[0], 400)  # past the end
        self.assertEqual(self.req("GET", f"/deck/v1/transfer/{tid}"), (200, b"0123456789"))
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}?offset=7"), (200, b"789"))
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}?offset=10"), (200, b""))
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}?offset=11")[0], 400)
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}?offset=x")[0], 400)
        server.MAX_DOWNLOAD = 4
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}?offset=2"), (200, b"2345"))  # capped: ask again
        self.assertEqual(self.req("DELETE", f"/v1/transfer/{tid}")[0], 204)
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}")[0], 404)
        self.assertEqual(self.req("DELETE", f"/v1/transfer/{tid}")[0], 404)
        self.assertFalse(os.path.exists(os.path.join(self.transfers, tid)))

    def test_transfer_auth(self):
        tid = self.xnew(4)[1]
        self.assertEqual(self.xnew(4, token=None)[0], 401)
        self.assertEqual(self.xnew(4, token="wrong")[0], 401)
        for method, body in (("PUT", b"abcd"), ("GET", None), ("DELETE", None)):
            self.assertEqual(self.req(method, f"/v1/transfer/{tid}?offset=0", body, token="wrong")[0], 401, method)
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}")[0], 409)  # nothing was written or deleted

    def test_transfer_limits(self):
        self.assertEqual(self.xnew(0)[0], 400)
        self.assertEqual(self.xnew(-1)[0], 400)
        self.assertEqual(self.req("POST", "/v1/transfer?size=abc", b"")[0], 400)
        self.assertEqual(self.xnew(server.MAX_TRANSFER + 1)[0], 413)
        self.assertEqual(self.xnew(server.MAX_TRANSFER)[0], 200)
        server.MAX_TRANSFERS = 2
        self.assertEqual(self.xnew(5)[0], 200)
        self.assertEqual(self.xnew(5)[0], 507)  # too many waiting
        server.MAX_BODY = 10
        server.MAX_TRANSFERS = 10
        tid = self.xnew(100)[1]
        self.assertEqual(self.xput(tid, b"x" * 11, 0)[0], 413)
        self.assertEqual(self.xput(tid, b"", 0)[0], 400)

    def test_transfer_disk_guard(self):
        server.disk_usage = lambda path: types.SimpleNamespace(free=server.MIN_FREE + 10)
        self.assertEqual(self.xnew(11)[0], 507)
        tid = self.xnew(8)[1]
        self.assertEqual(self.xnew(3)[0], 507)  # the first one's 8 bytes are still owed
        server.disk_usage = lambda path: types.SimpleNamespace(free=server.MIN_FREE + 3)
        self.assertEqual(self.xput(tid, b"abcd", 0)[0], 507)
        self.assertEqual(os.path.getsize(os.path.join(self.transfers, tid)), 0)

    def test_transfer_short_body_is_undone(self):
        tid = self.xnew(8)[1]
        self.xput(tid, b"abcd", 0)
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall(f"PUT /v1/transfer/{tid}?offset=4 HTTP/1.1\r\nAuthorization: Bearer {TOKEN}\r\n"
                      "Content-Length: 4\r\n\r\nef".encode())
            s.shutdown(socket.SHUT_WR)
            self.assertIn(b" 400 ", s.recv(1024))
        self.assertEqual(self.xput(tid, b"zz", 0), (409, {"size": 4}))  # back to the last whole chunk
        self.assertEqual(self.xput(tid, b"efgh", 4), (200, {"size": 8}))

    def test_transfer_path_tricks(self):
        tid = self.xnew(4)[1]
        for path in ("/v1/transfer/../../etc/passwd", "/v1/transfer/" + tid.upper(), "/v1/transfer/" + tid + "/x",
                     "/v1/transfer/" + "0" * 32, "/v1/transfer/" + tid[:-1], "/v1/transfer/%2e%2e%2f" + tid,
                     "/v1/transfer/" + tid + "%00", "/v1/transfers/" + tid):
            self.assertEqual(self.req("GET", path)[0], 404, path)
            self.assertEqual(self.req("PUT", path + "?offset=0", b"abcd")[0], 404, path)
        os.symlink(os.path.join(self.outside, "victim"), os.path.join(self.transfers, "0" * 32))
        self.assertEqual(self.req("PUT", "/v1/transfer/" + "0" * 32 + "?offset=0", b"abcd")[0], 404)  # not one of ours
        self.assertFalse(os.path.exists(os.path.join(self.outside, "victim")))
        self.assertEqual(os.listdir(self.outside), [])
        self.assertEqual(self.req("PUT", f"/v1/transfer?offset=0", b"abcd")[0], 405)
        self.assertEqual(self.req("POST", f"/v1/transfer/{tid}", b"")[0], 405)

    def test_transfer_expiry(self):
        tid = self.xnew(4)[1]
        self.xput(tid, b"abcd", 0)
        stray = os.path.join(self.transfers, "stray")
        open(stray, "w").close()
        self.assertEqual(server.cleanup_transfers(self.store), 0)
        self.assertTrue(os.path.exists(stray))  # an hour's grace
        server.now = lambda: time.time() + 86400 - 60
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}")[0], 200)
        server.now = lambda: time.time() + 86400 + 60
        self.assertEqual(self.req("GET", f"/v1/transfer/{tid}")[0], 404)  # gone at once, before any cleanup
        self.assertEqual(server.cleanup_transfers(self.store), 1)
        self.assertEqual(os.listdir(self.transfers), [])

    def test_transfer_logs_hide_ids(self):
        captured, old = io.StringIO(), sys.stderr
        sys.stderr = captured
        try:
            tid = self.xnew(4)[1]
            self.xput(tid, b"SECRETBODY"[:4], 0)
            self.req("GET", f"/v1/transfer/{tid}")
            self.req("DELETE", f"/v1/transfer/{tid}")
        finally:
            sys.stderr = old
        log = captured.getvalue()
        self.assertIn("PUT /v1/transfer/<id> 200", log)
        for secret in (tid, "SECR", TOKEN):
            self.assertNotIn(secret, log)


if __name__ == "__main__":
    unittest.main()
