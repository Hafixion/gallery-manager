#!/usr/bin/env python3
"""Gallery backup receiver. One-way: nothing the phone does ever deletes a backup copy."""
import datetime, hashlib, hmac, io, json, os, re, shutil, subprocess, sys, tempfile, threading, time, zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MOUNT = os.environ.get("GB_MOUNT", "/media/shehab/Phone Sync")
ROOT = os.path.join(MOUNT, "gallery-backup")
CONF = os.path.expanduser(os.environ.get("GB_CONF", "~/.config/gallery-backup"))
PORT = int(os.environ.get("GB_PORT", "9195"))
TEST = os.environ.get("GB_TEST") == "1"
CAP = 2_000_000
BIN_DAYS, WARN_DAYS = 30, 3
LOCK = threading.RLock()
ACTIVE = set()  # hashes being uploaded right now


def mounted():
    return TEST or os.path.ismount(MOUNT)


def load():
    try:
        with open(os.path.join(ROOT, "manifest.json")) as f:
            return json.load(f)
    except FileNotFoundError:
        return {"files": {}, "last_scan": 0}


def save(m):
    p = os.path.join(ROOT, "manifest.json")
    if os.path.exists(p):
        shutil.copyfile(p, p + ".bak")
    with open(p + ".tmp", "w") as f:
        json.dump(m, f)
        f.flush()
        os.fsync(f.fileno())
    os.replace(p + ".tmp", p)


def sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def clean(name):
    return re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name)[-150:]


def month(ts):
    return datetime.datetime.fromtimestamp(ts).strftime("%Y-%m")


def stem_key(path):
    d, n = os.path.split(path)
    return (d, os.path.splitext(n)[0].lower())


def scan(items, now=None):
    """items: the phone's full in-scope inventory. Returns wanted hashes and alerts."""
    now = now or time.time()
    with LOCK:
        m = load()
        files = m["files"]
        here = {i["sha"]: i for i in items}
        stems = {stem_key(i["path"]): i["sha"] for i in items if not i.get("trashed")}
        gone = [s for s, e in files.items() if s not in here and e["state"] in ("ok", "trashed")
                and stems.get(stem_key(e["path"])) in (None, s)]
        alerts = []
        mass = len(gone) > max(200, len(files) // 20)
        if mass:
            alerts.append({"id": "mass", "text": f"{len(gone)} backed-up files are not visible on the phone. Nothing was changed; check permissions or storage."})
        for s, e in files.items():
            i = here.get(s)
            if i:
                e.update(path=i["path"], fav=i.get("fav", False))
                e["state"] = "trashed" if i.get("trashed") else "ok"
                e["expires"] = i.get("expires", 0) if i.get("trashed") else 0
                e.pop("missing_since", None)
            elif e["state"] in ("ok", "trashed", "missing"):
                if stems.get(stem_key(e["path"])) not in (None, s):
                    e["state"] = "replaced"       # compressed or edited under the same name; old copy kept
                elif not mass and e["state"] != "missing":
                    e["state"], e["missing_since"] = "missing", now
        # Alert only shortly before the phone would lose the file for good.
        soon = []
        for e in files.values():
            end = e.get("expires") if e["state"] == "trashed" else (
                e["missing_since"] + BIN_DAYS * 86400 if e["state"] == "missing" else 0)
            if end and 0 < end - now <= WARN_DAYS * 86400:
                soon.append(os.path.basename(e["path"]))
        if soon:
            alerts.append({"id": "expiring", "text": f"{len(soon)} deleted files leave the phone's bin within {WARN_DAYS} days (backup keeps them): " + ", ".join(soon[:5])})
        if shutil.disk_usage(ROOT).free < 10 << 30:
            alerts.append({"id": "space", "text": "Backup drive has under 10 GB free."})
        if m.get("corrupt"):
            alerts.append({"id": "corrupt", "text": f"{len(m['corrupt'])} backup files failed verification."})
        m["last_scan"] = now
        save(m)
        need = [s for s, i in here.items() if s not in files and not i.get("trashed")]
        return {"need": need, "alerts": alerts, "backed_up": len(files)}


def store(part, meta):
    """Verify a finished upload, then file it under current/<month>/."""
    s = meta["sha"]
    if sha(part) != s:
        os.remove(part)
        raise ValueError("hash mismatch")
    with LOCK:
        m = load()
        taken = meta.get("taken") or meta.get("mtime") or time.time()
        rel = os.path.join("current", month(taken), f"{s[:10]}_{clean(os.path.basename(meta['path']))}")
        dst = os.path.join(ROOT, rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        os.replace(part, dst)
        os.utime(dst, (taken, taken))
        m["files"][s] = {"path": meta["path"], "taken": taken, "size": os.path.getsize(dst), "stored": rel,
                         "stored_sha": s, "zip": None, "fav": meta.get("fav", False), "state": "ok"}
        save(m)


def shrink(path):
    """Photos over the cap become WebP <= 2 MB with EXIF. Returns bytes, or None to keep the file as is."""
    from PIL import Image, ImageOps
    if os.path.getsize(path) <= CAP or not path.lower().endswith((".jpg", ".jpeg", ".png")):
        return None
    with open(path, "rb") as f:
        if b"MotionPhoto" in f.read(200_000):
            return None
    im = ImageOps.exif_transpose(Image.open(path))
    exif = im.getexif().tobytes()
    if im.mode not in ("RGB", "RGBA"):
        im = im.convert("RGB")
    for scale in (1, .85, .7, .55, .4):
        x = im if scale == 1 else im.resize((int(im.width * scale), int(im.height * scale)), Image.LANCZOS)
        for q in (90, 82, 74):
            out = io.BytesIO()
            x.save(out, "WEBP", quality=q, exif=exif)
            if out.tell() <= CAP:
                return out.getvalue()
    return None


def close_months(now=None):
    """Zip every finished month. Loose files are removed only after the zip reads back correctly."""
    cur = month(now or time.time())
    with LOCK:
        m = load()
        todo = {}
        for s, e in m["files"].items():
            if not e["zip"] and month(e["taken"]) < cur:
                todo.setdefault(month(e["taken"]), []).append(s)
        for mon, keys in todo.items():
            zp = os.path.join(ROOT, "months", mon + ".zip")
            os.makedirs(os.path.dirname(zp), exist_ok=True)
            tmp = zp + ".tmp"
            if os.path.exists(zp):
                shutil.copyfile(zp, tmp)
            new = {}
            with zipfile.ZipFile(tmp, "a" if os.path.exists(tmp) else "w", zipfile.ZIP_STORED) as z:
                for s in keys:
                    e = m["files"][s]
                    src = os.path.join(ROOT, e["stored"])
                    try:
                        data = shrink(src)
                    except Exception as ex:
                        print("shrink failed", src, ex, file=sys.stderr)
                        data = None
                    name = os.path.basename(src)
                    if data:
                        name = os.path.splitext(name)[0] + ".webp"
                    else:
                        with open(src, "rb") as f:
                            data = f.read()
                    if name not in z.namelist():
                        z.writestr(zipfile.ZipInfo(name, time.localtime(e["taken"])[:6]), data)
                    new[s] = (name, hashlib.sha256(data).hexdigest(), len(data), src)
            with zipfile.ZipFile(tmp) as z:
                for name, h, _, _ in new.values():
                    if hashlib.sha256(z.read(name)).hexdigest() != h:
                        raise RuntimeError(f"zip verify failed for {mon}: {name}")
            os.replace(tmp, zp)
            for s, (name, h, size, src) in new.items():
                m["files"][s].update(zip=f"months/{mon}.zip", stored=name, stored_sha=h, size=size)
            save(m)
            for *_, src in new.values():
                os.remove(src)


def duration(path):
    r = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path],
                       capture_output=True, text=True)
    return float(r.stdout.strip() or 0)


def codec(path):
    r = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=codec_name",
                        "-of", "csv=p=0", path], capture_output=True, text=True, check=True)
    return r.stdout.strip()


def encode(src, dst):
    """HEVC on the GPU, at most 1080p30, AAC 96k. True only if smaller and complete.
    Already-HEVC files are left alone; an ffmpeg failure raises so the file is retried, not marked done."""
    if codec(src) == "hevc":
        return False
    vf = ("scale='if(gt(iw,ih),min(iw,1920),-2)':'if(gt(iw,ih),-2,min(ih,1920))':flags=lanczos,"
          "fps='min(source_fps,30)'")
    subprocess.run(["nice", "-n", "15", "ffmpeg", "-y", "-loglevel", "error", "-hwaccel", "cuda", "-i", src,
                    "-map", "0:v:0", "-map", "0:a:0?", "-vf", vf, "-c:v", "hevc_nvenc", "-preset", "p6",
                    "-tune", "hq", "-rc", "vbr", "-cq", "32", "-b:v", "0", "-pix_fmt", "yuv420p",
                    "-tag:v", "hvc1", "-c:a", "aac", "-b:a", "96k", "-map_metadata", "0",
                    "-movflags", "+faststart", dst], stdin=subprocess.DEVNULL, check=True)
    return (0 < os.path.getsize(dst) < os.path.getsize(src)
            and abs(duration(dst) - duration(src)) <= 0.5)


def squeeze_videos():
    """Compress backed-up videos one group (a month's zip, or one loose file) at a time."""
    files = load()["files"]
    groups = {}
    for s, e in files.items():
        if not e.get("v") and e["path"].lower().endswith(".mp4"):
            groups.setdefault(e["zip"] or "loose:" + s, []).append(s)
    for group, keys in groups.items():
        if not mounted():
            return
        with tempfile.TemporaryDirectory(dir=CONF) as tmp:
            done = {}
            for s in keys:
                e = files[s]
                src, dst = os.path.join(tmp, s + ".src.mp4"), os.path.join(tmp, s + ".mp4")
                try:
                    if e["zip"]:
                        with zipfile.ZipFile(os.path.join(ROOT, e["zip"])) as z, open(src, "wb") as f:
                            shutil.copyfileobj(z.open(e["stored"]), f)
                    else:
                        shutil.copyfile(os.path.join(ROOT, e["stored"]), src)
                    done[s] = dst if encode(src, dst) else None
                    if os.path.exists(src):
                        os.remove(src)
                except Exception as ex:
                    print("video failed", e["path"], ex, file=sys.stderr)
            swap(done)


def swap(done):
    """Put encoded videos in place of the stored ones; None means keep the original."""
    with LOCK:
        m = load()
        new = {s: p for s, p in done.items() if p}
        zipped = {}
        for s, p in new.items():
            e = m["files"][s]
            if e["zip"]:
                zipped.setdefault(e["zip"], {})[e["stored"]] = p
            else:
                dst = os.path.join(ROOT, e["stored"])
                shutil.copyfile(p, dst + ".tmp")
                if sha(dst + ".tmp") != sha(p):
                    raise RuntimeError("copy verify failed " + dst)
                os.replace(dst + ".tmp", dst)
                os.utime(dst, (e["taken"], e["taken"]))
        for rel, repl in zipped.items():
            zp = os.path.join(ROOT, rel)
            with zipfile.ZipFile(zp) as old, zipfile.ZipFile(zp + ".tmp", "w", zipfile.ZIP_STORED) as z:
                want = {}
                for info in old.infolist():
                    name = info.filename
                    data = open(repl[name], "rb").read() if name in repl else old.read(name)
                    z.writestr(zipfile.ZipInfo(name, info.date_time), data)
                    want[name] = hashlib.sha256(data).hexdigest()
            with zipfile.ZipFile(zp + ".tmp") as z:
                if any(hashlib.sha256(z.read(n)).hexdigest() != h for n, h in want.items()):
                    raise RuntimeError("zip verify failed " + rel)
            os.replace(zp + ".tmp", zp)
        for s in done:
            e = m["files"][s]
            e["v"] = 1
            if s in new:
                e.update(stored_sha=sha(new[s]), size=os.path.getsize(new[s]))
        save(m)


WAKE = threading.Event()


def worker():
    while True:
        WAKE.wait(3600)
        WAKE.clear()
        try:
            if mounted() and os.path.isdir(ROOT):
                close_months()
                squeeze_videos()
        except Exception as ex:
            print("worker failed", ex, file=sys.stderr)


class H(BaseHTTPRequestHandler):
    def reply(self, code, obj):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def ok(self):
        with open(os.path.join(CONF, "token")) as f:
            tok = f.read().strip()
        if not hmac.compare_digest(self.headers.get("X-Token", ""), tok):
            self.reply(401, {"error": "token"})
            return False
        if not mounted():
            self.reply(503, {"error": "backup drive not mounted"})
            return False
        os.makedirs(os.path.join(ROOT, "partial"), exist_ok=True)
        return True

    def part(self):
        g = re.fullmatch(r"/file/([0-9a-f]{64})", self.path)
        return g and (g[1], os.path.join(ROOT, "partial", g[1]))

    def do_GET(self):
        if not self.ok():
            return
        p = self.part()
        if p:
            return self.reply(200, {"have": os.path.getsize(p[1]) if os.path.exists(p[1]) else 0})
        self.reply(200, {"files": len(load()["files"])})

    def do_POST(self):
        if not self.ok():
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/scan":
            self.reply(200, scan(body["items"]))
            WAKE.set()
        else:
            self.reply(404, {})

    def do_PUT(self):
        key = self.path
        with LOCK:
            busy = key in ACTIVE
            ACTIVE.add(key)
        if busy:
            self.close_connection = True
            return self.reply(423, {"error": "already uploading"})
        try:
            self.put()
        finally:
            ACTIVE.discard(key)

    def put(self):
        if not self.ok():
            return
        p = self.part()
        if not p:
            return self.reply(404, {})
        meta = json.loads(bytes.fromhex(self.headers["X-Meta"]))
        meta["sha"] = p[0]
        offset, left = int(self.headers.get("X-Offset", 0)), int(self.headers["Content-Length"])
        have = os.path.getsize(p[1]) if os.path.exists(p[1]) else 0
        if offset != have:
            return self.reply(409, {"have": have})
        with open(p[1], "ab") as f:
            while left:
                b = self.rfile.read(min(left, 1 << 20))
                if not b:
                    return
                f.write(b)
                left -= len(b)
            f.flush()
            os.fsync(f.fileno())
        try:
            store(p[1], meta)
        except ValueError as e:
            return self.reply(422, {"error": str(e)})
        self.reply(200, {"stored": True})

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    WAKE.set()
    threading.Thread(target=worker, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
