# Phone Feed - phone screen + camera -> PC

Live feed from the phone (screen and/or front/back camera) to a PC viewer,
over Tailscale only, token-authenticated. Nothing streams until the user
taps **START** in the app and approves Android's screen-capture prompt;
stop from the app or its notification any time.

## Pieces
- **Android app** `phonefeed-v1.0.apk` - `com.buddy.phonefeed`, Android 8+.
  Screen via MediaProjection (consent prompt every session, ~10 fps, 720px wide),
  camera via Camera2 in a foreground service (~8 fps, 640px wide, front/back
  selectable, either source can be off). Frames are JPEGs POSTed to the PC.
  Permissions: CAMERA, notifications, foreground-service (mediaProjection|camera),
  wake-lock, internet. Server/token prefilled, editable.
- **PC receiver/viewer** `server/phone_feed_server.py` - Python stdlib only.
  Binds only `100.x.x.x:8899`, rejects non-tailnet clients, token auth.
  Viewer page shows screen + camera side by side (MJPEG), status/fps,
  snapshot buttons, Record both / Stop. Recordings save as raw `.mjpeg`
  (+ `.json` sidecar with frame count/duration/avg fps) in
  `C:\Users\<user>\phone-feed\recordings\` - play in VLC or convert:
  `ffmpeg -r <avg_fps> -i phone_screen_....mjpeg out.mp4`.

## Use
1. PC: viewer server running (hidden). Restart anytime by opening
   `C:\Users\<user>\phone-feed\start_phone_feed.pyw`.
   Open the viewer from the Desktop shortcut **Phone Feed Viewer**
   (URL carries the token; don't share it).
2. Phone: Tailscale **Connected**, install `phonefeed-v1.0.apk`, open
   **Phone Feed**, pick screen/camera + front/back, tap **START STREAMING**,
   grant camera/notification permission if asked, approve the
   screen-capture prompt.
3. PC viewer shows both feeds within a second or two. Record/snapshot there.
4. Stop on the phone (app or notification STOP). Android also shows its
   own screen-capture indicator while streaming.

## Endpoints (all token + tailnet only)
- `POST /frame?source=screen|camera` - phone pushes one JPEG
- `GET /` viewer | `GET /stream/screen.mjpg` | `GET /stream/camera.mjpg`
- `GET /snapshot/screen.jpg` | `GET /snapshot/camera.jpg`
- `GET /status` | `GET /health` | `GET /recordings`
- `POST /record/start?source=...` | `POST /record/stop?source=...`

## Notes / limits
- Token lives in `server/phone_feed_config.json` and prefilled in the app;
  change both together to rotate. Keep the viewer URL private.
- Screen size is fixed at start - if you rotate the phone, stop/start to refit.
- MJPEG + PCM audio over WebSocket inside the encrypted Tailscale tunnel.
- Camera may be refused if another app holds it; status line in the app says so.
- Rebuild APK: `python3 ~/workspace/phone-feed/build.py`.

## Sound
- Phone mic streams to PC receiver and plays there; mute/volume in app. PCM over WebSocket, token + tailnet only.
