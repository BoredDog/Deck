#!/usr/bin/env python3
"""Deck mailbox: holds opaque, already-encrypted blobs for the Mac <-> phone link,
takes plain-file backups into BACKUP_DIR, and relays end-to-end encrypted Deck Drop files through TRANSFER_DIR.

Contract: docs/sync.md, "Mailbox server API", "Backups to the home server" and "Deck Drop". Standard library
only. It never decrypts anything and never logs bodies, tokens, box ids or backup names.

Env: DECK_TOKEN or DECK_TOKEN_FILE (required), DECK_DATA (default /data),
     DECK_BACKUP (default /backup), DECK_TRANSFERS (default $DECK_DATA/transfers), DECK_HOST (default 127.0.0.1), DECK_PORT (default 7420).
"""
import base64
import hmac
import json
import os
import re
import secrets
import shutil
import signal
import socket
import sqlite3
import stat
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qsl, urlsplit

MAX_BODY = 8 << 20         # one POST
MAX_RESPONSE = 12 << 20    # one GET (base64 text); a single bigger message is still sent alone
QUEUE_MSGS = 1000
QUEUE_BYTES = 512 << 20
TOTAL_BYTES = 1 << 30      # all queues together, so the disk can't fill
MAX_BOXES = 16
MAX_WAIT = 50              # seconds a GET may long-poll
EXPIRE_AFTER = 14 * 86400  # seconds a message is kept
CLEANUP_EVERY = 3600
MAX_CONNECTIONS = 64
IO_TIMEOUT = 30            # seconds of silence before a socket read/write gives up
CONNECTION_LIMIT = 600     # hard cap on one connection's life, so a trickling client can't pin a thread

BACKUP_DIR = os.environ.get("DECK_BACKUP", "/backup")
MAX_BACKUP = 20 << 30      # one backed-up file
MIN_FREE = 10 << 30        # an upload may not leave less free space than this
PIECE = 1 << 20            # upload bodies are read and written in pieces this big
MAX_SEGMENTS = 8
MAX_MTIME = 1 << 42        # ms, about the year 2109; keeps os.utime in range
PART_EXPIRE = 7 * 86400    # seconds a .part file is kept after its last write

TRANSFER_DIR = os.environ.get("DECK_TRANSFERS") or os.path.join(os.environ.get("DECK_DATA", "/data"), "transfers")
MAX_TRANSFER = 16 << 30    # one relayed file, as sealed by the sender
MAX_TRANSFERS = 64         # waiting at once, so tiny ones can't pile up
TRANSFER_EXPIRE = 86400    # seconds from creation; the receiver normally deletes it as soon as it has it
MAX_DOWNLOAD = 64 << 20    # one GET's bytes, so a download fits CONNECTION_LIMIT on a slow link; the client asks again

now = time.time                 # tests replace this to move the clock
disk_usage = shutil.disk_usage  # tests replace this to fake a full disk

ROUTE = re.compile(r"/v1/(?:(health)|box/([0-9a-f]{32})/(mac|phone)|backup/(status|file)|(transfer)(?:/([0-9a-f]{32}))?)")
SLOT = re.compile(r"[a-z]{1,16}")
LENGTH = re.compile(r"[0-9]{1,12}")
BOX_ID = re.compile(r"[0-9a-fA-F]{32}")
DEVICE = re.compile(r"[A-Za-z0-9_ .-]{1,40}")
BACKUP_PATH = re.compile(r"/backup/.*", re.S)
TRANSFER_ID = re.compile(r"/transfer/[0-9a-fA-F]{32}")
QUERY = re.compile(r"\?.*", re.S)


def hide(text):
    """Box ids, transfer ids, backup names and query strings never reach the log."""
    text = TRANSFER_ID.sub("/transfer/<id>", text)
    return QUERY.sub("?<query>", BACKUP_PATH.sub("/backup/<backup>", BOX_ID.sub("<box>", text)))


def backup_target(device, path):
    """The final file's path under BACKUP_DIR, or None if a name breaks the rules or a symlink is in the way."""
    parts = path.split("/")
    if not DEVICE.fullmatch(device) or device.startswith(".") or len(parts) > MAX_SEGMENTS:
        return None
    for p in parts:
        if (not 1 <= len(p) <= 200 or p.startswith(".") or "\\" in p or "\0" in p or
                len((p + ".part").encode()) > 255):  # the filesystem's name limit, in bytes
            return None
    if parts[-1].endswith(".part"):  # the cleanup deletes old *.part files, so such a backup would be lost
        return None
    root = os.path.realpath(BACKUP_DIR)
    final = os.path.join(root, device, *parts)
    cur = root
    for name in (device, *parts):
        cur = os.path.join(cur, name)
        if os.path.islink(cur):
            return None
    if os.path.islink(final + ".part") or not os.path.realpath(final).startswith(root + os.sep):
        return None
    return final


def transfer_path(tid):
    """Only ids the server made (32 lowercase hex, checked by ROUTE and the table) ever become a path."""
    return os.path.join(TRANSFER_DIR, tid)


def cleanup_transfers(store):
    """Deletes transfers older than TRANSFER_EXPIRE, and files no transfer owns. Returns how many transfers went."""
    gone = store.xfer_expired()
    for tid in gone:
        try:
            os.unlink(transfer_path(tid))
        except FileNotFoundError:
            pass
    live = {tid for tid, _ in store.xfer_all()}
    try:
        names = os.listdir(TRANSFER_DIR)
    except FileNotFoundError:
        names = []
    for name in names:
        p = os.path.join(TRANSFER_DIR, name)
        try:
            # an hour's grace: a transfer being created right now has its row but maybe not yet in `live`
            if name not in live and os.lstat(p).st_mtime < now() - 3600:
                os.unlink(p)
        except OSError:
            pass
    return len(gone)


def file_size(path):
    try:
        return os.lstat(path).st_size
    except FileNotFoundError:
        return 0


def same_mtime(st, mtime):
    """Whole seconds, so a filesystem that keeps only seconds still matches (and doesn't make endless " (2)" copies)."""
    return st.st_mtime_ns // 10**9 == mtime // 1000


def fsync_dir(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def cleanup_parts():
    """Delete .part files under BACKUP_DIR not written to for PART_EXPIRE. Returns how many.
    A .part's mtime is the client's file time, so the last write is read from ctime (every write and utime moves it)."""
    cutoff, gone = now() - PART_EXPIRE, 0
    for folder, _, names in os.walk(BACKUP_DIR):  # doesn't follow symlinked folders
        for name in names:
            if name.endswith(".part"):
                p = os.path.join(folder, name)
                try:
                    st = os.lstat(p)
                    if stat.S_ISREG(st.st_mode) and st.st_ctime < cutoff:
                        os.unlink(p)
                        gone += 1
                except OSError:
                    pass
    return gone


class Store:
    """SQLite behind one lock, plus a Condition per queue that long-polls wait on."""

    def __init__(self, path):
        self.db = sqlite3.connect(path, isolation_level=None, check_same_thread=False)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=NORMAL")
        # AUTOINCREMENT: ids never get reused after deletes, so "after=<n>" can't skip a new message.
        self.db.execute("""CREATE TABLE IF NOT EXISTS msg (
            id INTEGER PRIMARY KEY AUTOINCREMENT, box TEXT NOT NULL, q TEXT NOT NULL,
            slot TEXT, at REAL NOT NULL, body BLOB NOT NULL)""")
        self.db.execute("CREATE INDEX IF NOT EXISTS msg_queue ON msg(box, q, id)")
        self.db.execute("CREATE INDEX IF NOT EXISTS msg_at ON msg(at)")
        self.db.execute("CREATE TABLE IF NOT EXISTS xfer (id TEXT PRIMARY KEY, size INTEGER NOT NULL, at REAL NOT NULL)")
        self.lock = threading.Lock()
        self.waiters = {}  # (box, q) -> [Condition, number of waiting requests]
        self.waiters_lock = threading.Lock()

    def post(self, box, q, slot, body):
        """Store a message and return its id, or None if a limit would be passed (nothing changes then)."""
        with self.lock:
            db = self.db
            db.execute("BEGIN IMMEDIATE")
            try:
                if slot:
                    db.execute("DELETE FROM msg WHERE box=? AND q=? AND slot=?", (box, q, slot))
                count, size = db.execute(
                    "SELECT COUNT(*), COALESCE(SUM(length(body)), 0) FROM msg WHERE box=? AND q=?",
                    (box, q)).fetchone()
                total = db.execute("SELECT COALESCE(SUM(length(body)), 0) FROM msg").fetchone()[0]
                new_box = not db.execute("SELECT 1 FROM msg WHERE box=? LIMIT 1", (box,)).fetchone()
                if (count + 1 > QUEUE_MSGS or size + len(body) > QUEUE_BYTES or
                        total + len(body) > TOTAL_BYTES or new_box and
                        db.execute("SELECT COUNT(DISTINCT box) FROM msg").fetchone()[0] >= MAX_BOXES):
                    db.execute("ROLLBACK")
                    return None
                msg_id = db.execute("INSERT INTO msg (box, q, slot, at, body) VALUES (?, ?, ?, ?, ?)",
                                    (box, q, slot, now(), body)).lastrowid
                db.execute("COMMIT")
            except BaseException:
                if db.in_transaction:
                    db.execute("ROLLBACK")
                raise
        with self.waiters_lock:
            entry = self.waiters.get((box, q))
        if entry:
            with entry[0]:
                entry[0].notify_all()
        return msg_id

    def fetch(self, box, q, after):
        out, total = [], 0
        with self.lock:
            cur = self.db.execute("SELECT id, body FROM msg WHERE box=? AND q=? AND id>? ORDER BY id",
                                  (box, q, after))
            for msg_id, body in cur:
                b64 = base64.b64encode(body).decode("ascii")
                if out and total + len(b64) + 32 > MAX_RESPONSE:
                    break
                out.append({"id": msg_id, "body": b64})
                total += len(b64) + 32  # + room for the JSON around it
            cur.close()
        return out

    def wait_fetch(self, box, q, after, wait):
        """fetch(), but if nothing is there, wait up to `wait` seconds for a POST to this queue."""
        key = (box, q)
        with self.waiters_lock:
            entry = self.waiters.setdefault(key, [threading.Condition(), 0])
            entry[1] += 1
        try:
            deadline = time.monotonic() + wait
            with entry[0]:  # held while fetching, so a POST's notify can't slip in between fetch and wait
                while True:
                    msgs = self.fetch(box, q, after)
                    left = deadline - time.monotonic()
                    if msgs or left <= 0:
                        return msgs
                    entry[0].wait(left)
        finally:
            with self.waiters_lock:
                entry[1] -= 1
                if entry[1] == 0:
                    del self.waiters[key]

    def delete(self, box, q, upto):
        with self.lock:
            self.db.execute("DELETE FROM msg WHERE box=? AND q=? AND id<=?", (box, q, upto))

    def cleanup(self):
        with self.lock:
            return self.db.execute("DELETE FROM msg WHERE at < ?", (now() - EXPIRE_AFTER,)).rowcount

    # --- transfers: only their size and age live here; the bytes are files in TRANSFER_DIR

    def xfer_new(self, size):
        """A new random transfer id, or None when MAX_TRANSFERS are already waiting."""
        with self.lock:
            if self.db.execute("SELECT COUNT(*) FROM xfer").fetchone()[0] >= MAX_TRANSFERS:
                return None
            tid = secrets.token_hex(16)
            self.db.execute("INSERT INTO xfer (id, size, at) VALUES (?, ?, ?)", (tid, size, now()))
            return tid

    def xfer_size(self, tid):
        """The transfer's full size, or None if there is no such transfer (or it has expired)."""
        with self.lock:
            row = self.db.execute("SELECT size FROM xfer WHERE id=? AND at >= ?", (tid, now() - TRANSFER_EXPIRE)).fetchone()
        return row[0] if row else None

    def xfer_drop(self, tid):
        with self.lock:
            self.db.execute("DELETE FROM xfer WHERE id=?", (tid,))

    def xfer_all(self):
        with self.lock:
            return self.db.execute("SELECT id, size FROM xfer").fetchall()

    def xfer_expired(self):
        with self.lock:
            cut = now() - TRANSFER_EXPIRE
            ids = [r[0] for r in self.db.execute("SELECT id FROM xfer WHERE at < ?", (cut,))]
            self.db.execute("DELETE FROM xfer WHERE at < ?", (cut,))
        return ids


class Handler(BaseHTTPRequestHandler):
    server_version = "deck-mailbox"
    sys_version = ""
    protocol_version = "HTTP/1.0"  # one request per connection: no idle keep-alive threads
    timeout = IO_TIMEOUT

    def setup(self):
        super().setup()
        self._reaper = threading.Timer(CONNECTION_LIMIT, self._cut)
        self._reaper.daemon = True
        self._reaper.start()

    def _cut(self):
        try:
            self.connection.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    def finish(self):
        self._reaper.cancel()
        super().finish()

    # Any method without a do_X below (PUT, PATCH, HEAD, OPTIONS, ...) gets 405.
    def __getattr__(self, name):
        if name.startswith("do_"):
            return lambda: self._reply(405, b"method not allowed\n")
        raise AttributeError(name)

    def do_GET(self):
        self._handle()

    def do_POST(self):
        self._handle()

    def do_DELETE(self):
        self._handle()

    def do_PUT(self):
        self._handle()

    def _handle(self):
        url = urlsplit(self.path)
        path = url.path[len("/deck"):] if url.path.startswith("/deck/") else url.path
        auth = self.headers.get("Authorization", "").encode("utf-8", "surrogateescape")
        if not hmac.compare_digest(auth, self.server.expected_auth):
            return self._reply(401, b"unauthorized\n")
        m = ROUTE.fullmatch(path)
        if not m:
            return self._reply(404, b"not found\n")
        if m[1]:  # health
            return self._reply(200, b"ok\n") if self.command == "GET" else self._reply(405, b"method not allowed\n")
        if m[4]:
            return self._backup(m[4], url.query)
        if m[5]:
            return self._transfer(m[6], url.query)
        if self.command == "PUT":
            return self._reply(405, b"method not allowed\n")
        try:
            query = {k: int(v) for k, v in parse_qsl(url.query)}
        except ValueError:
            return self._reply(400, b"bad query\n")
        getattr(self, "_" + self.command.lower())(m[2], m[3], query)

    def _body_length(self):
        """The request's Content-Length, or None after replying 411/400/413."""
        self.close_connection = True
        length = self.headers.get("Content-Length")
        if length is None or self.headers.get("Transfer-Encoding"):
            return self._reply(411, b"content-length required\n")
        if not LENGTH.fullmatch(length):
            return self._reply(400, b"bad content-length\n")
        n = int(length)
        if n > MAX_BODY:
            return self._reply(413, b"too large\n")
        return n

    def _post(self, box, q, query):
        n = self._body_length()
        if n is None:
            return
        slot = self.headers.get("X-Deck-Slot")
        if slot is not None and not SLOT.fullmatch(slot):
            return self._reply(400, b"bad slot\n")
        try:
            body = self.rfile.read(n)
        except OSError:
            return
        if len(body) != n:
            return self._reply(400, b"short body\n")
        msg_id = self.server.store.post(box, q, slot, body)
        if msg_id is None:
            return self._reply(507, b"mailbox full\n")
        self._json({"id": msg_id})

    def _get(self, box, q, query):
        wait = min(max(query.get("wait", 0), 0), MAX_WAIT)
        self._json({"messages": self.server.store.wait_fetch(box, q, query.get("after", 0), wait)})

    def _delete(self, box, q, query):
        if "upto" not in query:
            return self._reply(400, b"upto required\n")
        self.server.store.delete(box, q, query["upto"])
        self._reply(204, b"")

    # --- backups: plain files under BACKUP_DIR, never under the SQLite lock

    def _backup(self, kind, raw_query):
        if (kind, self.command) not in (("status", "GET"), ("file", "PUT")):
            return self._reply(405, b"method not allowed\n")
        if not os.path.isdir(BACKUP_DIR):
            return self._reply(503, b"backups not set up\n")
        try:
            query = dict(parse_qsl(raw_query, keep_blank_values=True, errors="strict"))
        except ValueError:  # includes bad UTF-8
            return self._reply(400, b"bad query\n")
        final = backup_target(query.get("device", ""), query.get("path", ""))
        if final is None:
            return self._reply(400, b"bad name\n")
        try:
            if kind == "status":
                return self._backup_status(final)
            self._backup_file(final, query)
        except OSError as e:  # only the class and errno: the message would carry the file name
            sys.stderr.write(f"note: backup storage error: {type(e).__name__} {e.errno}\n")
            self._reply(500, b"storage error\n")

    def _backup_status(self, final):
        if os.path.lexists(final):
            return self._json({"state": "done", "size": file_size(final)})
        if os.path.lexists(final + ".part"):
            return self._json({"state": "partial", "size": file_size(final + ".part")})
        self._json({"state": "none", "size": 0})

    def _backup_file(self, final, query):
        n = self._body_length()
        if n is None:
            return
        try:
            offset, total, mtime = (int(query[k]) for k in ("offset", "total", "mtime"))
        except (KeyError, ValueError):
            return self._reply(400, b"bad query\n")
        if total > MAX_BACKUP:
            return self._reply(413, b"too large\n")
        if n < 1 or offset < 0 or offset + n > total or not 0 <= mtime < MAX_MTIME:
            return self._reply(400, b"bad range\n")
        server = self.server
        with server.busy_lock:
            busy = final in server.busy
            server.busy.add(final)
        if busy:  # another upload to this path is running
            return self._refuse(n, 409, {"size": file_size(final + ".part")})
        try:
            self._backup_write(final, n, offset, total, mtime)
        finally:
            with server.busy_lock:
                server.busy.discard(final)

    def _backup_write(self, final, n, offset, total, mtime):
        try:
            st = os.lstat(final)
        except FileNotFoundError:
            st = None
        if st:
            if stat.S_ISREG(st.st_mode) and st.st_size == total and same_mtime(st, mtime):
                return self._refuse(n, 200, {"state": "done", "size": total})  # same file: dedupe
            return self._refuse(n, 409, {"exists": True})
        part = final + ".part"
        try:
            pst = os.lstat(part)
        except FileNotFoundError:
            pst = None
        if pst and not same_mtime(pst, mtime):  # another file is half-uploaded under this name
            return self._refuse(n, 409, {"exists": True})
        size = pst.st_size if pst else 0
        if offset != size:
            return self._refuse(n, 409, {"size": size})
        if disk_usage(BACKUP_DIR).free - n < MIN_FREE:
            return self._refuse(n, 507, {"error": "disk full"})
        os.makedirs(os.path.dirname(final), mode=0o755, exist_ok=True)
        ns = mtime * 1_000_000
        fd = os.open(part, os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW, 0o644)
        try:
            with open(fd, "ab") as f:
                left = n
                while left:
                    try:
                        piece = self.rfile.read(min(left, PIECE))
                    except OSError:
                        piece = b""
                    if not piece:
                        break
                    f.write(piece)
                    f.flush()  # so status and a refused second upload see the real size
                    left -= len(piece)
                size += n - left
                if size == total:
                    os.fsync(f.fileno())
        finally:
            os.utime(part, ns=(ns, ns))  # the .part carries the client's mtime, so a resume can tell it's the same file
        if left:  # client went away: what arrived is kept, and it resumes from there
            return self._reply(400, b"short body\n")
        if size < total:
            return self._json({"state": "partial", "size": size})
        os.replace(part, final)  # final didn't exist, and the busy set keeps other uploads to it out
        os.utime(final, ns=(ns, ns))
        fsync_dir(os.path.dirname(final))  # so the rename survives a power cut
        self._json({"state": "done", "size": size})

    # --- transfers (Deck Drop relay): sealed by the sender, so only ciphertext is ever here

    def _transfer(self, tid, raw_query):
        try:
            query = {k: int(v) for k, v in parse_qsl(raw_query)}
        except ValueError:
            return self._reply(400, b"bad query\n")
        if tid is None:
            return self._transfer_new(query) if self.command == "POST" else self._reply(405, b"method not allowed\n")
        size = self.server.store.xfer_size(tid)
        if size is None:
            return self._reply(404, b"not found\n")
        path = transfer_path(tid)
        try:
            if self.command == "PUT":
                return self._transfer_put(path, size, query)
            if self.command == "GET":
                return self._transfer_get(path, size, query)
            if self.command == "DELETE":
                self.server.store.xfer_drop(tid)
                try:
                    os.unlink(path)
                except FileNotFoundError:
                    pass
                return self._reply(204, b"")
            return self._reply(405, b"method not allowed\n")
        except OSError as e:  # only the class and errno, never the id
            sys.stderr.write(f"note: transfer storage error: {type(e).__name__} {e.errno}\n")
            self._reply(500, b"storage error\n")

    def _transfer_new(self, query):
        size = query.get("size", 0)
        if size > MAX_TRANSFER:
            return self._reply(413, b"too large\n")
        if size < 1:
            return self._reply(400, b"bad size\n")
        tid = None
        try:
            os.makedirs(TRANSFER_DIR, mode=0o700, exist_ok=True)
            # Room for every waiting transfer to finish, plus this one, still leaving MIN_FREE.
            owed = sum(max(0, n - file_size(transfer_path(t))) for t, n in self.server.store.xfer_all())
            if disk_usage(TRANSFER_DIR).free - owed - size < MIN_FREE:
                return self._json({"error": "disk full"}, 507)
            tid = self.server.store.xfer_new(size)
            if tid is None:
                return self._json({"error": "too many transfers"}, 507)
            os.close(os.open(transfer_path(tid), os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600))
        except OSError:
            # No row without its file: a half-made transfer would hold its space until expiry.
            if tid is not None:
                self.server.store.xfer_drop(tid)
            return self._json({"error": "storage unavailable"}, 503)
        self._json({"id": tid})

    def _transfer_put(self, path, size, query):
        n = self._body_length()
        if n is None:
            return
        offset = query.get("offset", -1)
        server = self.server
        with server.busy_lock:
            busy = path in server.busy
            server.busy.add(path)
        if busy:
            return self._refuse(n, 409, {"size": file_size(path)})
        try:
            have = file_size(path)
            if offset != have:
                return self._refuse(n, 409, {"size": have})
            if n < 1 or have + n > size:
                return self._refuse(n, 400, {"error": "bad range"})
            if disk_usage(TRANSFER_DIR).free - n < MIN_FREE:
                return self._refuse(n, 507, {"error": "disk full"})
            fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW)
            with open(fd, "ab") as f:
                left = n
                while left:
                    try:
                        piece = self.rfile.read(min(left, PIECE))
                    except OSError:
                        piece = b""
                    if not piece:
                        break
                    f.write(piece)
                    left -= len(piece)
                if left:  # a cut-off body is undone, so what's stored always ends on a whole chunk the client sent
                    f.flush()
                    f.truncate(have)
                    return self._reply(400, b"short body\n")
                if have + n == size:
                    os.fsync(f.fileno())
            self._json({"size": have + n})
        finally:
            with server.busy_lock:
                server.busy.discard(path)

    def _transfer_get(self, path, size, query):
        have = file_size(path)
        if have < size:
            return self._json({"size": have}, 409)
        offset = query.get("offset", 0)
        if not 0 <= offset <= size:
            return self._reply(400, b"bad range\n")
        n = min(size - offset, MAX_DOWNLOAD)
        with open(path, "rb") as f:
            f.seek(offset)
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(n))
            self.end_headers()
            left = n
            while left:
                piece = f.read(min(left, PIECE))
                if not piece:
                    break
                self.wfile.write(piece)
                left -= len(piece)

    def _refuse(self, n, code, obj):
        """Reply without storing. The body is read first, so a client still sending gets the reply, not a reset."""
        left = n
        try:
            while left and (piece := self.rfile.read(min(left, PIECE))):
                left -= len(piece)
        except OSError:
            return
        self._json(obj, code)

    def _json(self, obj, code=200):
        self._reply(code, json.dumps(obj, separators=(",", ":")).encode(), "application/json")

    def _reply(self, code, body, ctype="text/plain; charset=utf-8"):
        self.send_response(code)
        if code != 204:
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if code != 204:
            self.wfile.write(body)

    # One line per request: method, redacted path, status. No query, body, token, box id or backup name.
    def log_request(self, code="-", size="-"):
        path = hide(urlsplit(getattr(self, "path", "")).path) or "-"
        sys.stderr.write(f"{getattr(self, 'command', None) or '-'} {path} {int(code)}\n")

    def log_message(self, format, *args):
        sys.stderr.write("note: " + hide(format % args) + "\n")


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128

    def __init__(self, address, store, token):
        self.store = store
        self.expected_auth = ("Bearer " + token).encode()
        self.slots = threading.BoundedSemaphore(MAX_CONNECTIONS)
        self.busy = set()  # backup paths with an upload running
        self.busy_lock = threading.Lock()
        super().__init__(address, Handler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)  # over the connection cap: drop it
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()

    def handle_error(self, request, client_address):
        sys.stderr.write(f"note: connection error: {sys.exc_info()[0].__name__}\n")


def load_token():
    token = os.environ.get("DECK_TOKEN", "")
    if not token and os.environ.get("DECK_TOKEN_FILE"):
        with open(os.environ["DECK_TOKEN_FILE"]) as f:
            token = f.read()
    token = token.strip()
    if len(token) < 16 or not token.isascii():
        sys.exit("deck-mailbox: set DECK_TOKEN or DECK_TOKEN_FILE to a token of at least 16 ASCII characters")
    return token


def cleanup_loop(store):
    while True:
        time.sleep(CLEANUP_EVERY)
        cleanup_parts()
        try:
            store.cleanup()
            cleanup_transfers(store)
        except sqlite3.Error as e:
            sys.stderr.write(f"note: cleanup failed: {e}\n")


def main():
    token = load_token()
    store = Store(os.path.join(os.environ.get("DECK_DATA", "/data"), "mailbox.sqlite3"))
    store.cleanup()
    cleanup_parts()
    cleanup_transfers(store)
    threading.Thread(target=cleanup_loop, args=(store,), daemon=True).start()
    host, port = os.environ.get("DECK_HOST", "127.0.0.1"), int(os.environ.get("DECK_PORT", "7420"))
    server = Server((host, port), store, token)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))  # PID 1 in Docker ignores SIGTERM otherwise
    sys.stderr.write(f"deck-mailbox listening on {host}:{port}\n")
    server.serve_forever()


if __name__ == "__main__":
    main()
