#!/usr/bin/env python3
"""Phone Feed receiver/viewer for PC.

Phone app POSTs JPEG frames (screen + camera) here over Tailscale.
Viewer page shows both live (MJPEG), with snapshot + record (.mjpeg) controls.
Stdlib only. Binds ONLY the Tailscale IP in phone_feed_config.json,
rejects non-tailnet clients, token auth on every endpoint.
"""
import json, os, threading, time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

HERE = Path(__file__).resolve().parent
CFG = json.loads((HERE / "phone_feed_config.json").read_text())
BIND = CFG.get("bind", "100.x.x.x")
PORT = int(CFG.get("port", 8899))
TOKEN = CFG["token"]
REC_DIR = HERE / CFG.get("record_dir", "recordings")
REC_DIR.mkdir(exist_ok=True)
LOG = HERE / "phone_feed.log"

def log(msg):
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}\n"
    try:
        with open(LOG, "a", encoding="utf-8") as f: f.write(line)
    except Exception: pass
    print(line, end="", flush=True)

SOURCES = ("screen", "camera")
state = {s: {"jpeg": None, "time": 0.0, "count": 0, "bytes": 0,
             "times": deque(maxlen=60)} for s in SOURCES}
cond = threading.Condition()
recording = {}  # source -> {file, path, count, bytes, start}

def fps(s):
    t = state[s]["times"]
    if len(t) < 2: return 0.0
    span = t[-1] - t[0]
    return round((len(t) - 1) / span, 1) if span > 0 else 0.0

def status_obj():
    now = time.time()
    return {"ok": True, "port": PORT, "sources": {
        s: {"frames": state[s]["count"], "fps": fps(s),
            "age_s": round(now - state[s]["time"], 1) if state[s]["time"] else None,
            "last_bytes": state[s]["bytes"],
            "recording": s in recording,
            "record_file": recording[s]["path"].name if s in recording else None,
            "record_frames": recording[s]["count"] if s in recording else 0}
        for s in SOURCES}}

def start_record(s):
    if s in recording: return {"ok": True, "already": True, "file": recording[s]["path"].name}
    name = f"phone_{s}_{time.strftime('%Y%m%d_%H%M%S')}.mjpeg"
    path = REC_DIR / name
    recording[s] = {"file": open(path, "wb"), "path": path, "count": 0,
                    "bytes": 0, "start": time.time()}
    log(f"record start {s} -> {path}")
    return {"ok": True, "file": name}

def stop_record(s):
    r = recording.pop(s, None)
    if not r: return {"ok": True, "already": True}
    try: r["file"].close()
    except Exception: pass
    dur = round(time.time() - r["start"], 1)
    meta = {"source": s, "file": r["path"].name, "frames": r["count"],
            "bytes": r["bytes"], "duration_s": dur,
            "avg_fps": round(r["count"] / dur, 2) if dur else 0,
            "note": "Raw MJPEG (concatenated JPEGs). Play/convert with VLC or: "
                    "ffmpeg -r <avg_fps> -i file.mjpeg out.mp4"}
    (REC_DIR / (r["path"].stem + ".json")).write_text(json.dumps(meta, indent=2))
    log(f"record stop {s}: {meta}")
    return {"ok": True, **meta}

VIEWER = """<!doctype html><html><head><meta charset="utf-8">
<title>Phone Feed - PC Viewer</title>
<style>body{background:#111;color:#eee;font-family:sans-serif;margin:12px}
.row{display:flex;gap:12px;flex-wrap:wrap}.pane{flex:1;min-width:320px}
img{width:100%;background:#222;border:1px solid #444;min-height:200px}
button{font-size:16px;padding:8px 14px;margin:4px;cursor:pointer}
#status{color:#ff0;white-space:pre-wrap}</style></head><body>
<h2>Phone Feed - live from phone (Tailscale only)</h2>
<div>
<button onclick="rec('start')">[REC] Record both</button>
<button onclick="rec('stop')">[STOP] Stop recording</button>
<button onclick="snap('screen')">Snapshot screen</button>
<button onclick="snap('camera')">Snapshot camera</button>
</div><div id="status">waiting...</div>
<div class="row">
<div class="pane"><h3>Phone screen</h3><img id="screen"></div>
<div class="pane"><h3>Phone camera</h3><img id="camera"></div>
</div>
<p>On the phone: Tailscale Connected -> open <b>Phone Feed</b> -> START -> approve
screen-capture prompt. Recordings save as .mjpeg in the recordings folder
(play in VLC, or convert with ffmpeg).</p>
<script>
const tok=new URLSearchParams(location.search).get('token')||'';
document.getElementById('screen').src='/stream/screen.mjpg?token='+encodeURIComponent(tok);
document.getElementById('camera').src='/stream/camera.mjpg?token='+encodeURIComponent(tok);
async function rec(a){for(const s of['screen','camera']){
 await fetch('/record/'+a+'?source='+s+'&token='+encodeURIComponent(tok),{method:'POST'});}poll();}
function snap(s){window.open('/snapshot/'+s+'.jpg?token='+encodeURIComponent(tok),'_blank');}
async function poll(){try{const r=await fetch('/status?token='+encodeURIComponent(tok));
 const j=await r.json();let t='';
 for(const s of['screen','camera']){const x=j.sources[s];
  t+=s+': '+x.frames+' frames, '+x.fps+' fps, last '+(x.age_s===null?'never':x.age_s+'s ago')
   +(x.recording?'  [REC] REC '+x.record_file+' ('+x.record_frames+')':'')+'\\n';}
 document.getElementById('status').textContent=t;}catch(e){
 document.getElementById('status').textContent='status error '+e;}}
setInterval(poll,1000);poll();
</script></body></html>"""

class H(BaseHTTPRequestHandler):
    timeout = 30
    def log_message(self, *a): pass
    def _tailnet(self):
        ip = self.client_address[0]
        if ip in ("127.0.0.1", "::1"): return True
        try:
            a, b = ip.split(".")[:2]
            return int(a) == 100 and 64 <= int(b) <= 127
        except Exception: return False
    def _auth(self, q):
        tok = (q.get("token", [""])[0] or self.headers.get("X-Token", ""))
        return tok == TOKEN
    def _send(self, code, body, ctype="application/json"):
        if isinstance(body, (dict, list)): body = json.dumps(body).encode()
        elif isinstance(body, str): body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)
    def _guard(self, q):
        if not self._tailnet():
            self._send(403, {"error": "tailnet only"}); return False
        if not self._auth(q):
            self._send(401, {"error": "bad token"}); return False
        return True

    def do_POST(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if not self._guard(q): return
        src = q.get("source", [""])[0]
        if u.path == "/frame":
            if src not in SOURCES:
                return self._send(400, {"error": "source must be screen|camera"})
            n = int(self.headers.get("Content-Length", 0))
            if n <= 0 or n > 5_000_000:
                return self._send(400, {"error": "bad frame size"})
            data = self.rfile.read(n)
            if not data.startswith(b"\xff\xd8"):
                return self._send(400, {"error": "not jpeg"})
            with cond:
                st = state[src]
                st["jpeg"] = data; st["time"] = time.time()
                st["count"] += 1; st["bytes"] = len(data)
                st["times"].append(st["time"])
                r = recording.get(src)
                if r:
                    r["file"].write(data); r["count"] += 1; r["bytes"] += len(data)
                    if r["count"] % 30 == 0: r["file"].flush()
                cond.notify_all()
            return self._send(200, {"ok": True, "source": src,
                                    "frames": state[src]["count"]})
        if u.path in ("/record/start", "/record/stop"):
            if src not in SOURCES:
                return self._send(400, {"error": "source must be screen|camera"})
            fn = start_record if u.path.endswith("start") else stop_record
            return self._send(200, fn(src))
        return self._send(404, {"error": "not found"})

    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if not self._guard(q): return
        if u.path in ("/", "/index.html"):
            return self._send(200, VIEWER, "text/html; charset=utf-8")
        if u.path == "/health":
            return self._send(200, {"ok": True, "service": "phone-feed",
                                    "bind": BIND, "port": PORT, "tailscaleOnly": True})
        if u.path == "/status":
            return self._send(200, status_obj())
        if u.path == "/recordings":
            files = [{"name": p.name, "bytes": p.stat().st_size}
                     for p in sorted(REC_DIR.glob("*.mjpeg"))]
            return self._send(200, {"recordings": files})
        for s in SOURCES:
            if u.path == f"/snapshot/{s}.jpg":
                jpg = state[s]["jpeg"]
                if not jpg: return self._send(404, {"error": f"no {s} frame yet"})
                return self._send(200, jpg, "image/jpeg")
            if u.path == f"/stream/{s}.mjpg":
                return self._stream(s)
        return self._send(404, {"error": "not found"})

    def _stream(self, s):
        self.send_response(200)
        self.send_header("Content-Type",
                         "multipart/x-mixed-replace; boundary=phonefeed")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        last_sent_count = -1; last_sent_at = 0
        try:
            while True:
                with cond:
                    cond.wait(timeout=1.0)
                    jpg, cnt = state[s]["jpeg"], state[s]["count"]
                now = time.time()
                if jpg and (cnt != last_sent_count or now - last_sent_at >= 1.0):
                    self.wfile.write(b"--phonefeed\r\nContent-Type: image/jpeg\r\n"
                                     b"Content-Length: " + str(len(jpg)).encode()
                                     + b"\r\n\r\n" + jpg + b"\r\n")
                    self.wfile.flush()
                    last_sent_count = cnt; last_sent_at = now
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass

if __name__ == "__main__":
    srv = ThreadingHTTPServer((BIND, PORT), H)
    srv.daemon_threads = True
    log(f"phone-feed receiver on http://{BIND}:{PORT}/ (tailnet only, token auth)")
    srv.serve_forever()
