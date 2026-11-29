#!/usr/bin/env python3
"""Eye Lab link: run the tests on a tablet from a computer over USB.

The tablet shows only the test; the computer gets the instructor console (test choice, settings, answers, a live
picture of the tablet and the results). Plain Python 3, nothing to install except Android's `adb` for the USB link.

    python3 eyelab_link.py            start, open the console in the browser
    python3 eyelab_link.py --update   fetch the newest test suite from the web first
    python3 eyelab_link.py --lan      also listen on the network (USB tethering or Wi-Fi instead of adb)

How it connects: `adb reverse tcp:8765 tcp:8765` makes this computer's port 8765 appear on the tablet as its own
localhost:8765, through the USB cable. The tablet opens http://localhost:8765/ (or the Eye Lab app with the link on);
the console is http://localhost:8765/control on this computer. Nothing leaves the two devices.
"""
import argparse, base64, datetime, hashlib, http.server, json, os, shutil, socketserver, struct, subprocess, sys, threading, time, urllib.request, webbrowser

PORT = 8765
HERE = os.path.dirname(os.path.abspath(__file__))
WEB_COPY = "https://csbrown4.github.io/eye-lab/index.html"
APP_ID = "au.charlie.eyelab"
APP_MIN = 73          # first app build that can load the tests from the link
GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
ALLOWED_ORIGINS = {"http://localhost:%d", "http://127.0.0.1:%d", "https://appassets.androidplatform.net"}
SESS_DIR = os.path.join(HERE, "sessions")


def say(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


# ------------------------------------------------------------------ files
def find_index(update=False):
    for p in (os.path.join(HERE, "index.html"), os.path.join(HERE, "..", "index.html")):
        if os.path.isfile(p) and not update:
            return os.path.abspath(p)
    dest = os.path.join(HERE, "index.html")
    try:
        say("Downloading the test suite from", WEB_COPY)
        with urllib.request.urlopen(WEB_COPY, timeout=20) as r:
            data = r.read()
        if b"<html" not in data[:2000].lower():
            raise ValueError("not an HTML page")
        with open(dest, "wb") as f:
            f.write(data)
        return dest
    except Exception as e:
        if os.path.isfile(dest):
            say("Download failed (%s); using the copy already here." % e)
            return dest
        for p in (os.path.join(HERE, "..", "index.html"),):
            if os.path.isfile(p):
                return os.path.abspath(p)
        say("No index.html here and the download failed:", e)
        sys.exit(1)


# ------------------------------------------------------------------ websocket
def ws_accept(key):
    return base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()


def unmask(data, mask):
    n = len(data)
    if not n:
        return data
    m = (mask * (n // 4 + 1))[:n]
    return (int.from_bytes(data, "big") ^ int.from_bytes(m, "big")).to_bytes(n, "big")


def read_exact(f, n):
    b = b""
    while len(b) < n:
        c = f.read(n - len(b))
        if not c:
            return None
        b += c
    return b


class Client:
    def __init__(self, handler, role):
        self.h, self.role, self.lock, self.alive = handler, role, threading.Lock(), True

    def send(self, text):
        if not self.alive:
            return
        b = text.encode("utf-8")
        n = len(b)
        hdr = bytearray([0x81])
        if n < 126:
            hdr.append(n)
        elif n < 65536:
            hdr += bytes([126]) + struct.pack(">H", n)
        else:
            hdr += bytes([127]) + struct.pack(">Q", n)
        try:
            with self.lock:
                self.h.wfile.write(bytes(hdr) + b)
                self.h.wfile.flush()
        except Exception:
            self.alive = False

    def send_obj(self, o):
        self.send(json.dumps(o, separators=(",", ":")))

    def recv(self):
        """next text message, or None when the connection closes"""
        buf, f = b"", self.h.rfile
        while True:
            h = read_exact(f, 2)
            if not h:
                return None
            fin, op, masked, ln = h[0] & 0x80, h[0] & 0x0F, h[1] & 0x80, h[1] & 0x7F
            if ln == 126:
                ln = struct.unpack(">H", read_exact(f, 2))[0]
            elif ln == 127:
                ln = struct.unpack(">Q", read_exact(f, 8))[0]
            if ln > 16_000_000:
                return None
            mask = read_exact(f, 4) if masked else None
            data = read_exact(f, ln) if ln else b""
            if data is None:
                return None
            if mask:
                data = unmask(data, mask)
            if op == 8:          # close
                try:
                    with self.lock:
                        self.h.wfile.write(b"\x88\x00")
                        self.h.wfile.flush()
                except Exception:
                    pass
                return None
            if op == 9:          # ping
                with self.lock:
                    self.h.wfile.write(bytes([0x8A, len(data)]) + data[:125])
                    self.h.wfile.flush()
                continue
            if op == 10:
                continue
            buf += data
            if fin:
                return buf.decode("utf-8", "replace")


# ------------------------------------------------------------------ the relay
class Hub:
    def __init__(self):
        self.lock = threading.Lock()
        self.tablets, self.controls = set(), set()
        self.hello, self.state, self.snap, self.plate = None, {}, None, None
        self.adb = {"ok": False, "msg": "starting"}
        os.makedirs(SESS_DIR, exist_ok=True)

    def controls_send(self, o_or_text):
        t = o_or_text if isinstance(o_or_text, str) else json.dumps(o_or_text, separators=(",", ":"))
        for c in list(self.controls):
            c.send(t)

    def link_msg(self):
        return {"t": "link", "tablet": len(self.tablets) > 0, "adb": self.adb, "port": PORT}

    def add(self, c):
        with self.lock:
            (self.tablets if c.role == "tablet" else self.controls).add(c)
        if c.role == "control":
            c.send_obj(self.link_msg())
            if self.hello:
                c.send_obj(self.hello)
            if self.state:
                c.send_obj({"t": "state", "s": self.state, "full": True})
            if self.snap:
                c.send(self.snap)
            if self.plate:
                c.send(self.plate)
            for t in list(self.tablets):     # ask the tablet for a fresh picture
                t.send_obj({"t": "hello"})
        else:
            say("Tablet connected.")
            self.controls_send(self.link_msg())

    def remove(self, c):
        with self.lock:
            self.tablets.discard(c)
            self.controls.discard(c)
        if c.role == "tablet":
            say("Tablet disconnected.")
            self.controls_send(self.link_msg())

    def from_tablet(self, text):
        try:
            o = json.loads(text)
        except Exception:
            return
        t = o.get("t")
        if t == "hello":
            self.hello = o
        elif t == "state":
            if o.get("full"):
                self.state = {}
            self.state.update(o.get("s") or {})
        elif t == "snap":
            self.snap = text
        elif t == "plate":
            self.plate = text
        elif t in ("result", "logged"):
            self.record(o)
        self.controls_send(text)

    def from_control(self, c, text):
        try:
            o = json.loads(text)
        except Exception:
            return
        if o.get("t") == "srv":
            a = o.get("a")
            if a == "open":
                threading.Thread(target=open_on_tablet, args=(o.get("how", "auto"),), daemon=True).start()
            elif a == "adb":
                c.send_obj(self.link_msg())
            return
        for t in list(self.tablets):
            t.send(text)

    def record(self, o):
        """append each result to today's session files (JSON lines + a CSV that opens in Excel)"""
        day = datetime.date.today().isoformat()
        try:
            with open(os.path.join(SESS_DIR, day + ".jsonl"), "a", encoding="utf-8") as f:
                f.write(json.dumps(o, ensure_ascii=False) + "\n")
            csvp = os.path.join(SESS_DIR, day + ".csv")
            new = not os.path.exists(csvp)
            if o.get("t") == "logged":
                e = o.get("e") or {}
                row = [datetime.datetime.fromtimestamp((e.get("t") or 0) / 1000).strftime("%H:%M:%S"), o.get("code", ""), e.get("name", ""), e.get("eye", ""), e.get("dist", ""), e.get("res", ""), e.get("note", "")]
            else:
                row = [datetime.datetime.fromtimestamp((o.get("when") or 0) / 1000).strftime("%H:%M:%S"), o.get("code", ""), o.get("name", ""), o.get("eye", ""), o.get("dist", ""), o.get("text", ""), "auto"]
            q = lambda v: '"' + str(v).replace('"', '""') + '"'
            with open(csvp, "a", encoding="utf-8-sig" if new else "utf-8") as f:
                if new:
                    f.write("time,participant,test,eye,distance_cm,result,note\n")
                f.write(",".join(q(v) for v in row) + "\n")
            say("Saved:", row[2], row[3], "-", (row[5] or "")[:90])
        except Exception as e:
            say("Could not save the result:", e)


HUB = Hub()
INDEX = None


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "EyeLabLink/1"

    def log_message(self, *a):
        pass

    def origin_ok(self):
        o = self.headers.get("Origin")
        if not o:
            return True
        allowed = {x % PORT if "%d" in x else x for x in ALLOWED_ORIGINS}
        if ARGS.lan:
            return True
        return o in allowed

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/ws" and self.headers.get("Upgrade", "").lower() == "websocket":
            return self.websocket()
        files = {"/": INDEX, "/index.html": INDEX, "/control": os.path.join(HERE, "control.html"), "/control.html": os.path.join(HERE, "control.html")}
        root = os.path.dirname(INDEX)
        if path in files:
            fp = files[path]
        elif path in ("/manifest.webmanifest",) or path.startswith("/icons/"):
            fp = os.path.normpath(os.path.join(root, path.lstrip("/")))
            if not fp.startswith(os.path.normpath(root)):
                return self.send_error(404)
        else:
            return self.send_error(404)
        if not fp or not os.path.isfile(fp):
            return self.send_error(404)
        ctype = {"html": "text/html; charset=utf-8", "png": "image/png", "webmanifest": "application/manifest+json"}.get(fp.rsplit(".", 1)[-1], "application/octet-stream")
        with open(fp, "rb") as f:
            data = f.read()
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def websocket(self):
        if not self.origin_ok():
            say("Refused a connection from", self.headers.get("Origin"))
            return self.send_error(403)
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            return self.send_error(400)
        q = self.path.split("?", 1)[1] if "?" in self.path else ""
        role = "tablet" if "role=tablet" in q else "control"
        self.wfile.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n" % ws_accept(key)).encode())
        self.wfile.flush()
        self.close_connection = True
        c = Client(self, role)
        HUB.add(c)
        try:
            while c.alive:
                m = c.recv()
                if m is None:
                    break
                if role == "tablet":
                    HUB.from_tablet(m)
                else:
                    HUB.from_control(c, m)
        except Exception:
            pass
        finally:
            c.alive = False
            HUB.remove(c)


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


# ------------------------------------------------------------------ adb (USB)
def find_adb():
    exe = "adb.exe" if os.name == "nt" else "adb"
    cands = [shutil.which("adb"), os.path.join(HERE, "platform-tools", exe), os.path.join(HERE, exe),
             os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"), "/opt/homebrew/bin/adb", "/usr/local/bin/adb",
             os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "platform-tools", "adb.exe")]
    for c in cands:
        if c and os.path.isfile(c):
            return c
    return None


ADB = None


def adb(*args, timeout=8):
    flags = 0x08000000 if os.name == "nt" else 0   # no console window on Windows
    r = subprocess.run([ADB] + list(args), capture_output=True, text=True, timeout=timeout, creationflags=flags)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def open_on_tablet(how="auto"):
    if not ADB:
        return
    try:
        if how in ("auto", "app"):
            code, out = adb("shell", "dumpsys", "package", APP_ID)
            vc = 0
            for part in out.split():
                if part.startswith("versionCode="):
                    try:
                        vc = int(part.split("=", 1)[1])
                    except ValueError:
                        pass
                    break
            if vc >= APP_MIN:
                adb("shell", "am", "start", "-n", APP_ID + "/.MainActivity", "--ez", "link", "true")
                say("Opened the Eye Lab app on the tablet (link on).")
                return
            if how == "app" or vc:
                say("The Eye Lab app on the tablet is %s; opening the browser instead (update the app for the full-screen app route)." % ("too old (build %d)" % vc if vc else "not installed"))
            if how == "app":
                return
        adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "http://localhost:%d/" % PORT)
        say("Opened http://localhost:%d/ in the tablet's browser." % PORT)
    except Exception as e:
        say("Could not open it on the tablet:", e)


def adb_loop(auto_open):
    global ADB
    known = {}
    while True:
        status = None
        ADB = ADB or find_adb()
        if not ADB:
            status = {"ok": False, "msg": "adb not found: put Android's platform-tools folder next to this script (or use --lan with USB tethering)"}
        else:
            try:
                code, out = adb("devices")
                devs = [l.split()[:2] for l in out.splitlines()[1:] if l.strip() and "\t" in l]
                ready = [d[0] for d in devs if len(d) > 1 and d[1] == "device"]
                unauth = [d[0] for d in devs if len(d) > 1 and d[1] == "unauthorized"]
                for s in ready:
                    if s not in known:
                        c2, o2 = adb("-s", s, "reverse", "tcp:%d" % PORT, "tcp:%d" % PORT)
                        known[s] = time.time()
                        say("Tablet %s on USB: link %s." % (s, "ready" if c2 == 0 else "FAILED: " + o2.strip()))
                        if c2 == 0 and auto_open != "none":
                            def later(s=s):
                                time.sleep(3)
                                if not HUB.tablets:
                                    open_on_tablet(auto_open)
                            threading.Thread(target=later, daemon=True).start()
                for s in list(known):
                    if s not in ready:
                        del known[s]
                        say("Tablet %s unplugged." % s)
                if ready:
                    status = {"ok": True, "msg": "tablet on USB (%s), link ready" % ", ".join(ready)}
                elif unauth:
                    status = {"ok": False, "msg": "tablet found but not allowed yet: unlock it and tap Allow on 'Allow USB debugging?'"}
                else:
                    status = {"ok": False, "msg": "no tablet on USB: plug it in, with USB debugging on (Settings > Developer options)"}
            except Exception as e:
                status = {"ok": False, "msg": "adb error: %s" % e}
        if status != HUB.adb:
            HUB.adb = status
            HUB.controls_send(HUB.link_msg())
        time.sleep(2)


def main():
    global INDEX, ARGS, PORT
    ap = argparse.ArgumentParser(description="Eye Lab link: run the tablet's tests from this computer over USB.")
    ap.add_argument("--port", type=int, default=PORT)
    ap.add_argument("--update", action="store_true", help="download the newest test suite first")
    ap.add_argument("--lan", action="store_true", help="also accept the tablet over the network (USB tethering / Wi-Fi)")
    ap.add_argument("--open", default="auto", choices=["auto", "app", "browser", "none"], help="what to open on the tablet when it's plugged in")
    ap.add_argument("--no-console", action="store_true", help="don't open the console in this computer's browser")
    ARGS = ap.parse_args()
    PORT = ARGS.port
    INDEX = find_index(ARGS.update)
    host = "0.0.0.0" if ARGS.lan else "127.0.0.1"
    try:
        srv = Server((host, PORT), Handler)
    except OSError as e:
        say("Port %d is busy (%s). Is the link already running?" % (PORT, e))
        if not ARGS.no_console:
            webbrowser.open("http://localhost:%d/control" % PORT)
        sys.exit(1)
    say("Eye Lab link running. Test suite:", INDEX)
    say("Console on this computer: http://localhost:%d/control" % PORT)
    say("Results are saved in:", SESS_DIR)
    if ARGS.lan:
        say("Also listening on the network: on the tablet open http://<this computer's address>:%d/" % PORT)
    threading.Thread(target=adb_loop, args=(ARGS.open,), daemon=True).start()
    if not ARGS.no_console:
        threading.Timer(0.8, lambda: webbrowser.open("http://localhost:%d/control" % PORT)).start()
    say("Leave this window open while testing. Ctrl+C stops it.")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        say("Stopped.")


ARGS = None
if __name__ == "__main__":
    main()
