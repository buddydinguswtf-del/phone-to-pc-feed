#!/usr/bin/env python3
"""Audio for live feeds: PCM16LE 16kHz mono over WebSocket (stdlib only).

Wire format: binary WS frames, each 20ms = 320 samples = 640 bytes PCM16LE.
First server->client text frame is JSON hello {codec,sample_rate,channels,source}.
Capture backends (first that works): PyAudioWPatch WASAPI loopback (desktop),
sounddevice (mic or WASAPI loopback device), PyAudio (mic). If none, streams
silence and reports the error in status instead of dying.
"""
import base64, hashlib, json, queue, struct, threading, time

RATE = 16000
FRAME_SAMPLES = 320
FRAME_BYTES = FRAME_SAMPLES * 2
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

# ---------- minimal RFC6455 ----------
def ws_accept(handler):
    key = handler.headers.get("Sec-WebSocket-Key", "")
    if not key:
        return False
    accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
    handler.send_response(101, "Switching Protocols")
    handler.send_header("Upgrade", "websocket")
    handler.send_header("Connection", "Upgrade")
    handler.send_header("Sec-WebSocket-Accept", accept)
    handler.end_headers()
    return True

def ws_send(sock_file, payload, opcode=2):
    if isinstance(payload, str):
        payload = payload.encode(); opcode = 1
    n = len(payload)
    head = bytes([0x80 | opcode])
    if n < 126:
        head += bytes([n])
    elif n < 65536:
        head += bytes([126]) + struct.pack(">H", n)
    else:
        head += bytes([127]) + struct.pack(">Q", n)
    sock_file.write(head + payload); sock_file.flush()

def ws_recv(sock_file):
    """Return (opcode, payload) or (None, b'') on close/EOF. Handles masking."""
    buf = b""
    opcode_out = None
    while True:
        head = sock_file.read(2)
        if len(head) < 2:
            return None, b""
        fin, opcode = head[0] & 0x80, head[0] & 0x0F
        masked, n = head[1] & 0x80, head[1] & 0x7F
        if n == 126:
            n = struct.unpack(">H", sock_file.read(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", sock_file.read(8))[0]
        mask = sock_file.read(4) if masked else b"\0\0\0\0"
        data = b""
        while len(data) < n:
            chunk = sock_file.read(n - len(data))
            if not chunk:
                return None, b""
            data += chunk
        if masked:
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        if opcode == 8:
            return None, b""
        if opcode == 9:  # ping -> pong handled by caller via return
            return 9, data
        if opcode_out is None:
            opcode_out = opcode
        buf += data
        if fin:
            return opcode_out, buf

class AudioHub:
    """Fan-out PCM frames to WS subscribers; also accepts published frames."""
    def __init__(self, source):
        self.source = source
        self.subs = set()
        self.lock = threading.Lock()
        self.state = {"source": source, "codec": "pcm_s16le", "sample_rate": RATE,
                      "channels": 1, "frames": 0, "clients": 0,
                      "error": "starting", "backend": None, "level": 0.0,
                      "muted": False, "volume": 1.0}
    def publish(self, pcm):
        if len(pcm) != FRAME_BYTES:
            pcm = (pcm + b"\0" * FRAME_BYTES)[:FRAME_BYTES]
        with self.lock:
            vol, muted = self.state["volume"], self.state["muted"]
            self.state["frames"] += 1
        if muted:
            pcm = b"\0" * FRAME_BYTES
        elif vol != 1.0:
            try:
                import numpy as np
                a = np.frombuffer(pcm, dtype=np.int16).astype(np.float32) * vol
                pcm = np.clip(a, -32768, 32767).astype(np.int16).tobytes()
            except Exception:
                pass
        try:
            import numpy as np
            a = np.frombuffer(pcm, dtype=np.int16).astype(np.float32)
            level = float((a * a).mean() ** 0.5 / 32768) if len(a) else 0.0
        except Exception:
            level = 0.0
        with self.lock:
            self.state["level"] = round(level, 4)
            subs = list(self.subs)
        for q in subs:
            try: q.put_nowait(pcm)
            except queue.Full:
                try: q.get_nowait(); q.put_nowait(pcm)
                except Exception: pass
    def serve_ws(self, handler):
        """Stream hub audio to one WS client (blocking)."""
        if not ws_accept(handler):
            return
        q = queue.Queue(maxsize=25)  # ~0.5s buffer, drop oldest when full
        with self.lock:
            self.subs.add(q); self.state["clients"] = len(self.subs)
        try:
            ws_send(handler.wfile, json.dumps({"type": "hello", **self.status()}))
            while True:
                try:
                    pcm = q.get(timeout=5)
                except queue.Empty:
                    ws_send(handler.wfile, b"", opcode=9)  # ping keepalive
                    continue
                ws_send(handler.wfile, pcm)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            with self.lock:
                self.subs.discard(q); self.state["clients"] = len(self.subs)
    def status(self):
        with self.lock:
            return dict(self.state)
    def set(self, muted=None, volume=None):
        with self.lock:
            if muted is not None: self.state["muted"] = bool(muted)
            if volume is not None:
                self.state["volume"] = min(2.0, max(0.0, float(volume)))
            return dict(self.state)

# ---------- capture ----------
def _to_pcm16_mono(data, channels, src_rate):
    """bytes/float or int array -> 16k mono PCM16 bytes (numpy path)."""
    import numpy as np
    if isinstance(data, (bytes, bytearray)):
        a = np.frombuffer(bytes(data), dtype=np.int16).astype(np.float32) / 32768
    else:
        a = np.asarray(data, dtype=np.float32)
    if channels > 1:
        a = a[:len(a) // channels * channels].reshape(-1, channels).mean(axis=1)
    if src_rate != RATE and len(a) > 1:
        n = int(len(a) * RATE / src_rate)
        a = np.interp(np.linspace(0, len(a) - 1, n), np.arange(len(a)), a)
    return np.clip(a * 32767, -32768, 32767).astype(np.int16).tobytes()

class _Framer:
    def __init__(self, hub): self.hub, self.buf = hub, b""
    def feed(self, pcm):
        self.buf += pcm
        while len(self.buf) >= FRAME_BYTES:
            self.hub.publish(self.buf[:FRAME_BYTES]); self.buf = self.buf[FRAME_BYTES:]

def _capture_sounddevice(hub, kind, device_hint):
    import sounddevice as sd
    device = None
    if device_hint:
        for i, d in enumerate(sd.query_devices()):
            if device_hint.lower() in d["name"].lower() and d["max_input_channels"] > 0:
                device = i; break
    if kind == "desktop" and device is None:
        # WASAPI loopback: output device opened as input with loopback flag
        try:
            wasapi = sd.WasapiSettings(loopback=True)
            out = sd.default.device[1]
            info = sd.query_devices(out)
            framer = _Framer(hub)
            with sd.InputStream(device=out, channels=min(2, info["max_output_channels"]),
                                samplerate=int(info["default_samplerate"]),
                                dtype="float32", blocksize=1024,
                                extra_settings=wasapi) as stream:
                hub.state.update(backend=f"sounddevice WASAPI loopback {info['name']}",
                                 error=None)
                while True:
                    data, _ = stream.read(1024)
                    framer.feed(_to_pcm16_mono(data, data.shape[1],
                                                int(info["default_samplerate"])))
        except Exception as e:
            raise RuntimeError(f"sounddevice loopback: {e}")
    info = sd.query_devices(device if device is not None else sd.default.device[0])
    rate = int(info["default_samplerate"]); ch = min(2, info["max_input_channels"])
    framer = _Framer(hub)
    with sd.InputStream(device=device, channels=ch, samplerate=rate,
                        dtype="float32", blocksize=1024) as stream:
        hub.state.update(backend=f"sounddevice {info['name']}", error=None)
        while True:
            data, _ = stream.read(1024)
            framer.feed(_to_pcm16_mono(data, ch, rate))

def _capture_pyaudio(hub, kind, device_hint):
    try:
        import pyaudiowpatch as pyaudio
    except ImportError:
        import pyaudio
    pa = pyaudio.PyAudio()
    idx, rate, ch = None, RATE, 1
    if kind == "desktop" and hasattr(pa, "get_wasapi_loopback_analogue_by_dict"):
        out = pa.get_default_output_device_info()
        loop = pa.get_wasapi_loopback_analogue_by_dict(out)
        idx, rate, ch = loop["index"], int(loop["defaultSampleRate"]), \
            int(loop["maxInputChannels"])
        name = loop["name"]
    else:
        for i in range(pa.get_device_count()):
            d = pa.get_device_info_by_index(i)
            if d["maxInputChannels"] > 0 and (
                    not device_hint or device_hint.lower() in d["name"].lower()):
                idx, rate = i, int(d["defaultSampleRate"])
                ch = min(2, int(d["maxInputChannels"])); name = d["name"]; break
    if idx is None:
        raise RuntimeError("no input device")
    stream = pa.open(format=pyaudio.paInt16, channels=ch, rate=rate, input=True,
                     input_device_index=idx, frames_per_buffer=1024)
    hub.state.update(backend=f"pyaudio {name}", error=None)
    framer = _Framer(hub)
    while True:
        framer.feed(_to_pcm16_mono(stream.read(1024, exception_on_overflow=False),
                                    ch, rate))

def capture_loop(hub, kind, device_hint=""):
    """kind: 'desktop' (system audio loopback) or 'mic'. Retries forever;
    publishes silence while no backend works so clients stay connected."""
    silence = b"\0" * FRAME_BYTES
    while True:
        for fn in (_capture_sounddevice, _capture_pyaudio):
            try:
                fn(hub, kind, device_hint)
            except Exception as e:
                hub.state.update(error=f"{fn.__name__}: {e}", backend=None)
        # no backend: silence at realtime pace, retry in 10s
        t_end = time.time() + 10
        while time.time() < t_end:
            hub.publish(silence); time.sleep(FRAME_SAMPLES / RATE)

def start_capture(hub, kind, device_hint=""):
    t = threading.Thread(target=capture_loop, args=(hub, kind, device_hint),
                         daemon=True)
    t.start(); return t

# ---------- playback (phone mic -> PC speakers) ----------
class Player:
    def __init__(self):
        self.q = queue.Queue(maxsize=50)
        self.state = {"backend": None, "error": "starting", "frames": 0,
                      "muted": False, "volume": 1.0}
        threading.Thread(target=self._loop, daemon=True).start()
    def play(self, pcm):
        self.state["frames"] += 1
        if self.state["muted"]:
            return
        vol = self.state["volume"]
        if vol != 1.0:
            try:
                import numpy as np
                a = np.frombuffer(pcm, dtype=np.int16).astype(np.float32) * vol
                pcm = np.clip(a, -32768, 32767).astype(np.int16).tobytes()
            except Exception:
                pass
        try: self.q.put_nowait(pcm)
        except queue.Full:
            try: self.q.get_nowait(); self.q.put_nowait(pcm)
            except Exception: pass
    def set(self, muted=None, volume=None):
        if muted is not None: self.state["muted"] = bool(muted)
        if volume is not None:
            self.state["volume"] = min(2.0, max(0.0, float(volume)))
        return dict(self.state)
    def _loop(self):
        while True:
            try:
                import sounddevice as sd
                with sd.RawOutputStream(samplerate=RATE, channels=1,
                                        dtype="int16", blocksize=FRAME_SAMPLES) as s:
                    self.state.update(backend="sounddevice output", error=None)
                    while True:
                        s.write(self.q.get())
            except Exception as e:
                self.state.update(error=f"sounddevice out: {e}", backend=None)
            try:
                import pyaudio
                pa = pyaudio.PyAudio()
                s = pa.open(format=pyaudio.paInt16, channels=1, rate=RATE,
                            output=True, frames_per_buffer=FRAME_SAMPLES)
                self.state.update(backend="pyaudio output", error=None)
                while True:
                    s.write(self.q.get())
            except Exception as e:
                self.state.update(error=f"pyaudio out: {e}", backend=None)
            # drain silently, retry in 10s
            t_end = time.time() + 10
            while time.time() < t_end:
                try: self.q.get(timeout=1)
                except queue.Empty: pass
