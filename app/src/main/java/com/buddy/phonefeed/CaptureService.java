package com.buddy.phonefeed;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.util.Size;
import android.view.WindowManager;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import android.media.AudioRecord;
import android.media.AudioFormat;
import android.media.MediaRecorder;
import android.util.Base64;

public class CaptureService extends Service {
  static final String ACTION_START = "com.buddy.phonefeed.START";
  static final String ACTION_STOP = "com.buddy.phonefeed.STOP";
  static final String ACTION_STATUS = "com.buddy.phonefeed.STATUS";
  static volatile boolean running = false;
  static volatile String lastStatus = null;

  String server, token;
  boolean useScreen, useCamera, front, useMic;
  static volatile boolean muted = false;
  static volatile float gain = 1f;
  AudioSender audioSender;
  MediaProjection projection;
  VirtualDisplay vdisplay;
  ImageReader screenReader, camReader;
  CameraDevice camDevice;
  CameraCaptureSession camSession;
  HandlerThread camThread;
  Handler camHandler;
  PowerManager.WakeLock wake;
  FrameSender screenSender, camSender;
  long lastScreenMs = 0, lastCamMs = 0;
  int camRotation = 90;
  boolean camMirror = false;

  public IBinder onBind(Intent i) { return null; }

  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && ACTION_STOP.equals(intent.getAction())) {
      stopAll("Stopped.");
      stopSelf();
      return START_NOT_STICKY;
    }
    if (running) { broadcast("Already streaming."); return START_STICKY; }
    server = intent.getStringExtra("server");
    token = intent.getStringExtra("token");
    useScreen = intent.getBooleanExtra("screen", true);
    useCamera = intent.getBooleanExtra("camera", true);
    front = intent.getBooleanExtra("front", true);
    useMic = intent.getBooleanExtra("mic", true);
    muted = intent.getBooleanExtra("muted", false);
    gain = intent.getFloatExtra("gain", 1f);
    int resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED);
    Intent data = null;
    if (Build.VERSION.SDK_INT >= 33) data = intent.getParcelableExtra("data", Intent.class);
    else data = intent.getParcelableExtra("data");
    try {
      startForegroundNow();
      PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
      wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonefeed:stream");
      wake.acquire();
      running = true;
      if (useScreen) {
        screenSender = new FrameSender("screen"); screenSender.start();
        startScreen(resultCode, data);
      }
      if (useCamera) {
        camSender = new FrameSender("camera"); camSender.start();
        startCamera();
      }
      if (useMic) { audioSender = new AudioSender(); audioSender.start(); }
      broadcast("Streaming" + (useScreen ? " screen" : "") + (useCamera ? " + camera" : "") + (useMic ? " + mic" : "")
          + " to PC. Tap STOP to end.");
    } catch (Exception e) {
      broadcast("Start failed: " + e.getMessage());
      stopAll("Start failed: " + e.getMessage());
      stopSelf();
    }
    return START_STICKY;
  }

  void startForegroundNow() {
    String ch = "phonefeed";
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationChannel c = new NotificationChannel(ch, "Phone Feed streaming",
          NotificationManager.IMPORTANCE_LOW);
      nm.createNotificationChannel(c);
    }
    Intent open = new Intent(this, MainActivity.class);
    PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Intent stop = new Intent(this, CaptureService.class); stop.setAction(ACTION_STOP);
    PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Notification.Builder nb = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, ch) : new Notification.Builder(this);
    Notification n = nb.setContentTitle("Phone Feed streaming to PC")
        .setContentText("Screen/camera live over Tailscale. Tap to open, or Stop.")
        .setSmallIcon(android.R.drawable.presence_video_online)
        .setContentIntent(openPi)
        .addAction(android.R.drawable.ic_media_pause, "STOP", stopPi)
        .setOngoing(true).build();
    int type = 0;
    if (Build.VERSION.SDK_INT >= 29 && useScreen)
      type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
    if (Build.VERSION.SDK_INT >= 30 && useCamera)
      type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
    if (Build.VERSION.SDK_INT >= 30 && useMic)
      type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
    if (Build.VERSION.SDK_INT >= 29 && type != 0) startForeground(42, n, type);
    else startForeground(42, n);
  }

  // ---------- screen ----------
  void startScreen(int resultCode, Intent data) {
    if (data == null) throw new IllegalStateException("no screen consent");
    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
    projection = mpm.getMediaProjection(resultCode, data);
    projection.registerCallback(new MediaProjection.Callback() {
      public void onStop() { broadcast("Screen capture ended by Android."); }
    }, new Handler(Looper.getMainLooper()));
    WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
    DisplayMetrics dm = new DisplayMetrics();
    wm.getDefaultDisplay().getRealMetrics(dm);
    int w = dm.widthPixels, h = dm.heightPixels;
    screenReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
    screenReader.setOnImageAvailableListener(r -> {
      long now = System.currentTimeMillis();
      Image img = null;
      try {
        img = r.acquireLatestImage();
        if (img == null || !running) return;
        if (now - lastScreenMs < 100) return; // ~10 fps
        lastScreenMs = now;
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int rowPadding = rowStride - pixelStride * w;
        Bitmap bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h,
            Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buf);
        Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, w, h);
        if (cropped != bmp) bmp.recycle();
        int tw = 720, th = Math.max(2, (int) (720f * h / w));
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, tw, th, true);
        if (scaled != cropped) cropped.recycle();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 65, out);
        scaled.recycle();
        if (screenSender != null) screenSender.offer(out.toByteArray());
      } catch (Exception ignored) {
      } finally { if (img != null) img.close(); }
    }, new Handler(Looper.getMainLooper()));
    vdisplay = projection.createVirtualDisplay("PhoneFeed", w, h, dm.densityDpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        screenReader.getSurface(), null, null);
  }

  // ---------- camera ----------
  void startCamera() throws Exception {
    if (checkSelfPermission(android.Manifest.permission.CAMERA)
        != PackageManager.PERMISSION_GRANTED)
      throw new IllegalStateException("camera permission not granted");
    CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
    String chosen = null; CameraCharacteristics chars = null;
    for (String id : cm.getCameraIdList()) {
      CameraCharacteristics c = cm.getCameraCharacteristics(id);
      Integer facing = c.get(CameraCharacteristics.LENS_FACING);
      int want = front ? CameraCharacteristics.LENS_FACING_FRONT
                       : CameraCharacteristics.LENS_FACING_BACK;
      if (facing != null && facing == want) { chosen = id; chars = c; break; }
    }
    if (chosen == null) { // fall back to any camera
      String[] ids = cm.getCameraIdList();
      if (ids.length == 0) throw new IllegalStateException("no camera");
      chosen = ids[0]; chars = cm.getCameraCharacteristics(chosen);
    }
    Integer sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
    int so = sensor == null ? 90 : sensor;
    camRotation = front ? (so % 360) : ((so + 360) % 360);
    camMirror = front;
    android.hardware.camera2.params.StreamConfigurationMap map =
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
    Size best = null;
    for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
      if (s.getWidth() <= 1280 && s.getHeight() <= 720) {
        if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight())
          best = s;
      }
    }
    if (best == null) best = new Size(640, 480);
    final int cw = best.getWidth(), chh = best.getHeight();
    camReader = ImageReader.newInstance(cw, chh, ImageFormat.YUV_420_888, 2);
    camThread = new HandlerThread("phonefeed-cam"); camThread.start();
    camHandler = new Handler(camThread.getLooper());
    camReader.setOnImageAvailableListener(r -> {
      long now = System.currentTimeMillis();
      Image img = null;
      try {
        img = r.acquireLatestImage();
        if (img == null || !running) return;
        if (now - lastCamMs < 125) return; // ~8 fps
        lastCamMs = now;
        byte[] nv21 = yuvToNv21(img, cw, chh);
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, cw, chh, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, cw, chh), 70, out);
        Bitmap bmp = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size());
        if (bmp == null) return;
        Matrix m = new Matrix();
        m.postRotate(camRotation);
        if (camMirror) m.postScale(-1, 1);
        Bitmap rot = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (rot != bmp) bmp.recycle();
        int tw = Math.min(640, rot.getWidth());
        int th = Math.max(2, (int) ((float) tw * rot.getHeight() / rot.getWidth()));
        Bitmap scaled = Bitmap.createScaledBitmap(rot, tw, th, true);
        if (scaled != rot) rot.recycle();
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 68, out2);
        scaled.recycle();
        if (camSender != null) camSender.offer(out2.toByteArray());
      } catch (Exception ignored) {
      } finally { if (img != null) img.close(); }
    }, camHandler);
    cm.openCamera(chosen, new CameraDevice.StateCallback() {
      public void onOpened(CameraDevice cam) {
        camDevice = cam;
        try {
          cam.createCaptureSession(Arrays.asList(camReader.getSurface()),
            new CameraCaptureSession.StateCallback() {
              public void onConfigured(CameraCaptureSession s) {
                camSession = s;
                try {
                  CaptureRequest.Builder rb = cam.createCaptureRequest(
                      CameraDevice.TEMPLATE_PREVIEW);
                  rb.addTarget(camReader.getSurface());
                  rb.set(CaptureRequest.CONTROL_AF_MODE,
                      CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                  rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                  s.setRepeatingRequest(rb.build(), null, camHandler);
                } catch (Exception e) { broadcast("Camera request failed: " + e.getMessage()); }
              }
              public void onConfigureFailed(CameraCaptureSession s) {
                broadcast("Camera session failed to configure.");
              }
            }, camHandler);
        } catch (Exception e) { broadcast("Camera session failed: " + e.getMessage()); }
      }
      public void onDisconnected(CameraDevice cam) { cam.close(); }
      public void onError(CameraDevice cam, int err) {
        broadcast("Camera error " + err + " (in use by another app?)");
        cam.close();
      }
    }, camHandler);
  }

  static byte[] yuvToNv21(Image img, int w, int h) {
    Image.Plane[] planes = img.getPlanes();
    ByteBuffer yBuf = planes[0].getBuffer();
    ByteBuffer uBuf = planes[1].getBuffer();
    ByteBuffer vBuf = planes[2].getBuffer();
    int ySize = yBuf.remaining(), uSize = uBuf.remaining(), vSize = vBuf.remaining();
    byte[] nv21 = new byte[w * h * 3 / 2];
    // Y plane (respect row stride by copying row-wise when padded)
    int yRowStride = planes[0].getRowStride();
    if (yRowStride == w) {
      yBuf.get(nv21, 0, Math.min(ySize, w * h));
    } else {
      byte[] row = new byte[yRowStride];
      for (int r = 0; r < h; r++) {
        int n = Math.min(yRowStride, yBuf.remaining());
        yBuf.get(row, 0, n);
        System.arraycopy(row, 0, nv21, r * w, Math.min(w, n));
      }
    }
    // VU interleaved: V plane then U, honoring pixel stride
    int uvH = h / 2, uvW = w / 2;
    int vRow = planes[2].getRowStride(), vPix = planes[2].getPixelStride();
    int uRow = planes[1].getRowStride(), uPix = planes[1].getPixelStride();
    byte[] vBytes = new byte[vSize]; vBuf.get(vBytes);
    byte[] uBytes = new byte[uSize]; uBuf.get(uBytes);
    int pos = w * h;
    for (int r = 0; r < uvH; r++) {
      for (int c = 0; c < uvW; c++) {
        int vi = r * vRow + c * vPix, ui = r * uRow + c * uPix;
        nv21[pos++] = vi < vBytes.length ? vBytes[vi] : (byte)128;
        nv21[pos++] = ui < uBytes.length ? uBytes[ui] : (byte)128;
      }
    }
    return nv21;
  }

  // ---------- sender ----------
  class FrameSender extends Thread {
    final String source;
    volatile byte[] latest = null;
    volatile boolean alive = true;
    int sent = 0, errors = 0;
    FrameSender(String s) { source = s; setDaemon(true); }
    void offer(byte[] jpg) {
      synchronized (this) { latest = jpg; notifyAll(); }
    }
    void shutdown() { alive = false; synchronized (this) { notifyAll(); } }
    public void run() {
      while (alive && running) {
        byte[] frame;
        synchronized (this) {
          while (latest == null && alive && running) {
            try { wait(1000); } catch (InterruptedException e) { return; }
          }
          frame = latest; latest = null;
        }
        if (frame == null) continue;
        try {
          String base = server.trim();
          while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
          URL u = new URL(base + "/frame?source=" + source + "&token="
              + URLEncoder.encode(token.trim(), "UTF-8"));
          HttpURLConnection c = (HttpURLConnection) u.openConnection();
          c.setRequestMethod("POST"); c.setDoOutput(true);
          c.setConnectTimeout(4000); c.setReadTimeout(4000);
          c.setRequestProperty("Content-Type", "image/jpeg");
          c.setFixedLengthStreamingMode(frame.length);
          OutputStream o = c.getOutputStream(); o.write(frame); o.close();
          int code = c.getResponseCode();
          c.disconnect();
          if (code != 200) throw new IOException("HTTP " + code);
          sent++; errors = 0;
          if (sent % 50 == 0) broadcast("Streaming " + source + " — " + sent
              + " frames sent to PC.");
        } catch (Exception e) {
          errors++;
          if (errors == 1 || errors % 20 == 0)
            broadcast("Can't reach PC viewer (" + source + "): " + e.getMessage()
                + " — Tailscale Connected? Viewer running?");
          try { Thread.sleep(800); } catch (InterruptedException ie) { return; }
        }
      }
    }
  }

  // ---------- mic audio: PCM16 16k mono, WS binary frames ----------
  class AudioSender extends Thread {
    volatile boolean alive = true; volatile Socket sock;
    AudioSender() { setDaemon(true); }
    void shutdown() { alive = false; try { if (sock != null) sock.close(); } catch (Exception ignored) {} }
    public void run() {
      AudioRecord rec = null;
      try {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED)
          throw new IllegalStateException("mic permission not granted");
        int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT);
        rec = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            Math.max(min, 6400));
        if (rec.getState() != AudioRecord.STATE_INITIALIZED)
          throw new IllegalStateException("AudioRecord init failed");
        URI uri = new URI(server.trim());
        String host = uri.getHost(); int port = uri.getPort() > 0 ? uri.getPort() : 80;
        sock = new Socket(); sock.connect(new InetSocketAddress(host, port), 8000);
        sock.setTcpNoDelay(true);
        OutputStream out = sock.getOutputStream();
        InputStream in = new BufferedInputStream(sock.getInputStream());
        String key = Base64.encodeToString(new byte[16], Base64.NO_WRAP);
        out.write(("GET /audio.ws?token=" + URLEncoder.encode(token.trim(), "UTF-8")
            + " HTTP/1.1\r\nHost: " + host + ":" + port
            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: "
            + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes("UTF-8"));
        out.flush();
        StringBuilder head = new StringBuilder(); int c;
        while (!head.toString().endsWith("\r\n\r\n") && (c = in.read()) != -1)
          head.append((char) c);
        if (!head.toString().contains("101"))
          throw new IOException("audio handshake: " + head.toString().split("\r\n")[0]);
        rec.startRecording();
        broadcast("Mic sound streaming to PC" + (muted ? " (muted)" : "") + ".");
        byte[] buf = new byte[640]; Random rnd = new Random();
        while (alive && running) {
          int n = rec.read(buf, 0, buf.length);
          if (n <= 0) continue;
          byte[] frame = Arrays.copyOf(buf, n);
          if (muted) Arrays.fill(frame, (byte) 0);
          else if (gain != 1f) for (int i = 0; i + 1 < frame.length; i += 2) {
            int v = (short) ((frame[i] & 0xFF) | ((frame[i+1] & 0xFF) << 8));
            v = Math.max(-32768, Math.min(32767, (int) (v * gain)));
            frame[i] = (byte) v; frame[i+1] = (byte) (v >> 8);
          }
          byte[] mask = new byte[4]; rnd.nextBytes(mask);
          ByteArrayOutputStream f = new ByteArrayOutputStream();
          f.write(0x82);
          if (frame.length < 126) f.write(0x80 | frame.length);
          else { f.write(0x80 | 126); f.write(frame.length >> 8); f.write(frame.length); }
          f.write(mask);
          for (int i = 0; i < frame.length; i++) f.write(frame[i] ^ mask[i % 4]);
          out.write(f.toByteArray()); out.flush();
        }
      } catch (Exception e) {
        if (alive && running) broadcast("Mic sound error: " + e.getMessage());
      } finally {
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception ignored) {}
        shutdown();
      }
    }
  }
  void broadcast(String msg) {
    lastStatus = msg;
    Intent i = new Intent(ACTION_STATUS);
    i.setPackage(getPackageName());
    i.putExtra("msg", msg);
    sendBroadcast(i);
  }

  synchronized void stopAll(String msg) {
    boolean was = running;
    running = false;
    try { if (screenSender != null) screenSender.shutdown(); } catch (Exception ignored) {}
    try { if (camSender != null) camSender.shutdown(); } catch (Exception ignored) {}
    try { if (audioSender != null) audioSender.shutdown(); } catch (Exception ignored) {}
    try { if (vdisplay != null) vdisplay.release(); } catch (Exception ignored) {}
    try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
    try { if (camSession != null) camSession.close(); } catch (Exception ignored) {}
    try { if (camDevice != null) camDevice.close(); } catch (Exception ignored) {}
    try { if (screenReader != null) screenReader.close(); } catch (Exception ignored) {}
    try { if (camReader != null) camReader.close(); } catch (Exception ignored) {}
    try { if (camThread != null) camThread.quitSafely(); } catch (Exception ignored) {}
    try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception ignored) {}
    vdisplay = null; projection = null; camDevice = null; camSession = null;
    if (was || msg != null) broadcast(msg);
    try { stopForeground(true); } catch (Exception ignored) {}
  }

  public void onDestroy() { stopAll(null); super.onDestroy(); }
}
