"""run: python3 server/test_backupd.py"""
import hashlib, json, os, tempfile, threading, time, urllib.request, zipfile
from http.server import ThreadingHTTPServer

d = tempfile.mkdtemp()
os.environ.update(GB_MOUNT=d, GB_CONF=d, GB_TEST="1")
import backupd as b

open(d + "/token", "w").write("t")
srv = ThreadingHTTPServer(("127.0.0.1", 0), b.H)
threading.Thread(target=srv.serve_forever, daemon=True).start()


def call(method, path, data=None, headers={}):
    r = urllib.request.Request(f"http://127.0.0.1:{srv.server_port}{path}", data, {"X-Token": "t", **headers}, method=method)
    try:
        return 200, json.load(urllib.request.urlopen(r))
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)


now = time.time()
data = os.urandom(3000)
h = hashlib.sha256(data).hexdigest()
old = now - 90 * 86400
item = {"sha": h, "path": "DCIM/Camera/a.mp4", "taken": old}
meta = {"X-Meta": json.dumps(item).encode().hex()}
assert call("POST", "/scan", json.dumps({"items": [item]}).encode())[1]["need"] == [h]
assert call("PUT", "/file/" + h, data[:1000], {**meta, "X-Offset": "0"})[0] == 422  # truncated content rejected
assert call("PUT", "/file/" + h, data, {**meta, "X-Offset": "5"})[0] == 409
assert call("PUT", "/file/" + h, data, {**meta, "X-Offset": "0"})[0] == 200
b.close_months()
e = b.load()["files"][h]
assert e["zip"] and zipfile.ZipFile(os.path.join(b.ROOT, e["zip"])).read(e["stored"]) == data
assert not any(f for _, _, fs in os.walk(b.ROOT + "/current") for f in fs)
# deletion: silent at first, warns near expiry, copy kept
assert b.scan([], now)["alerts"] == []
assert b.scan([], now + 28 * 86400)["alerts"][0]["id"] == "expiring"
assert os.path.exists(os.path.join(b.ROOT, e["zip"]))
# returns, then visible trash
b.scan([item], now)
assert b.load()["files"][h]["state"] == "ok"
assert b.scan([{**item, "trashed": True, "expires": now + 86400}], now)["alerts"][0]["id"] == "expiring"
# compression swap is not a deletion
b.scan([item], now)
b.scan([{"sha": "f" * 64, "path": "DCIM/Camera/a.webp"}], now)
assert b.load()["files"][h]["state"] == "replaced"
assert call("GET", "/", headers={"X-Token": "no"})[0] == 401
# videos are compressed, both loose and zipped, keeping their date
import subprocess
subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=30", "-t", "2",
                "-c:v", "libx264", "-qp", "0", d + "/v.mp4"], check=True)
for name, taken in (("z.mp4", old), ("l.mp4", now)):
    v = open(d + "/v.mp4", "rb").read() + name.encode()
    vh = hashlib.sha256(v).hexdigest()
    part = d + "/part"
    open(part, "wb").write(v)
    b.store(part, {"sha": vh, "path": "DCIM/Camera/" + name, "taken": taken})
    b.close_months()
    b.squeeze_videos()
    e = b.load()["files"][vh]
    stored = zipfile.ZipFile(os.path.join(b.ROOT, e["zip"])).read(e["stored"]) if e["zip"] else open(os.path.join(b.ROOT, e["stored"]), "rb").read()
    assert bool(e["zip"]) == (name == "z.mp4") and len(stored) < len(v) and hashlib.sha256(stored).hexdigest() == e["stored_sha"]
print("all passed")
