package com.buddy.phonefeed;
import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;

public class MainActivity extends Activity {
  static final String DEF_SERVER = "http://100.x.x.x:8899";
  static final String DEF_TOKEN = "CHANGE_ME";
  EditText server, token;
  CheckBox screenBox, cameraBox, micBox, muteBox; SeekBar gainBar;
  RadioButton frontBtn, backBtn;
  Button startBtn;
  TextView status;
  boolean awaitingConsent = false;

  BroadcastReceiver receiver = new BroadcastReceiver() {
    public void onReceive(Context c, Intent i) {
      String m = i.getStringExtra("msg");
      if (m != null) status.setText(m);
      refreshButton();
    }
  };

  protected void onCreate(Bundle b) {
    super.onCreate(b);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.BLACK);
    root.setPadding(36, 36, 36, 36);

    TextView title = new TextView(this);
    title.setText("Phone Feed → PC");
    title.setTextColor(Color.WHITE); title.setTextSize(26);
    root.addView(title);

    TextView note = new TextView(this);
    note.setText("Sends your phone screen and/or camera live to your PC over Tailscale only. "
        + "Nothing streams until you tap Start and approve the Android screen-capture prompt. "
        + "Stop here or from the notification any time.");
    note.setTextColor(Color.LTGRAY); note.setPadding(0, 12, 0, 20);
    root.addView(note);

    SharedPreferences p = getPreferences(0);
    server = field("PC server (Tailscale)", p.getString("server", DEF_SERVER));
    token = field("Token", p.getString("token", DEF_TOKEN));
    root.addView(label("PC server")); root.addView(server);
    root.addView(label("Token")); root.addView(token);

    screenBox = check("Send screen", p.getBoolean("screen", true));
    cameraBox = check("Send camera", p.getBoolean("camera", true));
    root.addView(screenBox); root.addView(cameraBox);
    micBox = check("Send microphone (sound to PC)", p.getBoolean("mic", true));
    muteBox = check("Mute mic", p.getBoolean("muted", false));
    root.addView(micBox); root.addView(muteBox);
    TextView gainLbl = label("Mic volume / gain"); root.addView(gainLbl);
    gainBar = new SeekBar(this); gainBar.setMax(200);
    gainBar.setProgress(p.getInt("gain", 100)); root.addView(gainBar);
    muteBox.setOnCheckedChangeListener((v,on)->{ CaptureService.muted=on; savePrefs(); });
    gainBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
      public void onProgressChanged(SeekBar b,int v,boolean u){ CaptureService.gain=v/100f; }
      public void onStartTrackingTouch(SeekBar b){}
      public void onStopTrackingTouch(SeekBar b){ savePrefs(); } });

    RadioGroup rg = new RadioGroup(this);
    rg.setOrientation(LinearLayout.HORIZONTAL);
    frontBtn = radio("Front camera"); backBtn = radio("Back camera");
    rg.addView(frontBtn); rg.addView(backBtn);
    if (p.getBoolean("front", true)) frontBtn.setChecked(true); else backBtn.setChecked(true);
    root.addView(rg);

    startBtn = new Button(this);
    startBtn.setTextSize(20);
    root.addView(startBtn, new LinearLayout.LayoutParams(-1, -2));
    startBtn.setOnClickListener(v -> {
      if (CaptureService.running) stopStreaming(); else beginStart();
    });

    status = new TextView(this);
    status.setTextColor(Color.YELLOW); status.setPadding(0, 20, 0, 0);
    status.setText("Tailscale Connected on phone + PC viewer running, then Start.");
    root.addView(status);
    setContentView(root);
    refreshButton();
  }

  EditText field(String hint, String val) {
    EditText e = new EditText(this);
    e.setHint(hint); e.setText(val); e.setSingleLine(true);
    e.setTextColor(Color.WHITE); e.setHintTextColor(Color.GRAY);
    return e;
  }
  TextView label(String s) {
    TextView t = new TextView(this); t.setText(s); t.setTextColor(Color.LTGRAY);
    t.setPadding(0, 14, 0, 0); return t;
  }
  CheckBox check(String s, boolean on) {
    CheckBox c = new CheckBox(this); c.setText(s); c.setChecked(on);
    c.setTextColor(Color.WHITE); c.setTextSize(18); return c;
  }
  RadioButton radio(String s) {
    RadioButton r = new RadioButton(this); r.setText(s); r.setTextColor(Color.WHITE);
    r.setTextSize(16); return r;
  }
  void refreshButton() {
    startBtn.setText(CaptureService.running ? "■  STOP STREAMING" : "▶  START STREAMING");
  }
  protected void onResume() {
    super.onResume();
    IntentFilter f = new IntentFilter(CaptureService.ACTION_STATUS);
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, RECEIVER_NOT_EXPORTED);
    else registerReceiver(receiver, f);
    if (CaptureService.lastStatus != null) status.setText(CaptureService.lastStatus);
    refreshButton();
  }
  protected void onPause() {
    super.onPause();
    try { unregisterReceiver(receiver); } catch (Exception ignored) {}
  }

  void savePrefs() {
    getPreferences(0).edit()
      .putString("server", server.getText().toString().trim())
      .putString("token", token.getText().toString().trim())
      .putBoolean("screen", screenBox.isChecked())
      .putBoolean("camera", cameraBox.isChecked())
      .putBoolean("front", frontBtn.isChecked())
      .putBoolean("mic", micBox.isChecked()).putBoolean("muted", muteBox.isChecked())
      .putInt("gain", gainBar.getProgress()).apply();
  }

  void beginStart() {
    savePrefs();
    if (!screenBox.isChecked() && !cameraBox.isChecked() && !micBox.isChecked()) {
      status.setText("Pick screen, camera, mic, or a combo."); return;
    }
    ArrayList<String> need = new ArrayList<>();
    if (cameraBox.isChecked() && checkSelfPermission(Manifest.permission.CAMERA)
        != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA);
    if (micBox.isChecked() && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO);
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.POST_NOTIFICATIONS);
    if (!need.isEmpty()) {
      status.setText("Grant permission, then tap Start again.");
      requestPermissions(need.toArray(new String[0]), 2001);
      return;
    }
    if (screenBox.isChecked()) {
      MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
      awaitingConsent = true;
      status.setText("Approve the screen-capture prompt to start…");
      startActivityForResult(mpm.createScreenCaptureIntent(), 1001);
    } else {
      startServiceNow(Activity.RESULT_CANCELED, null);
    }
  }

  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != 1001) return;
    awaitingConsent = false;
    if (res != Activity.RESULT_OK || data == null) {
      status.setText("Screen capture denied — nothing is streaming.");
      return;
    }
    startServiceNow(res, data);
  }

  void startServiceNow(int resultCode, Intent data) {
    Intent i = new Intent(this, CaptureService.class);
    i.setAction(CaptureService.ACTION_START);
    i.putExtra("server", server.getText().toString().trim());
    i.putExtra("token", token.getText().toString().trim());
    i.putExtra("screen", screenBox.isChecked());
    i.putExtra("camera", cameraBox.isChecked());
    i.putExtra("front", frontBtn.isChecked());
    i.putExtra("mic", micBox.isChecked());
    i.putExtra("muted", muteBox.isChecked());
    i.putExtra("gain", gainBar.getProgress() / 100f);
    i.putExtra("resultCode", resultCode);
    if (data != null) i.putExtra("data", data);
    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    status.setText("Starting… check the PC viewer.");
    startBtn.postDelayed(this::refreshButton, 600);
  }

  void stopStreaming() {
    Intent i = new Intent(this, CaptureService.class);
    i.setAction(CaptureService.ACTION_STOP);
    startService(i);
    status.setText("Stopped.");
    startBtn.postDelayed(this::refreshButton, 400);
  }
}
