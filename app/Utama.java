package id.karaoke.mixerke;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.widget.ScrollView;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class Utama extends Activity {
  static final String K = "/data/adb/karaoke";
  static final String STATUS = "if pidof mixer >/dev/null; then echo 'MIXER JALAN'; else echo 'MIXER MATI'; fi; tail -n 4 " + K + "/log.txt 2>/dev/null; "
    + "if pidof mixer >/dev/null; then cat " + K + "/antre.txt 2>/dev/null; fi";
  static final int REQ_MEDIA = 101;

  Fader balik, mik, media, monitor, stream;
  Process shell;
  TextView status;
  Button btnPower, cek, btnMedia, btnEfek;
  boolean mixerJalan = false;
  volatile int compVal = 40, echoLvlVal = 55, echoMsVal = 75, micStereo = 0;
  Dialog dialogEfek;
  SharedPreferences simpan;
  volatile boolean jalanMeter = true;
  volatile boolean ledAktif = true;
  long tap1 = 0, tap2 = 0;
  TextView headerApp;

  /* USB virtual: tahan teks MIXERKE 4 detik */
  boolean usbAktif = false, usbSibuk = false, tahanJadi = false, kedipPower = false;
  boolean mixerHidup = false;
  static Utama ini;

  static android.content.SharedPreferences prefsNotif(Context c) {
    return c.getSharedPreferences("mixerke_prefs", MODE_PRIVATE);
  }

  /* tombol notifikasi: op 0 = mute, 1 = kurang, 2 = tambah */
  void dariNotif(int ch, int op) {
    Fader[] semua = {balik, mik, media, monitor, stream};
    Fader f = semua[ch];
    if (op == 0) {
      f.bisu = !f.bisu;
      simpan.edit().putBoolean("bisu_" + f.judul, f.bisu).apply();
      warnaBisu(f.tombolBisu, f.bisu);
    } else {
      f.nilai = Math.max(0, Math.min(200, f.nilai + (op == 2 ? 5 : -5)));
      f.invalidate();
    }
    kirim();
  }

  /* tombol Kembali tidak menutup aplikasi, supaya tombol notifikasi tetap bekerja */
  public void onBackPressed() { moveTaskToBack(true); }

  /* State Pemutar Media Internal */
  Dialog dialogMedia;
  TextView txtJudulMedia, txtWaktuMedia;
  SeekBar seekMedia;
  Button btnPlayPause, btnLoop;
  SurfaceView surfaceVideo;
  volatile Surface videoSurface = null;
  Uri mediaUri = null;
  String namaFileMedia = "Belum ada file dipilih";
  volatile boolean mediaPlaying = false;
  volatile long durasiUs = 0;
  volatile long posisiUs = 0;
  volatile long seekTargetUs = -1;
  volatile int generasiPlay = 0;
  volatile boolean sedangGeserSeek = false;

  public void onCreate(Bundle b) {
    super.onCreate(b);
    ini = this;
    Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
      public void uncaughtException(Thread t, final Throwable e) {
        runOnUiThread(new Runnable() {
          public void run() { if (status != null) status.setText("ERR: " + e.toString()); }
        });
      }
    });
    if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 100);
    }
    simpan = getSharedPreferences("mixerke_prefs", MODE_PRIVATE);
    compVal = simpan.getInt("comp", 40);
    echoLvlVal = simpan.getInt("echo_lvl", 55);
    echoMsVal = simpan.getInt("echo_ms", 75);
    micStereo = simpan.getInt("mic_stereo", 0);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(0xff121212);
    root.setPadding(32, 24, 32, 32);

    LinearLayout topBar = new LinearLayout(this);
    topBar.setGravity(Gravity.CENTER_VERTICAL);
    topBar.setPadding(4, 0, 4, 16);

    headerApp = new TextView(this);
    headerApp.setText("MIXERKE");
    headerApp.setTextSize(20);
    headerApp.setTextColor(0xff777777);
    headerApp.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    headerApp.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        long now = System.currentTimeMillis();
        if (now - tap1 < 800) {
          tap1 = 0; tap2 = 0;
          ledAktif = !ledAktif;
          headerApp.setText("MIXERKE");
          if (!ledAktif) {
            balik.setLed(0); mik.setLed(0); media.setLed(0); monitor.setLed(0); stream.setLed(0);
          }
          kirim();
        } else {
          tap1 = tap2;
          tap2 = now;
        }
      }
    });
    for (int i = 0; i < 16; i++) Eq.gain[i] = simpan.getInt("eq" + i, 0);
    Eq.on = simpan.getBoolean("eq_on", true);
    modeLoop = simpan.getInt("mode_loop", 0);
    headerApp.setOnTouchListener(new View.OnTouchListener() {
      float x0; boolean geser;
      final Runnable tahan = new Runnable() {
        public void run() {
          tahanJadi = true;
          headerApp.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
          ubahUsb();
        }
      };
      public boolean onTouch(View v, MotionEvent e) {
        float dx = e.getRawX() - x0;
        float batas = ((View) v.getParent()).getWidth() - headerApp.getPaint().measureText(headerApp.getText().toString());
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) { x0 = e.getRawX(); geser = false; tahanJadi = false; v.postDelayed(tahan, 4000); }
        else if (a == MotionEvent.ACTION_MOVE) {
          if (Math.abs(dx) > 24 && !tahanJadi) { geser = true; v.removeCallbacks(tahan); }
          if (geser) v.setTranslationX(Math.max(0, Math.min(batas, dx)));
        } else {
          v.setTranslationX(0);
          v.removeCallbacks(tahan);
          if (a == MotionEvent.ACTION_UP && !tahanJadi) {
            if (!geser) v.performClick();
            else if (dx >= batas * 0.85f) bukaEq();
          }
        }
        return true;
      }
    });
    topBar.addView(headerApp, new LinearLayout.LayoutParams(0, -2, 1));

    final TextView txtOnline = new TextView(this);
    txtOnline.setText("\u25c0 OFFLINE");
    txtOnline.setTextSize(15);
    txtOnline.setTextColor(0xff999999);
    txtOnline.setPadding(24, 20, 24, 20);
    txtOnline.setOnTouchListener(new View.OnTouchListener() {
      float x0;
      public boolean onTouch(View v, MotionEvent e) {
        float batas = v.getLeft() * 0.7f;
        float dx = e.getRawX() - x0;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) x0 = e.getRawX();
        else if (a == MotionEvent.ACTION_MOVE) v.setTranslationX(Math.min(0, Math.max(-v.getLeft(), dx)));
        else {
          v.setTranslationX(0);
          if (a == MotionEvent.ACTION_UP && dx <= -batas && mixerHidup) jalankanUsb(true, v);
        }
        return true;
      }
    });
    topBar.addView(txtOnline);
    pantauOnline(txtOnline);

    btnPower = new Button(this);
    btnPower.setText("START");
    btnPower.setTextColor(0xffffffff);
    btnPower.setBackgroundColor(0xff00a884);
    btnPower.setPadding(36, 12, 36, 12);
    topBar.addView(btnPower);
    root.addView(topBar);

    LinearLayout barisInput = new LinearLayout(this);
    balik = new Fader(this, "BALIK", simpan.getInt("balik", 60), 0xff00a884);
    mik   = new Fader(this, "MIC",   simpan.getInt("mik", 100),  0xff00a884);
    media = new Fader(this, "MEDIA", simpan.getInt("media", 80), 0xff00a884);
    barisInput.addView(kolom(balik), new LinearLayout.LayoutParams(0, -1, 1));
    barisInput.addView(kolom(mik),   new LinearLayout.LayoutParams(0, -1, 1));
    barisInput.addView(kolom(media), new LinearLayout.LayoutParams(0, -1, 1));
    root.addView(barisInput, new LinearLayout.LayoutParams(-1, 0, 1.1f));

    LinearLayout barisMaster = new LinearLayout(this);
    monitor = new Fader(this, "MONITOR", simpan.getInt("monitor", 100), 0xff2979ff);
    stream  = new Fader(this, "STREAM",  simpan.getInt("stream", 100),  0xffff5252);
    barisMaster.addView(kolom(monitor), new LinearLayout.LayoutParams(0, -1, 1));
    barisMaster.addView(kolom(stream),  new LinearLayout.LayoutParams(0, -1, 1));
    root.addView(barisMaster, new LinearLayout.LayoutParams(-1, 0, 1.0f));

    LinearLayout barisTombol = new LinearLayout(this);
    cek      = tombol(barisTombol, "STATUS");
    btnMedia = tombol(barisTombol, "MEDIA");
    btnEfek  = tombol(barisTombol, "EFEK");
    root.addView(barisTombol, new LinearLayout.LayoutParams(-1, -2));

    status = new TextView(this);
    status.setTextSize(13);
    status.setTextColor(0xffcccccc);
    status.setPadding(8, 12, 8, 0);
    status.setTextIsSelectable(true);              /* tahan teks untuk blok & salin */
    status.setMaxLines(8);                         /* log panjang bisa digulung */
    root.addView(status);

    setContentView(root);

    final LinearLayout boxKonfirm = new LinearLayout(this);
    boxKonfirm.setOrientation(LinearLayout.HORIZONTAL);
    boxKonfirm.setBackgroundColor(0xff2c2c2c);
    boxKonfirm.setPadding(20, 14, 20, 14);
    boxKonfirm.setGravity(Gravity.CENTER_VERTICAL);
    boxKonfirm.setVisibility(View.GONE);

    final TextView txtKonfirm = new TextView(this);
    txtKonfirm.setTextColor(0xffffffff);
    txtKonfirm.setTextSize(14);
    boxKonfirm.addView(txtKonfirm, new LinearLayout.LayoutParams(0, -2, 1));

    Button btnYa = new Button(this);
    btnYa.setText("YA");
    btnYa.setBackgroundColor(0xff00a884);
    btnYa.setTextColor(0xffffffff);
    boxKonfirm.addView(btnYa);

    Button btnBatal = new Button(this);
    btnBatal.setText("BATAL");
    boxKonfirm.addView(btnBatal);
    root.addView(boxKonfirm, 1);

    btnPower.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        txtKonfirm.setText(!mixerJalan ? "Nyalakan MIXERKE?" : "Matikan MIXERKE?");
        boxKonfirm.setVisibility(View.VISIBLE);
      }
    });

    /* tahan STOP 5 detik: panel saklar speaker, earphone, jack (hanya saat mixer jalan) */
    btnPower.setOnTouchListener(new View.OnTouchListener() {
      boolean sudah = false;
      final Runnable lama = new Runnable() {
        public void run() { sudah = true; bukaSaklar(); }
      };
      public boolean onTouch(View v, MotionEvent e) {
        int a = e.getAction();
        if (a == MotionEvent.ACTION_DOWN) {
          sudah = false;
          if (mixerJalan) v.postDelayed(lama, 5000);
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
          v.removeCallbacks(lama);
          if (sudah) { v.setPressed(false); return true; }   /* jangan dianggap ketuk */
        }
        return false;
      }
    });

    btnBatal.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { boxKonfirm.setVisibility(View.GONE); }
    });

    btnYa.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        boxKonfirm.setVisibility(View.GONE);
        if (!mixerJalan) {
          kirim();
          kirimEfek();
          String args = balik.keluar() + " " + mik.keluar() + " " + media.keluar() + " " + monitor.keluar() + " " + stream.keluar()
                        + " " + (ledAktif ? 1 : 0) + " " + compVal + " " + echoLvlVal + " " + echoMsVal + " " + micStereo;
          jalankan("setsid sh " + K + "/jalan.sh " + args + " </dev/null > " + K + "/log.txt 2>&1 & P=$!; i=0; "
            + "while [ $i -lt 30 ]; do sleep 1; i=$((i+1)); "
            + "grep -q 'MIXERKE Wet' " + K + "/log.txt && break; kill -0 $P 2>/dev/null || break; done; "
            + "if grep -q 'MIXERKE Wet' " + K + "/log.txt && pidof mixer >/dev/null; then " + STATUS + "; "
            + "else echo 'MIXER MATI'; echo 'Gagal START:'; tail -n 8 " + K + "/log.txt; "
            + "sh " + K + "/stop.sh >/dev/null 2>&1; fi");
        } else {
          hentikanMedia();
          jalankan("sh " + K + "/stop.sh");
        }
      }
    });
    cek.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { jalankan(STATUS); }
    });
    btnMedia.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { bukaOverlayMedia(); }
    });
    btnEfek.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { bukaOverlayEfek(); }
    });

    mulaiPantauLed();
    jalankan(STATUS);
  }

  void kirimEfek() {
    String c = "";
    c += "echo " + (simpan.getBoolean("boost_on", false) ? 1 : 0) + " " + simpan.getInt("boost_kuat", 50) + " > " + K + "/boost.txt\n";
    c += "echo " + simpan.getInt("rev_mode", 0) + " > " + K + "/rev.txt\n";
    c += "echo " + (simpan.getBoolean("gate_on", false) ? 1 : 0) + " " + simpan.getInt("gate_db", -55) + " " + simpan.getInt("gate_hpf", 100) + " " + simpan.getInt("gate_rel", 200) + " > " + K + "/gate.txt\n";
    c += "echo";
    for (int i = 0; i < DBX_KEY.length; i++) c += " " + dbx(i);
    c += " > " + K + "/dbx.txt\n";
    c += "echo";
    for (String k : KOMP) c += " " + simpan.getInt(k, -100000);
    c += " > " + K + "/komp.txt\n";
    try {
      if (shell == null) shell = new ProcessBuilder("su").start();
      shell.getOutputStream().write(c.getBytes());
      shell.getOutputStream().flush();
    } catch (Exception e) {
      shell = null;
      status.setText("Gagal mengatur efek: " + e.getMessage());
    }
  }

  Process prosesOnline;

  /* ONLINE = mixer jalan DAN ada aplikasi yang mengambil suara dari soundcard USB */
  void pantauOnline(final TextView tv) {
    new Thread(new Runnable() {
      public void run() {
        try {
          prosesOnline = new ProcessBuilder("su", "-c",
            "while true; do s=0; if pidof mixer >/dev/null; then for d in /proc/asound/card[0-9]*; do "
            + "[ -e $d/usbid ] && grep -q RUNNING $d/pcm*c/sub*/status 2>/dev/null && s=1; done; fi; "
            + "u=0; [ \"$(cat /config/usb_gadget/g1/UDC)\" = dummy_udc.0 ] && grep -q UAC2Gadget /proc/asound/cards && u=1; "
            + "m=0; pidof mixer >/dev/null && m=1; "
            + "echo $s $u $m || exit; sleep 1; done").start();
          java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(prosesOnline.getInputStream()));
          String baris;
          while ((baris = r.readLine()) != null) {
            final String[] k = baris.trim().split(" ");
            if (k.length < 3) continue;
            final boolean on = k[0].equals("1");
            runOnUiThread(new Runnable() {
              public void run() {
                tv.setText(on ? "\u25c0 ONLINE" : "\u25c0 OFFLINE");
                tv.setTextColor(on ? 0xff00e676 : 0xff999999);
                if (LayananMixer.online != on) { LayananMixer.online = on; LayananMixer.perbarui(); }
                tampilUsb(k[1].equals("1"), k[2].equals("1"));
              }
            });
          }
        } catch (Exception ignored) {}
      }
    }).start();
  }

  static android.view.animation.Animation kedip(int ms) {
    android.view.animation.AlphaAnimation a = new android.view.animation.AlphaAnimation(1f, 0.25f);
    a.setDuration(ms);
    a.setRepeatMode(android.view.animation.Animation.REVERSE);
    a.setRepeatCount(android.view.animation.Animation.INFINITE);
    return a;
  }

  /* warna judul = keadaan asli USB; tombol mixer berkedip lambat kalau mixer jalan tanpa USB */
  void tampilUsb(boolean usb, boolean mixer) {
    usbAktif = usb;
    mixerHidup = mixer;
    headerApp.setTextColor(usb ? 0xffffffff : 0xff777777);
    boolean perlu = mixer && !usb;
    if (perlu != kedipPower) {
      kedipPower = perlu;
      if (perlu) btnPower.startAnimation(kedip(500)); else btnPower.clearAnimation();
    }
  }

  void ubahUsb() {
    jalankanUsb(!usbAktif, headerApp);
  }

  void jalankanUsb(boolean nyala, final View kedipan) {
    if (usbSibuk || !btnPower.isEnabled()) return;
    usbSibuk = true;
    aktif(false);
    status.setText(nyala ? "Menyalakan USB..." : "Mematikan USB...");
    kedipan.startAnimation(kedip(300));
    final String perintah = nyala ? "sh /data/adb/uac2-virtual/start.sh" : "sh /data/adb/uac2-virtual/stop.sh";
    new Thread(new Runnable() {
      public void run() {
        final StringBuilder hasil = new StringBuilder();
        try {
          Process p = new ProcessBuilder("su", "-c", perintah).redirectErrorStream(true).start();
          BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
          String baris;
          while ((baris = r.readLine()) != null) hasil.append(baris).append('\n');
          p.waitFor();
        } catch (Exception e) {
          hasil.append("Gagal: ").append(e.getMessage());
        }
        runOnUiThread(new Runnable() {
          public void run() {
            kedipan.clearAnimation();
            status.setText(hasil.toString());
            aktif(true);
            usbSibuk = false;
          }
        });
      }
    }).start();
  }

  void bukaEq() {
    final int[] gain = Eq.gain;
    final String kunci = "eq";
    final boolean nyala = Eq.on;
    final Dialog d = new Dialog(this);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackgroundColor(0xff1e1e1e);
    box.setPadding(24, 24, 24, 24);
    LinearLayout atas = new LinearLayout(this);
    final Button bOn = tombol(atas, "EQ MEDIA" + (nyala ? ": ON" : ": OFF"));
    Button bFlat = tombol(atas, "FLAT");
    Button bTutup = tombol(atas, "TUTUP");
    box.addView(atas);
    final SeekBar[] sb = new SeekBar[16];
    for (int i = 0; i < 16; i++) {
      final int n = i;
      LinearLayout baris = new LinearLayout(this);
      baris.setGravity(Gravity.CENTER_VERTICAL);
      baris.setPadding(0, 10, 0, 10);
      final String nama = Eq.F[i] >= 1000 ? (Eq.F[i] / 1000) + "k" : (Eq.F[i] + "").replace(".0", "");
      final TextView tv = new TextView(this);
      tv.setTextColor(0xffffffff);
      tv.setText(nama.replace(".0k", "k") + "  " + gain[i] + " dB");
      baris.addView(tv, new LinearLayout.LayoutParams(220, -2));
      sb[i] = new SeekBar(this);
      sb[i].setMax(24);
      sb[i].setProgress(gain[i] + 12);
      sb[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
        public void onProgressChanged(SeekBar s, int v, boolean user) {
          gain[n] = v - 12;
          tv.setText(nama.replace(".0k", "k") + "  " + gain[n] + " dB");
          simpan.edit().putInt(kunci + n, gain[n]).apply();
          Eq.versi++;
        }
        public void onStartTrackingTouch(SeekBar s) {}
        public void onStopTrackingTouch(SeekBar s) {}
      });
      baris.addView(sb[i], new LinearLayout.LayoutParams(0, -2, 1));
      box.addView(baris);
    }
    bOn.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        Eq.on = !Eq.on;
        boolean s = Eq.on;
        bOn.setText("EQ MEDIA" + (s ? ": ON" : ": OFF"));
        simpan.edit().putBoolean(kunci + "_on", s).apply();
      }
    });
    bFlat.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { for (SeekBar s : sb) s.setProgress(12); }
    });
    bTutup.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { d.dismiss(); }
    });
    ScrollView sv = new ScrollView(this);
    sv.addView(box);
    d.setContentView(sv);
    d.getWindow().setLayout(-1, -2);
    d.show();
  }

  String daftar() { return simpan.getString("daftar", ""); }

  /* urutan daftar tetap: lagu baru masuk paling bawah */
  void catat(Uri u, String nama) {
    java.util.ArrayList<String> l = isiDaftar();
    for (String b : l) if (b.startsWith(u.toString() + "\t")) return;
    l.add(u.toString() + "\t" + nama.replace('\t', ' ').replace('\n', ' '));
    while (l.size() > 50) l.remove(0);
    simpanDaftar(l);
  }

  java.util.ArrayList<String> isiDaftar() {
    java.util.ArrayList<String> l = new java.util.ArrayList<String>();
    for (String b : daftar().split("\n")) if (b.length() > 0) l.add(b);
    return l;
  }

  void simpanDaftar(java.util.ArrayList<String> l) {
    StringBuilder h = new StringBuilder();
    for (String b : l) h.append(b).append('\n');
    simpan.edit().putString("daftar", h.toString()).apply();
  }

  void putarBaris(String b) {
    int t = b.indexOf('\t');
    putar(Uri.parse(b.substring(0, t)), b.substring(t + 1));
  }

  /* arah: 1 = next, -1 = prev; acak = pilih lagu lain secara random */
  void pindahLagu(int arah, boolean acak) {
    java.util.ArrayList<String> l = isiDaftar();
    int n = l.size();
    if (n == 0) { hentikanMedia(); return; }
    int kini = -1;
    for (int i = 0; i < n; i++) if (mediaUri != null && l.get(i).startsWith(mediaUri.toString() + "\t")) kini = i;
    int t;
    if (acak && n > 1) {
      java.util.Random r = new java.util.Random();
      do { t = r.nextInt(n); } while (t == kini);
    } else if (kini < 0) t = 0;
    else t = (kini + arah + n) % n;
    putarBaris(l.get(t));
  }

  static final String[] NAMA_LOOP = {"LOOP OFF", "LOOP 1", "LOOP ALL", "LOOP R"};
  volatile int modeLoop = 0;

  void bukaDaftar() {
    final Dialog d = new Dialog(this);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackgroundColor(0xff1e1e1e);
    box.setPadding(24, 24, 24, 24);
    LinearLayout atas = new LinearLayout(this);
    Button bHapus = tombol(atas, "HAPUS SEMUA");
    Button bTutup = tombol(atas, "TUTUP");
    box.addView(atas);
    final LinearLayout isi = new LinearLayout(this);
    isi.setOrientation(LinearLayout.VERTICAL);
    ScrollView sv = new ScrollView(this);
    sv.addView(isi);
    box.addView(sv);
    bHapus.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        new AlertDialog.Builder(Utama.this).setMessage("Hapus semua lagu dari daftar?")
          .setPositiveButton("HAPUS", new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface x, int i) { simpan.edit().remove("daftar").apply(); isiBarisDaftar(isi, d); }
          })
          .setNegativeButton("BATAL", null).show();
      }
    });
    bTutup.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { d.dismiss(); }
    });
    isiBarisDaftar(isi, d);
    d.setContentView(box);
    if (d.getWindow() != null) d.getWindow().setLayout(-1, -2);
    d.show();
  }

  void isiBarisDaftar(final LinearLayout isi, final Dialog d) {
    isi.removeAllViews();
    final java.util.ArrayList<String> l = isiDaftar();
    if (l.isEmpty()) {
      TextView tv = new TextView(this);
      tv.setText("Daftar lagu masih kosong");
      tv.setTextColor(0xffaaaaaa);
      tv.setPadding(12, 24, 12, 24);
      isi.addView(tv);
    }
    for (int i = 0; i < l.size(); i++) {
      final int n = i;
      final String b = l.get(i);
      LinearLayout baris = new LinearLayout(this);
      baris.setGravity(Gravity.CENTER_VERTICAL);
      TextView tv = new TextView(this);
      tv.setText((i + 1) + ". " + b.substring(b.indexOf('\t') + 1));
      tv.setTextColor(mediaUri != null && b.startsWith(mediaUri.toString() + "\t") ? 0xff00e676 : 0xffffffff);
      tv.setPadding(8, 24, 8, 24);
      tv.setOnClickListener(new View.OnClickListener() {
        public void onClick(View v) { putarBaris(b); d.dismiss(); }
      });
      baris.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
      String[] tanda = {"\u25b2", "\u25bc", "\u2715"};
      for (int k = 0; k < 3; k++) {
        final int aksi = k;
        Button bt = new Button(this);
        bt.setText(tanda[k]);
        bt.setMinWidth(0);
        bt.setMinimumWidth(0);
        bt.setPadding(0, 0, 0, 0);
        bt.setOnClickListener(new View.OnClickListener() {
          public void onClick(View v) {
            if (aksi == 2) l.remove(n);
            else {
              int t = n + (aksi == 0 ? -1 : 1);
              if (t < 0 || t >= l.size()) return;
              java.util.Collections.swap(l, n, t);
            }
            simpanDaftar(l);
            isiBarisDaftar(isi, d);
          }
        });
        baris.addView(bt, new LinearLayout.LayoutParams((int) (40 * getResources().getDisplayMetrics().density), -2));
      }
      isi.addView(baris);
    }
  }

  void putar(Uri u, String nama) {
    mediaUri = u;
    namaFileMedia = nama;
    if (txtJudulMedia != null) txtJudulMedia.setText(nama);
    posisiUs = 0;
    durasiUs = 0;
    seekTargetUs = -1;
    mediaPlaying = true;
    if (btnPlayPause != null) btnPlayPause.setText("PAUSE");
    catat(u, nama);
    mulaiThreadMedia();
    LayananMixer.perbarui();
  }

  /* kompresor rinci: nilai x10; yang belum disentuh mengikuti setelan lama (compVal) */
  static final String[] KOMP = {"komp_on", "komp_thr", "komp_rasio", "komp_makeup", "komp_att", "komp_rel"};

  int komp(int i) {
    int c = compVal;
    int[] a = {c > 0 ? 1 : 0,
      (int) Math.round(200 * Math.log10((22000 - c * 150) / 32767.0)),
      (int) Math.round(10 + c / 2.0),
      (int) Math.round(200 * Math.log10(1 + c * 0.0085)),
      1, 140};
    return simpan.getInt(KOMP[i], a[i]);
  }

  /* ===== Halaman kompresor DBX. Urutan HARUS sama dengan enum di src/dbx.h. Nilai disimpan x100. ===== */
  static final String[] DBX_KEY = {"x_byp", "x_in", "x_sk_on", "x_sk_ratio", "x_sk_pivot", "x_sk_smooth", "x_sk_floor", "x_sk_maxb",
    "x_c_on", "x_thr", "x_ratio", "x_att", "x_rel", "x_knee", "x_makeup", "x_lim_on", "x_ceil", "x_out", "x_link",
    "x_mb_on", "x_mb_auto", "x_mb_target", "x_mb_amount", "x_mb_sib", "x_mb_low", "x_mb_high", "x_mb_noise",
    "x_mb_thr", "x_mb_ratio", "x_mb_att", "x_mb_rel", "x_mb_knee", "x_mb_makeup"};
  static final float[] DBX_AWAL = {0, 0, 0, 2.7f, -6, 60, -75, 18, 0, -20, 4, 10, 200, 6, 0, 0, -1, 0, 1,
    0, 1, -18, 50, 50, 200, 4500, -50, -20, 4, 10, 200, 6, 0};
  Dialog dialogDbx;
  TextView tvMeterDbx, tvSkalaDbx, tvAutoDbx, tvStatusMb;
  Process prosesDbx;
  FaderDbx faderThrMb;
  final java.util.ArrayList<View> mbUmum = new java.util.ArrayList<View>();
  final java.util.ArrayList<View> mbOtomatis = new java.util.ArrayList<View>();

  int dbx(int i) { return simpan.getInt(DBX_KEY[i], Math.round(DBX_AWAL[i] * 100)); }
  int cariDbx(String k) { for (int i = 0; i < DBX_KEY.length; i++) if (DBX_KEY[i].equals(k)) return i; return 0; }

  /* satu fader: nama, batas, skala log, satuan, angka di belakang koma; disimpan sebagai int x skala */
  class FaderDbx {
    final String nama, kunci, satuan; final float lo, hi, skala; final boolean log, bisaSenyap; final int koma;
    float nilai;
    final TextView tv; final SeekBar sb;

    FaderDbx(LinearLayout box, java.util.ArrayList<View> kelompok, String nama, String kunci, float awal,
             float skala, float lo, float hi, boolean log, String satuan, int koma, boolean bisaSenyap) {
      this.nama = nama; this.kunci = kunci; this.skala = skala; this.lo = lo; this.hi = hi; this.log = log;
      this.satuan = satuan; this.koma = koma; this.bisaSenyap = bisaSenyap;
      nilai = simpan.getInt(kunci, Math.round(awal * skala)) / skala;
      LinearLayout kepala = new LinearLayout(Utama.this);
      kepala.setGravity(Gravity.CENTER_VERTICAL);
      kepala.setPadding(0, 20, 0, 0);
      tv = new TextView(Utama.this);
      tv.setTextColor(0xffffffff);
      tv.setTextSize(14);
      kepala.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
      for (int k = 0; k < 2; k++) {
        final int arah = k == 0 ? -1 : 1;
        Button b = new Button(Utama.this);
        b.setText(k == 0 ? "-" : "+");
        b.setOnClickListener(new View.OnClickListener() {
          public void onClick(View v) { sentuh(); geserSatu(arah); }
        });
        kepala.addView(b, new LinearLayout.LayoutParams(110, -2));
      }
      box.addView(kepala);
      sb = new SeekBar(Utama.this);
      sb.setMax(1000);
      box.addView(sb);
      if (kelompok != null) { kelompok.add(kepala); kelompok.add(sb); }
      tampil();
      sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
        public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) pakai(dariPosisi(p)); }
        public void onStartTrackingTouch(SeekBar s) { sentuh(); }
        public void onStopTrackingTouch(SeekBar s) {}
      });
    }

    float dariPosisi(int p) {
      if (bisaSenyap && p == 0) return -90;
      if (log) return (float) (lo * Math.pow(hi / lo, p / 1000.0));
      return lo + (hi - lo) * p / 1000f;
    }

    void tampil() {
      boolean senyap = bisaSenyap && nilai <= -89;
      tv.setText(nama + ": " + (senyap ? "senyap" : String.format(java.util.Locale.US, "%." + koma + "f %s", nilai, satuan)));
      double p = senyap ? 0 : log ? 1000 * Math.log(nilai / lo) / Math.log(hi / lo) : (nilai - lo) * 1000 / (hi - lo);
      sb.setProgress((int) Math.max(0, Math.min(1000, Math.round(p))));
    }

    void pakai(float v) {
      double k = Math.pow(10, koma);
      nilai = (float) (Math.round(v * k) / k);
      simpan.edit().putInt(kunci, Math.round(nilai * skala)).apply();
      tampil();
      kirimEfek();
    }

    void geserSatu(int arah) {
      float langkah = (float) Math.pow(10, -koma);
      float v = nilai <= -89 && bisaSenyap ? lo : nilai + arah * langkah;
      pakai(Math.max(lo, Math.min(hi, v)));
    }

    /* Threshold multiband disentuh saat Auto ON: Auto mati, fader tetap di posisinya */
    void sentuh() {
      if (!kunci.equals("x_mb_thr")) return;
      if (dbx(cariDbx("x_mb_on")) > 0 && dbx(cariDbx("x_mb_auto")) > 0) {
        simpan.edit().putInt("x_mb_auto", 0).putInt(kunci, Math.round(nilai * skala)).apply();
        kirimEfek();
        dialogDbx.dismiss();
        bukaHalamanDbx();
      }
    }
  }

  FaderDbx fd(LinearLayout box, java.util.ArrayList<View> kel, String nama, String kunci, float lo, float hi,
              boolean log, String satuan, int koma) {
    return new FaderDbx(box, kel, nama, kunci, DBX_AWAL[cariDbx(kunci)], 100, lo, hi, log, satuan, koma, false);
  }

  void tombolDbx(LinearLayout box, java.util.ArrayList<View> kel, final String nama, final String kunci,
                 final boolean awal, final boolean bool) {
    final Button b = new Button(this);
    final int nyala = bool ? 0 : 100;
    boolean on = bool ? simpan.getBoolean(kunci, awal) : simpan.getInt(kunci, awal ? nyala : 0) > 0;
    b.setText(nama + (on ? ": ON" : ": OFF"));
    b.setBackgroundColor(on ? 0xff00a884 : 0xff444444);
    b.setTextColor(0xffffffff);
    b.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        boolean baru = !(bool ? simpan.getBoolean(kunci, awal) : simpan.getInt(kunci, awal ? nyala : 0) > 0);
        if (bool) simpan.edit().putBoolean(kunci, baru).apply();
        else simpan.edit().putInt(kunci, baru ? nyala : 0).apply();
        b.setText(nama + (baru ? ": ON" : ": OFF"));
        b.setBackgroundColor(baru ? 0xff00a884 : 0xff444444);
        redupMb();
        kirimEfek();
      }
    });
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(0, 12, 0, 0);
    box.addView(b, lp);
    if (kel != null) kel.add(b);
  }

  TextView teksDbx(LinearLayout box, String teks, int warna, int ukuran) {
    TextView tv = new TextView(this);
    tv.setText(teks);
    tv.setTextColor(warna);
    tv.setTextSize(ukuran);
    tv.setPadding(0, ukuran > 14 ? 32 : 8, 0, 0);
    box.addView(tv);
    return tv;
  }

  void redupMb() {
    boolean mb = dbx(cariDbx("x_mb_on")) > 0, au = dbx(cariDbx("x_mb_auto")) > 0;
    for (View v : mbUmum) v.setAlpha(mb ? 1f : 0.55f);
    for (View v : mbOtomatis) v.setAlpha(mb && au ? 1f : 0.55f);
    if (tvStatusMb != null) tvStatusMb.setText(!mb ? "Multiband OFF: fader di kotak ini tidak dipakai."
      : au ? "Auto ON: threshold mengikuti Auto (sentuh fader Threshold = ambil alih)."
           : "Auto OFF: Target, Kekuatan, Sibilance, Noise floor tidak dipakai (redup).");
  }

  void bukaHalamanDbx() {
    if (dialogDbx != null && dialogDbx.isShowing()) return;
    dialogDbx = new Dialog(this);
    dialogDbx.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(32, 24, 32, 24);
    box.setBackgroundColor(0xff1e1e1e);
    mbUmum.clear();
    mbOtomatis.clear();
    final int hijau = 0xff00e676;
    teksDbx(box, "KOMPRESOR DBX (MIC)", hijau, 17);
    tvMeterDbx = teksDbx(box, "IN -  |  GR -", 0xffffea00, 14);
    tombolDbx(box, null, "BYP (lewati halaman ini)", "x_byp", false, false);
    new FaderDbx(box, null, "Input gain", "x_in", 0, 100, -60, 48, false, "dB", 1, true);

    teksDbx(box, "Gate & high-pass (anti-feedback)", hijau, 15);
    tombolDbx(box, null, "Mode dinamis (high-pass + gate)", "gate_on", false, true);
    new FaderDbx(box, null, "High-pass", "gate_hpf", 100, 1, 40, 300, true, "Hz", 0, false);
    new FaderDbx(box, null, "Gate threshold", "gate_db", -55, 1, -80, -20, false, "dBFS", 0, false);
    new FaderDbx(box, null, "Gate release", "gate_rel", 200, 1, 20, 1000, true, "ms", 0, false);

    teksDbx(box, "Skala vokal (ala dbx)", hijau, 15);
    tombolDbx(box, null, "Skala aktif", "x_sk_on", false, false);
    tvSkalaDbx = teksDbx(box, "Kerja skala: -", 0xffcccccc, 13);
    fd(box, null, "Skala", "x_sk_ratio", 1, 4, false, ": 1", 2);
    fd(box, null, "Titik poros", "x_sk_pivot", -50, -3, false, "dBFS", 1);
    fd(box, null, "Kehalusan pembaca", "x_sk_smooth", 5, 300, true, "ms", 0);
    fd(box, null, "Lantai", "x_sk_floor", -80, -30, false, "dBFS", 0);
    fd(box, null, "Batas angkatan", "x_sk_maxb", 0, 40, false, "dB", 0);

    teksDbx(box, "Compressor", hijau, 15);
    teksDbx(box, "ON = menggantikan kompresor lama di menu EFEK.", 0xffcccccc, 13);
    tombolDbx(box, null, "Compressor aktif", "x_c_on", false, false);
    fd(box, null, "Threshold", "x_thr", -60, 0, false, "dB", 1);
    fd(box, null, "Ratio", "x_ratio", 1, 20, false, ": 1", 1);
    fd(box, null, "Attack", "x_att", 0.1f, 100, true, "ms", 1);
    fd(box, null, "Release", "x_rel", 10, 2000, true, "ms", 0);
    fd(box, null, "Knee (0 = hard)", "x_knee", 0, 24, false, "dB", 1);
    fd(box, null, "Makeup gain", "x_makeup", 0, 24, false, "dB", 1);

    teksDbx(box, "Multiband + Auto (vokal nyanyi)", hijau, 15);
    tvStatusMb = teksDbx(box, "", 0xfff0be46, 13);
    tvAutoDbx = teksDbx(box, "Hasil kerja: -", 0xffcccccc, 13);
    tombolDbx(box, null, "Multiband aktif", "x_mb_on", false, false);
    tombolDbx(box, mbUmum, "Auto (threshold + makeup otomatis)", "x_mb_auto", true, false);
    faderThrMb = fd(box, mbUmum, "Threshold multiband", "x_mb_thr", -60, 0, false, "dB", 1);
    fd(box, mbUmum, "Ratio multiband", "x_mb_ratio", 1, 20, false, ": 1", 1);
    fd(box, mbUmum, "Attack multiband", "x_mb_att", 0.1f, 100, true, "ms", 1);
    fd(box, mbUmum, "Release multiband", "x_mb_rel", 10, 2000, true, "ms", 0);
    fd(box, mbUmum, "Knee multiband (0 = hard)", "x_mb_knee", 0, 24, false, "dB", 1);
    fd(box, mbUmum, "Makeup multiband", "x_mb_makeup", 0, 24, false, "dB", 1);
    fd(box, mbOtomatis, "Target level (RMS)", "x_mb_target", -30, -10, false, "dBFS", 1);
    fd(box, mbOtomatis, "Kekuatan kompresi", "x_mb_amount", 0, 100, false, "%", 0);
    fd(box, mbOtomatis, "Kontrol sibilance (s/sy)", "x_mb_sib", 0, 100, false, "%", 0);
    fd(box, mbUmum, "Crossover rendah", "x_mb_low", 80, 400, true, "Hz", 0);
    fd(box, mbUmum, "Crossover tinggi", "x_mb_high", 2000, 9000, true, "Hz", 0);
    fd(box, mbOtomatis, "Noise floor (diam)", "x_mb_noise", -70, -30, false, "dBFS", 0);

    teksDbx(box, "Limiter", hijau, 15);
    tombolDbx(box, null, "Limiter aktif", "x_lim_on", false, false);
    fd(box, null, "Ceiling", "x_ceil", -12, 0, false, "dBFS", 1);
    new FaderDbx(box, null, "Fader keluaran strip", "x_out", 0, 100, -60, 12, false, "dB", 1, true);
    tombolDbx(box, null, "Link L/R", "x_link", true, false);

    Button awal = new Button(this);
    awal.setText("KEMBALI KE AWAL (SEMUA MATI)");
    awal.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        SharedPreferences.Editor e = simpan.edit();
        for (String k : DBX_KEY) e.remove(k);
        e.remove("gate_on").remove("gate_db").remove("gate_hpf").remove("gate_rel");
        e.apply();
        kirimEfek();
        dialogDbx.dismiss();
        bukaHalamanDbx();
      }
    });
    box.addView(awal);
    Button tutup = new Button(this);
    tutup.setText("TUTUP");
    tutup.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { dialogDbx.dismiss(); }
    });
    box.addView(tutup);
    redupMb();
    ScrollView gulung = new ScrollView(this);
    gulung.addView(box);
    dialogDbx.setContentView(gulung);
    dialogDbx.show();
    if (dialogDbx.getWindow() != null) dialogDbx.getWindow().setLayout(-1, -2);
    pantauDbx(dialogDbx);
  }

  /* meter halaman DBX; berhenti begitu halaman ditutup */
  void pantauDbx(final Dialog d) {
    new Thread(new Runnable() {
      public void run() {
        Process p = null;
        try {
          p = new ProcessBuilder("su", "-c",
            "while true; do cat " + K + "/dbx_meter.txt 2>/dev/null || echo -; sleep 0.2; done").start();
          prosesDbx = p;
          BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
          String baris;
          while (d.isShowing() && (baris = r.readLine()) != null) {
            final String[] a = baris.trim().split("\\s+");
            if (a.length != 7) continue;
            runOnUiThread(new Runnable() {
              public void run() {
                if (!d.isShowing()) return;
                tvMeterDbx.setText("IN " + a[0] + " dBFS  |  GR " + a[1] + " dB");
                tvSkalaDbx.setText("Kerja skala: " + (dbx(cariDbx("x_sk_on")) > 0 ? a[2] + " dB" : "mati"));
                boolean mb = dbx(cariDbx("x_mb_on")) > 0, au = dbx(cariDbx("x_mb_auto")) > 0;
                if (!mb) { tvAutoDbx.setText("Hasil kerja: Multiband OFF"); return; }
                tvAutoDbx.setText((au ? "Auto sekarang" : "Threshold sekarang") + ": rendah " + a[3] + " | tengah " + a[4]
                  + " | tinggi " + a[5] + " dB" + (au ? " | makeup otomatis " + a[6] + " dB" : ""));
                if (au) try {
                  faderThrMb.nilai = Math.max(-60, Math.min(0, Float.parseFloat(a[4])));
                  faderThrMb.tampil();
                } catch (Exception ignored) {}
              }
            });
          }
        } catch (Exception ignored) {
        } finally { if (p != null) p.destroy(); }
      }
    }).start();
  }

  void tombolKomp(LinearLayout box) {
    final Button b = new Button(this);
    b.setText(komp(0) == 1 ? "KOMPRESOR: ON" : "KOMPRESOR: OFF");
    b.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        int baru = komp(0) == 1 ? 0 : 1;
        simpan.edit().putInt(KOMP[0], baru).apply();
        b.setText(baru == 1 ? "KOMPRESOR: ON" : "KOMPRESOR: OFF");
        kirimEfek();
      }
    });
    box.addView(b);
  }

  void geserKomp(LinearLayout box, final String nama, final String sat, final int i, final int min, int max) {
    final TextView tv = new TextView(this);
    tv.setTextColor(0xffffffff);
    tv.setTextSize(14);
    tv.setPadding(0, 24, 0, 6);
    tv.setText(nama + ": " + komp(i) / 10.0 + " " + sat);
    box.addView(tv);
    SeekBar sb = new SeekBar(this);
    sb.setMax(max - min);
    sb.setProgress(komp(i) - min);
    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (!user) return;
        simpan.edit().putInt(KOMP[i], min + p).apply();
        tv.setText(nama + ": " + (min + p) / 10.0 + " " + sat);
        kirimEfek();
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) {}
    });
    box.addView(sb);
  }

  static final String PRESET = "/sdcard/Download/MIXERKE";

  /* baca/tulis file preset lewat root */
  String akar(String perintah, String masukan) throws Exception {
    Process p = new ProcessBuilder("su", "-c", perintah).redirectErrorStream(true).start();
    if (masukan != null) p.getOutputStream().write(masukan.getBytes("UTF-8"));
    p.getOutputStream().close();
    java.io.ByteArrayOutputStream hasil = new java.io.ByteArrayOutputStream();
    byte[] b = new byte[4096];
    int n;
    while ((n = p.getInputStream().read(b)) > 0) hasil.write(b, 0, n);
    if (p.waitFor() != 0) throw new Exception(hasil.toString("UTF-8"));
    return hasil.toString("UTF-8");
  }

  void tanyaPreset(boolean simpanBaru) {
    if (!simpanBaru) { daftarPreset(); return; }
    final android.widget.EditText nama = new android.widget.EditText(this);
    nama.setHint("nama preset");
    nama.setSingleLine(true);
    new AlertDialog.Builder(this).setTitle("SIMPAN PRESET").setView(nama)
      .setPositiveButton("SIMPAN", new DialogInterface.OnClickListener() {
        public void onClick(DialogInterface d, int w) {
          String n = nama.getText().toString().replaceAll("[^A-Za-z0-9 _-]", "").trim();
          if (n.length() == 0) status.setText("Nama preset kosong, tidak disimpan");
          else simpanPreset(n);
        }
      })
      .setNegativeButton("BATAL", null).show();
  }

  void daftarPreset() {
    try {
      String isi = akar("ls " + PRESET + " 2>/dev/null | grep '\\.json$' || true", null).trim();
      if (isi.length() == 0) { status.setText("Belum ada preset di Download/MIXERKE"); return; }
      final String[] file = isi.split("\n");
      String[] nama = new String[file.length];
      for (int i = 0; i < file.length; i++) nama[i] = file[i].replace(".json", "");
      new AlertDialog.Builder(this).setTitle("PANGGIL PRESET")
        .setItems(nama, new DialogInterface.OnClickListener() {
          public void onClick(DialogInterface d, int i) { panggilPreset(file[i]); }
        })
        .setNegativeButton("BATAL", null).show();
    } catch (Exception e) { status.setText("Gagal membaca preset: " + e.getMessage()); }
  }

  void simpanPreset(String nama) {
    try {
      kirim();
      org.json.JSONObject j = new org.json.JSONObject();
      j.put("boost_on", simpan.getBoolean("boost_on", false));
      j.put("boost_kuat", simpan.getInt("boost_kuat", 50));
      j.put("rev_mode", simpan.getInt("rev_mode", 0));
      j.put("gate_on", simpan.getBoolean("gate_on", false));
      j.put("gate_db", simpan.getInt("gate_db", -55));
      j.put("gate_hpf", simpan.getInt("gate_hpf", 100));
      j.put("gate_rel", simpan.getInt("gate_rel", 200));
      for (String k : KOMP) if (simpan.contains(k)) j.put(k, simpan.getInt(k, 0));
      for (int i = 0; i < DBX_KEY.length; i++) j.put(DBX_KEY[i], dbx(i));
      for (int i = 0; i < 16; i++) { j.put("eq" + i, Eq.gain[i]); }
      j.put("eq_on", Eq.on); j.put("led", ledAktif);
      j.put("balik", balik.nilai); j.put("mik", mik.nilai); j.put("media", media.nilai);
      j.put("monitor", monitor.nilai); j.put("stream", stream.nilai);
      j.put("comp", compVal); j.put("echo_lvl", echoLvlVal); j.put("echo_ms", echoMsVal);
      j.put("mic_stereo", micStereo);
      akar("mkdir -p " + PRESET + " && cat > '" + PRESET + "/" + nama + ".json'", j.toString(2));
      status.setText("Preset disimpan: Download/MIXERKE/" + nama + ".json");
    } catch (Exception e) { status.setText("Gagal menyimpan preset: " + e.getMessage()); }
  }

  void panggilPreset(String file) {
    try {
      org.json.JSONObject p = new org.json.JSONObject(akar("cat '" + PRESET + "/" + file.replace("'", "") + "'", null));
      SharedPreferences.Editor e = simpan.edit();
      for (String k : KOMP) e.remove(k);
      e.remove("gate_on"); e.remove("gate_db"); e.remove("gate_hpf"); e.remove("gate_rel");  /* preset lama: gate OFF */
      for (String k : DBX_KEY) e.remove(k);       /* preset lama: halaman DBX mati */
      java.util.Iterator<String> it = p.keys();
      while (it.hasNext()) {
        String k = it.next();
        Object v = p.get(k);
        if (v instanceof Integer) e.putInt(k, (Integer) v);
        else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
      }
      if (p.has("dyn14")) e.putInt("rev_mode", p.getInt("dyn14"));  /* preset lama dari v10 */
      for (int i = 0; i < 6; i++) if (p.has("dyn" + i)) e.putInt(KOMP[i], p.getInt("dyn" + i));  /* preset v10 */
      e.apply();
      balik.nilai = p.optInt("balik", 60); mik.nilai = p.optInt("mik", 100); media.nilai = p.optInt("media", 80);
      monitor.nilai = p.optInt("monitor", 100); stream.nilai = p.optInt("stream", 100);
      balik.invalidate(); mik.invalidate(); media.invalidate(); monitor.invalidate(); stream.invalidate();
      compVal = p.optInt("comp", 40); echoLvlVal = p.optInt("echo_lvl", 55); echoMsVal = p.optInt("echo_ms", 75);
      micStereo = p.optInt("mic_stereo", 0);
      for (int i = 0; i < 16; i++) { Eq.gain[i] = p.optInt("eq" + i, 0); }
      Eq.on = p.optBoolean("eq_on", true); Eq.versi++;
      ledAktif = p.optBoolean("led", true);
      headerApp.setText("MIXERKE");
      if (!ledAktif) {
        balik.setLed(0); mik.setLed(0); media.setLed(0); monitor.setLed(0); stream.setLed(0);
      }
      kirim();
      kirimEfek();
      if (dialogEfek != null) dialogEfek.dismiss();
      status.setText("Preset dipanggil: " + file.replace(".json", ""));
    } catch (Exception e) { status.setText("Gagal memanggil preset: " + e.getMessage()); }
  }

  String labelMicMode(int m) {
    if (m == 1) return "MODE MIC: MONO (KANAL KIRI)";
    if (m == 2) return "MODE MIC: STEREO (2 MIC)";
    return "MODE MIC: MONO (KANAL KANAN)";
  }

  void bukaOverlayEfek() {
    if (dialogEfek != null && dialogEfek.isShowing()) return;
    dialogEfek = new Dialog(this);
    dialogEfek.requestWindowFeature(Window.FEATURE_NO_TITLE);
    dialogEfek.setCancelable(true);

    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackgroundColor(0xff1e1e1e);
    box.setPadding(36, 36, 36, 36);

    LinearLayout hdr = new LinearLayout(this);
    hdr.setGravity(Gravity.CENTER_VERTICAL);
    TextView lbl = new TextView(this);
    lbl.setText("EFEK & KOMPRESOR MIC");
    lbl.setTextSize(16);
    lbl.setTextColor(0xff00e676);
    hdr.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));

    Button btnTutup = new Button(this);
    btnTutup.setText("TUTUP (X)");
    btnTutup.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { if (dialogEfek != null) dialogEfek.dismiss(); }
    });
    hdr.addView(btnTutup);
    box.addView(hdr);

    tombolKomp(box);
    geserKomp(box, "Titik mulai menekan", "dB", 1, -300, 0);
    geserKomp(box, "Rasio tekan", ": 1", 2, 10, 100);
    geserKomp(box, "Penguatan tambahan", "dB", 3, 0, 120);
    geserKomp(box, "Attack", "ms", 4, 1, 500);
    geserKomp(box, "Release", "ms", 5, 100, 5000);
    Button btnAwal = new Button(this);
    btnAwal.setText("KOMPRESOR: KEMBALI KE AWAL");
    btnAwal.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        SharedPreferences.Editor e = simpan.edit();
        for (String k : KOMP) e.remove(k);
        e.apply();
        kirimEfek();
        dialogEfek.dismiss();
        bukaOverlayEfek();
      }
    });
    box.addView(btnAwal);
    tambahSliderEfek(box, "REVERB LEVEL", "%", 0, 100, echoLvlVal, 1);
    tambahSliderEfek(box, "ROOM SIZE (RUANG)", "%", 10, 100, echoMsVal, 2);

    final Button btnMicMode = new Button(this);
    btnMicMode.setText(labelMicMode(micStereo));
    btnMicMode.setBackgroundColor(micStereo == 2 ? 0xff2979ff : (micStereo == 1 ? 0xffff9100 : 0xff00a884));
    btnMicMode.setTextColor(0xffffffff);
    LinearLayout.LayoutParams lpSw = new LinearLayout.LayoutParams(-1, -2);
    lpSw.setMargins(0, 28, 0, 8);
    btnMicMode.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        micStereo = (micStereo + 1) % 3;
        btnMicMode.setText(labelMicMode(micStereo));
        btnMicMode.setBackgroundColor(micStereo == 2 ? 0xff2979ff : (micStereo == 1 ? 0xffff9100 : 0xff00a884));
        kirim();
      }
    });
    box.addView(btnMicMode, lpSw);

    LinearLayout barisPreset = new LinearLayout(this);
    tombol(barisPreset, "SIMPAN PRESET").setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { tanyaPreset(true); }
    });
    tombol(barisPreset, "PANGGIL PRESET").setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { tanyaPreset(false); }
    });
    box.addView(barisPreset);
    final String[] mode = {"REVERB: BIASA", "REVERB: ADVANCE (otomatis)", "REVERB: OFF"};
    final Button btnRev = new Button(this);
    btnRev.setText(mode[simpan.getInt("rev_mode", 0) % 3]);
    btnRev.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        int m = (simpan.getInt("rev_mode", 0) + 1) % 3;
        simpan.edit().putInt("rev_mode", m).apply();
        btnRev.setText(mode[m]);
        kirimEfek();
      }
    });
    box.addView(btnRev);

    final Button btnBoost = new Button(this);
    btnBoost.setText(simpan.getBoolean("boost_on", false) ? "BOOST MIC: ON" : "BOOST MIC: OFF");
    btnBoost.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        boolean on = !simpan.getBoolean("boost_on", false);
        simpan.edit().putBoolean("boost_on", on).apply();
        btnBoost.setText(on ? "BOOST MIC: ON" : "BOOST MIC: OFF");
        kirimEfek();
      }
    });
    box.addView(btnBoost);
    final TextView tvKuat = new TextView(this);
    tvKuat.setTextColor(0xffffffff);
    tvKuat.setText("KEKUATAN BOOST: " + simpan.getInt("boost_kuat", 50) + "%");
    box.addView(tvKuat);
    SeekBar sbKuat = new SeekBar(this);
    sbKuat.setMax(100);
    sbKuat.setProgress(simpan.getInt("boost_kuat", 50));
    sbKuat.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        tvKuat.setText("KEKUATAN BOOST: " + p + "%");
        simpan.edit().putInt("boost_kuat", p).apply();
        if (user) kirimEfek();
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) { kirimEfek(); }
    });
    box.addView(sbKuat);

    final Button btnGate = new Button(this);
    btnGate.setText(simpan.getBoolean("gate_on", false) ? "GATE + LOW CUT: ON" : "GATE + LOW CUT: OFF");
    btnGate.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        boolean on = !simpan.getBoolean("gate_on", false);
        simpan.edit().putBoolean("gate_on", on).apply();
        btnGate.setText(on ? "GATE + LOW CUT: ON" : "GATE + LOW CUT: OFF");
        kirimEfek();
      }
    });
    box.addView(btnGate);
    final TextView tvGate = new TextView(this);
    tvGate.setTextColor(0xffffffff);
    tvGate.setText("AMBANG GATE: " + simpan.getInt("gate_db", -55) + " dB");
    box.addView(tvGate);
    SeekBar sbGate = new SeekBar(this);
    sbGate.setMax(60);                                  /* -80 .. -20 dB */
    sbGate.setProgress(simpan.getInt("gate_db", -55) + 80);
    sbGate.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (!user) return;
        simpan.edit().putInt("gate_db", p - 80).apply();
        tvGate.setText("AMBANG GATE: " + (p - 80) + " dB");
        kirimEfek();
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) {}
    });
    box.addView(sbGate);

    ScrollView gulung = new ScrollView(this);
    gulung.addView(box);
    dialogEfek.setContentView(gulung);
    if (dialogEfek.getWindow() != null) dialogEfek.getWindow().setLayout(-1, -2);
    dialogEfek.show();
  }

  void tambahSliderEfek(LinearLayout parent, final String nama, final String sat, final int min, int max, int awal, final int tipe) {
    final TextView tv = new TextView(this);
    tv.setText(nama + ": " + awal + sat);
    tv.setTextColor(0xffffffff);
    tv.setTextSize(14);
    tv.setPadding(0, 24, 0, 6);
    parent.addView(tv);

    SeekBar sb = new SeekBar(this);
    sb.setMax(max - min);
    sb.setProgress(awal - min);
    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        int val = min + p;
        tv.setText(nama + ": " + val + sat);
        if (tipe == 0) compVal = val;
        else if (tipe == 1) echoLvlVal = val;
        else echoMsVal = val;
        if (user) kirim();
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) { kirim(); }
    });
    parent.addView(sb);
  }

  /* Overlay Pemutar Media (Bisa Close/Open tanpa mematikan audio) */
  void bukaOverlayMedia() {
    if (dialogMedia != null && dialogMedia.isShowing()) return;
    dialogMedia = new Dialog(this);
    dialogMedia.requestWindowFeature(Window.FEATURE_NO_TITLE);
    dialogMedia.setCancelable(true);

    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackgroundColor(0xff1e1e1e);
    box.setPadding(36, 36, 36, 36);

    /* Header Overlay: Judul + Tombol TUTUP (Close) */
    LinearLayout header = new LinearLayout(this);
    header.setGravity(Gravity.CENTER_VERTICAL);
    TextView lbl = new TextView(this);
    lbl.setText("PEMUTAR CHANNEL MEDIA");
    lbl.setTextSize(16);
    lbl.setTextColor(0xff00e676);
    header.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));

    Button btnTutup = new Button(this);
    btnTutup.setText("TUTUP (X)");
    btnTutup.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { tutupOverlayMedia(); }
    });
    header.addView(btnTutup);
    box.addView(header);

    /* Layar Video (untuk file MP4/MKV karaoke) */
    surfaceVideo = new SurfaceView(this);
    surfaceVideo.getHolder().addCallback(new SurfaceHolder.Callback() {
      public void surfaceCreated(SurfaceHolder h) {
        videoSurface = h.getSurface();
        if (mediaPlaying && mediaUri != null) {
          seekTargetUs = posisiUs;
          mulaiThreadMedia();
        }
      }
      public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}
      public void surfaceDestroyed(SurfaceHolder h) { videoSurface = null; }
    });
    LinearLayout.LayoutParams lpVid = new LinearLayout.LayoutParams(-1, 420);
    lpVid.setMargins(0, 16, 0, 16);
    box.addView(surfaceVideo, lpVid);

    txtJudulMedia = new TextView(this);
    txtJudulMedia.setText(namaFileMedia);
    txtJudulMedia.setTextColor(0xffffffff);
    txtJudulMedia.setTextSize(14);
    box.addView(txtJudulMedia);

    seekMedia = new SeekBar(this);
    seekMedia.setMax(1000);
    if (durasiUs > 0) seekMedia.setProgress((int)(posisiUs * 1000 / durasiUs));
    seekMedia.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (user && durasiUs > 0) {
          long t = durasiUs * p / 1000;
          if (txtWaktuMedia != null) txtWaktuMedia.setText(fmtWaktu(t) + " / " + fmtWaktu(durasiUs));
        }
      }
      public void onStartTrackingTouch(SeekBar s) { sedangGeserSeek = true; }
      public void onStopTrackingTouch(SeekBar s) {
        sedangGeserSeek = false;
        if (durasiUs > 0) {
          seekTargetUs = durasiUs * s.getProgress() / 1000;
          posisiUs = seekTargetUs;
        }
      }
    });
    box.addView(seekMedia);

    txtWaktuMedia = new TextView(this);
    txtWaktuMedia.setText(fmtWaktu(posisiUs) + " / " + fmtWaktu(durasiUs));
    txtWaktuMedia.setTextColor(0xffaaaaaa);
    txtWaktuMedia.setTextSize(12);
    box.addView(txtWaktuMedia);

    /* Tombol Kontrol Pemutar */
    LinearLayout ctrl = new LinearLayout(this);
    Button btnPrev = tombol(ctrl, "PREV");
    btnPlayPause = tombol(ctrl, mediaPlaying ? "PAUSE" : "PLAY");
    Button btnStopMedia = tombol(ctrl, "STOP");
    Button btnNext = tombol(ctrl, "NEXT");
    box.addView(ctrl);
    LinearLayout ctrl2 = new LinearLayout(this);
    Button btnPilih = tombol(ctrl2, "PILIH FILE");
    btnLoop = tombol(ctrl2, NAMA_LOOP[modeLoop]);
    box.addView(ctrl2);
    btnPrev.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { pindahLagu(-1, false); }
    });
    btnNext.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { pindahLagu(1, modeLoop == 3); }
    });

    Button btnDaftar = new Button(this);
    btnDaftar.setText("DAFTAR LAGU");
    btnDaftar.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { bukaDaftar(); }
    });
    box.addView(btnDaftar);

    btnPilih.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        startActivityForResult(i, REQ_MEDIA);
      }
    });

    btnPlayPause.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { mainJeda(); }
    });

    btnStopMedia.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { hentikanMedia(); }
    });

    btnLoop.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        gantiLoop();
      }
    });

    dialogMedia.setContentView(box);
    if (dialogMedia.getWindow() != null) {
      dialogMedia.getWindow().setLayout(-1, -2);
    }
    dialogMedia.show();
  }

  /* dipakai tombol di aplikasi dan di notifikasi */
  void mainJeda() {
    if (mediaUri == null) {
      pindahLagu(1, false);                      /* belum ada lagu: mulai dari daftar */
      return;
    }
    if (mediaPlaying) {
      mediaPlaying = false;
      generasiPlay++;
    } else {
      mediaPlaying = true;
      mulaiThreadMedia();
    }
    if (btnPlayPause != null) btnPlayPause.setText(mediaPlaying ? "PAUSE" : "PLAY");
    LayananMixer.perbarui();
  }

  void gantiLoop() {
    modeLoop = (modeLoop + 1) % 4;
    simpan.edit().putInt("mode_loop", modeLoop).apply();
    if (btnLoop != null) btnLoop.setText(NAMA_LOOP[modeLoop]);
    LayananMixer.perbarui();
  }

  void notifMedia(int op) {
    if (op == 0) pindahLagu(-1, false);
    else if (op == 1) mainJeda();
    else if (op == 2) pindahLagu(1, modeLoop == 3);
    else gantiLoop();
  }

  void tutupOverlayMedia() {
    videoSurface = null;
    if (dialogMedia != null && dialogMedia.isShowing()) {
      dialogMedia.dismiss();
    }
  }

  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_MEDIA && res == RESULT_OK && data != null && data.getData() != null) {
      Uri u = data.getData();
      try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
      String nama = u.getLastPathSegment();
      try {
        Cursor q = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
        if (q != null) { if (q.moveToFirst()) nama = q.getString(0); q.close(); }
      } catch (Exception ignored) {}
      putar(u, nama != null ? nama : "File Media");
    }
  }

  void hentikanMedia() {
    mediaPlaying = false;
    LayananMixer.perbarui();
    generasiPlay++;
    posisiUs = 0;
    seekTargetUs = -1;
    runOnUiThread(new Runnable() {
      public void run() {
        if (btnPlayPause != null) btnPlayPause.setText("PLAY");
        if (seekMedia != null) seekMedia.setProgress(0);
        if (txtWaktuMedia != null) txtWaktuMedia.setText("00:00 / " + fmtWaktu(durasiUs));
      }
    });
  }

  String fmtWaktu(long us) {
    long sec = Math.max(0, us / 1000000L);
    return String.format("%02d:%02d", sec / 60, sec % 60);
  }

  void mulaiThreadMedia() {
    final int gen = ++generasiPlay;
    new Thread(new Runnable() {
      public void run() {
        MediaExtractor exAud = null, exVid = null;
        MediaCodec decAud = null, decVid = null;
        Process suFifo = null; OutputStream fifo = null;
        try {
          suFifo = new ProcessBuilder("su", "-c", "cat > " + K + "/media.fifo").start(); fifo = suFifo.getOutputStream();
          exAud = new MediaExtractor();
          exAud.setDataSource(Utama.this, mediaUri, null);

          int trackAud = -1, trackVid = -1;
          MediaFormat fmtAud = null, fmtVid = null;
          Eq eq = new Eq();
          for (int i = 0; i < exAud.getTrackCount(); i++) {
            MediaFormat f = exAud.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/") && trackAud < 0) {
              trackAud = i; fmtAud = f;
            } else if (mime != null && mime.startsWith("video/") && trackVid < 0) {
              trackVid = i; fmtVid = f;
            }
          }
          if (trackAud < 0) return;

          if (fmtAud.containsKey(MediaFormat.KEY_DURATION)) {
            durasiUs = fmtAud.getLong(MediaFormat.KEY_DURATION);
          }
          exAud.selectTrack(trackAud);
          decAud = MediaCodec.createDecoderByType(fmtAud.getString(MediaFormat.KEY_MIME));
          decAud.configure(fmtAud, null, null, 0);
          decAud.start();

          Surface surf = videoSurface;
          if (trackVid >= 0 && surf != null && surf.isValid()) {
            exVid = new MediaExtractor();
            exVid.setDataSource(Utama.this, mediaUri, null);
            exVid.selectTrack(trackVid);
            decVid = MediaCodec.createDecoderByType(fmtVid.getString(MediaFormat.KEY_MIME));
            decVid.configure(fmtVid, surf, null, 0);
            decVid.start();
          }

          if (posisiUs > 0) {
            exAud.seekTo(posisiUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            if (exVid != null) exVid.seekTo(posisiUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
          }

          int srcRate = fmtAud.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmtAud.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
          int srcCh   = fmtAud.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmtAud.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

          MediaCodec.BufferInfo infoA = new MediaCodec.BufferInfo();
          MediaCodec.BufferInfo infoV = new MediaCodec.BufferInfo();
          boolean eosA = false, eosV = (decVid == null);
          long startWallMs = System.currentTimeMillis() - (posisiUs / 1000L);
          long lastUiMs = 0;

          while (mediaPlaying && gen == generasiPlay) {
            if (seekTargetUs >= 0) {
              long target = seekTargetUs;
              seekTargetUs = -1;
              exAud.seekTo(target, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
              decAud.flush();
              eosA = false;
              if (exVid != null && decVid != null) {
                exVid.seekTo(target, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                decVid.flush();
                eosV = false;
              }
              startWallMs = System.currentTimeMillis() - (target / 1000L);
            }

            if (!eosA) {
              int inIdx = decAud.dequeueInputBuffer(5000);
              if (inIdx >= 0) {
                ByteBuffer ib = decAud.getInputBuffer(inIdx);
                int sz = exAud.readSampleData(ib, 0);
                if (sz < 0) {
                  decAud.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                  eosA = true;
                } else {
                  decAud.queueInputBuffer(inIdx, 0, sz, exAud.getSampleTime(), 0);
                  exAud.advance();
                }
              }
            }

            int outIdx = decAud.dequeueOutputBuffer(infoA, 5000);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
              MediaFormat nf = decAud.getOutputFormat();
              if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE);
              if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            } else if (outIdx >= 0) {
              ByteBuffer ob = decAud.getOutputBuffer(outIdx);
              if (ob != null && infoA.size > 0) {
                byte[] chunk = new byte[infoA.size];
                ob.position(infoA.offset);
                ob.get(chunk);
                byte[] pcm48 = ke48kStereo(chunk, srcRate, srcCh);
                eq.proses(pcm48);
                fifo.write(pcm48);
                fifo.flush();
                posisiUs = infoA.presentationTimeUs;

                long targetMs = posisiUs / 1000L;
                long elapsed = System.currentTimeMillis() - startWallMs;
                if (targetMs > elapsed + 5) {
                  Thread.sleep(Math.min(40, targetMs - elapsed));
                }
              }
              decAud.releaseOutputBuffer(outIdx, false);
              if ((infoA.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                if (modeLoop == 1) {
                  seekTargetUs = 0;
                } else if (modeLoop >= 2) {
                  runOnUiThread(new Runnable() {
                    public void run() {
                      if (gen == generasiPlay) pindahLagu(1, modeLoop == 3);
                    }
                  });
                  break;
                } else {
                  hentikanMedia();
                  break;
                }
              }
            }

            if (decVid != null && videoSurface != null && !eosV) {
              int vin = decVid.dequeueInputBuffer(1000);
              if (vin >= 0) {
                ByteBuffer vib = decVid.getInputBuffer(vin);
                int vsz = exVid.readSampleData(vib, 0);
                if (vsz < 0) {
                  decVid.queueInputBuffer(vin, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                  eosV = true;
                } else {
                  decVid.queueInputBuffer(vin, 0, vsz, exVid.getSampleTime(), 0);
                  exVid.advance();
                }
              }
              int vout = decVid.dequeueOutputBuffer(infoV, 1000);
              if (vout >= 0) {
                boolean render = (videoSurface != null && videoSurface.isValid());
                decVid.releaseOutputBuffer(vout, render);
              }
            }

            long now = System.currentTimeMillis();
            if (now - lastUiMs > 250) {
              lastUiMs = now;
              runOnUiThread(new Runnable() {
                public void run() {
                  if (!sedangGeserSeek && seekMedia != null && durasiUs > 0) {
                    seekMedia.setProgress((int)(posisiUs * 1000 / durasiUs));
                  }
                  if (!sedangGeserSeek && txtWaktuMedia != null) {
                    txtWaktuMedia.setText(fmtWaktu(posisiUs) + " / " + fmtWaktu(durasiUs));
                  }
                }
              });
            }
          }
        } catch (final Exception e) {
          runOnUiThread(new Runnable() {
            public void run() { status.setText("Media info: " + e.getMessage()); }
          });
        } finally {
          try { if (decAud != null) { decAud.stop(); decAud.release(); } } catch (Exception ignored) {}
          try { if (decVid != null) { decVid.stop(); decVid.release(); } } catch (Exception ignored) {}
          try { if (exAud != null) exAud.release(); } catch (Exception ignored) {}
          try { if (exVid != null) exVid.release(); } catch (Exception ignored) {}
          try { if (fifo != null) fifo.close(); if (suFifo != null) suFifo.destroy(); } catch (Exception ignored) {}
        }
      }
    }).start();
  }

  byte[] ke48kStereo(byte[] in, int rate, int ch) {
    int inSamples = in.length / (2 * Math.max(1, ch));
    if (inSamples <= 0) return new byte[0];
    if (rate == 48000 && ch == 2) return in;

    java.nio.ShortBuffer sb = ByteBuffer.wrap(in).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
    int outSamples = (int)((long)inSamples * 48000L / Math.max(8000, rate));
    byte[] out = new byte[outSamples * 4];
    ByteBuffer ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);

    for (int i = 0; i < outSamples; i++) {
      int idx = (int)((long)i * inSamples / Math.max(1, outSamples));
      if (idx >= inSamples) idx = inSamples - 1;
      short L, R;
      if (ch == 1) {
        L = R = sb.get(idx);
      } else {
        L = sb.get(idx * ch);
        R = sb.get(idx * ch + 1);
      }
      ob.putShort(L);
      ob.putShort(R);
    }
    return out;
  }

  protected void onDestroy() {
    if (ini == this) ini = null;
    jalanMeter = false;
    if (prosesOnline != null) prosesOnline.destroy();
    hentikanMedia();
    try { if (dialogMedia != null && dialogMedia.isShowing()) dialogMedia.dismiss(); } catch (Exception ignored) {}
    try { if (dialogEfek != null && dialogEfek.isShowing()) dialogEfek.dismiss(); } catch (Exception ignored) {}
    super.onDestroy();
  }

  void mulaiPantauLed() {
    new Thread(new Runnable() {
      public void run() {
        try {
          Process p = new ProcessBuilder("su", "-c",
            "while true; do cat " + K + "/meter.txt 2>/dev/null || echo '0 0 0 0 0'; sleep 0.06; done").start();
          BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
          String line;
          while (jalanMeter && (line = r.readLine()) != null) {
            if (!ledAktif) continue;
            final String[] parts = line.trim().split("\\s+");
            if (parts.length == 5) {
              runOnUiThread(new Runnable() {
                public void run() {
                  try {
                    balik.setLed(Integer.parseInt(parts[0]));
                    mik.setLed(Integer.parseInt(parts[1]));
                    media.setLed(Integer.parseInt(parts[2]));
                    monitor.setLed(Integer.parseInt(parts[3]));
                    stream.setLed(Integer.parseInt(parts[4]));
                  } catch (Exception ignored) {}
                }
              });
            }
          }
          p.destroy();
        } catch (Exception ignored) {}
      }
    }).start();
  }

  void kirim() {
    simpan.edit()
      .putInt("balik", balik.nilai)
      .putInt("mik", mik.nilai)
      .putInt("media", media.nilai)
      .putInt("monitor", monitor.nilai)
      .putInt("stream", stream.nilai)
      .putInt("comp", compVal)
      .putInt("echo_lvl", echoLvlVal)
      .putInt("echo_ms", echoMsVal)
      .putInt("mic_stereo", micStereo)
      .apply();
    LayananMixer.perbarui();

    String c = "echo " + balik.keluar() + " " + mik.keluar() + " " + media.keluar() + " "
               + monitor.keluar() + " " + stream.keluar() + " " + (ledAktif ? 1 : 0) + " "
               + compVal + " " + echoLvlVal + " " + echoMsVal + " " + micStereo + " > " + K + "/vol.txt\n";
    try {
      if (shell == null) shell = new ProcessBuilder("su").start();
      OutputStream o = shell.getOutputStream();
      o.write(c.getBytes());
      o.flush();
    } catch (Exception e) {
      shell = null;
      status.setText("Gagal mengatur volume: " + e.getMessage());
    }
  }

  class Fader extends View {
    final String judul;
    final int warnaAktif;
    int nilai;
    Button tombolBisu;
    boolean bisu;                                   /* MUTE: fader tetap, suara 0 */
    int keluar() { return bisu ? 0 : nilai; }
    int levelLed = 0;
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Fader(Context c, String judul, int awal, int warnaAktif) {
      super(c);
      this.judul = judul;
      this.nilai = awal;
      this.warnaAktif = warnaAktif;
    }

    void setLed(int lvl) {
      int baru = Math.max(0, Math.min(100, lvl));
      if (baru != levelLed) {
        levelLed = baru;
        invalidate();
      }
    }

    protected void onDraw(Canvas g) {
      float w = getWidth(), h = getHeight();
      float xFader = w * 0.42f;
      float xLed   = w * 0.76f;
      float atas = 68, bawah = h - 76;
      float tinggiTrack = Math.max(10, bawah - atas);
      float y = bawah - tinggiTrack * nilai / 200f;

      p.setTextAlign(Paint.Align.CENTER);
      p.setTextSize(32);
      p.setColor(0xffdddddd);
      g.drawText(judul, w / 2f, 40, p);
      p.setTextSize(30);
      p.setColor(0xffaaaaaa);
      g.drawText(nilai + "%", w / 2f, h - 22, p);

      p.setColor(0xff333333);
      g.drawRect(xFader - 7, atas, xFader + 7, bawah, p);
      p.setColor(warnaAktif);
      g.drawRect(xFader - 7, y, xFader + 7, bawah, p);

      g.drawRect(xFader - 52, y - 22, xFader + 52, y + 22, p);
      p.setColor(0xffffffff);
      g.drawRect(xFader - 44, y - 3, xFader + 44, y + 3, p);

      int jumlahLed = 12;
      float slotH = tinggiTrack / jumlahLed;
      float ledH = slotH * 0.68f;
      for (int i = 0; i < jumlahLed; i++) {
        float ambang = (i + 0.5f) * (100f / jumlahLed);
        boolean nyala = levelLed >= ambang;
        if (i >= 10) {
          p.setColor(nyala ? 0xffff1744 : 0xff3b1419);
        } else if (i >= 7) {
          p.setColor(nyala ? 0xffffea00 : 0xff3b3714);
        } else {
          p.setColor(nyala ? 0xff00e676 : 0xff143b24);
        }
        float yBawahLed = bawah - i * slotH;
        float yAtasLed = yBawahLed - ledH;
        g.drawRoundRect(xLed - 14, yAtasLed, xLed + 14, yBawahLed, 4, 4, p);
      }
    }

    public boolean onTouchEvent(MotionEvent e) {
      float atas = 68, bawah = getHeight() - 76;
      int baru = Math.round((bawah - e.getY()) * 200 / (bawah - atas));
      baru = Math.max(0, Math.min(200, baru));
      if (baru != nilai) {
        nilai = baru;
        invalidate();
        kirim();
      }
      return true;
    }
  }

  /* fader + tombol MUTE di bawahnya */
  LinearLayout kolom(final Fader f) {
    f.bisu = simpan.getBoolean("bisu_" + f.judul, false);
    LinearLayout k = new LinearLayout(this);
    k.setOrientation(LinearLayout.VERTICAL);
    k.addView(f, new LinearLayout.LayoutParams(-1, 0, 1));
    final Button b = new Button(this);
    f.tombolBisu = b;
    warnaBisu(b, f.bisu);
    b.setPadding(0, 0, 0, 0);
    b.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) {
        f.bisu = !f.bisu;
        simpan.edit().putBoolean("bisu_" + f.judul, f.bisu).apply();
        warnaBisu(b, f.bisu);
        kirim();
      }
    });
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, (int) (44 * getResources().getDisplayMetrics().density));
    lp.setMargins(12, 4, 12, 4);
    if (f == mik) {                                  /* tahan MUTE di MIC = halaman kompresor DBX */
      b.setOnLongClickListener(new View.OnLongClickListener() {
        public boolean onLongClick(View v) { bukaHalamanDbx(); return true; }
      });
    }
    k.addView(b, lp);
    return k;
  }

  void warnaBisu(Button b, boolean bisu) {
    b.setText(bisu ? "MUTED" : "MUTE");
    b.setBackgroundColor(bisu ? 0xffd50000 : 0xff333333);
    b.setTextColor(0xffffffff);
  }

  Button tombol(LinearLayout l, String judul) {
    Button b = new Button(this);
    b.setText(judul);
    l.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    return b;
  }

  void aktif(boolean ya) {
    btnPower.setEnabled(ya);
    cek.setEnabled(ya);
  }

  void perbaruiTombolPower(String out) {
    if (out.contains("MIXER JALAN")) {
      try { if (Build.VERSION.SDK_INT >= 26) startForegroundService(new Intent(this, LayananMixer.class)); else startService(new Intent(this, LayananMixer.class)); } catch (Exception ignored) {}
      mixerJalan = true;
      btnPower.setText("STOP");
      btnPower.setBackgroundColor(0xffd50000);
      tahanJack(false);
    } else if (out.contains("MIXER MATI") || out.contains("MIXER BERHENTI")) {
      try { stopService(new Intent(this, LayananMixer.class)); } catch (Exception ignored) {}
      mixerJalan = false;
      btnPower.setText("START");
      btnPower.setBackgroundColor(0xff00a884);
    }
  }

  /* ubah=true: balik saklar; ubah=false: baca saja. Label tombol mengikuti. */
  void tahanJack(final boolean ubah) {
    final String f = "/data/adb/karaoke/tahan.txt";
    final String perintah = (ubah ? "if [ \"$(cat " + f + " 2>/dev/null)\" = 1 ]; then echo 0 > " + f
        + "; else echo 1 > " + f + "; fi; " : "") + "cat " + f + " 2>/dev/null";
    new Thread(new Runnable() {
      public void run() {
        String b = null;
        try {
          Process p = new ProcessBuilder("su", "-c", perintah).start();
          b = new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
          p.waitFor();
        } catch (Exception ignored) {}
        final boolean nyala = "1".equals(b);
        runOnUiThread(new Runnable() {
          public void run() {
            if (!mixerJalan) return;
            btnPower.setText(nyala ? "STOP \u25cf JACK" : "STOP");
            if (bJack != null) rupa(bJack, nyala ? "JACK TAHAN" : "JACK BEBAS", nyala);
            if (ubah) android.widget.Toast.makeText(Utama.this, nyala
                ? "Tahan jack NYALA. Kalau earphone tercolok, cabut 3 detik lalu colok lagi"
                : "Tahan jack MATI. Cabut colok sekali", android.widget.Toast.LENGTH_LONG).show();
          }
        });
      }
    }).start();
  }

  Button bJack;

  void bukaSaklar() {
    final Dialog d = new Dialog(this);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackgroundColor(0xff1e1e1e);
    box.setPadding(24, 24, 24, 24);
    LinearLayout baris = new LinearLayout(this);
    /* 114 = bisu speaker, jadi terbalik: Off berarti speaker bunyi */
    saklar(baris, "SPK", "114", "Off", "$t -D 0 set 114 1", "$t -D 0 set 114 0");
    saklar(baris, "EAR", "295", "On", "$t -D 0 set 295 0; $t -D 0 set 297 0",
                                      "$t -D 0 set 295 1; $t -D 0 set 297 1");
    bJack = tombol(baris, "JACK");
    bJack.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { tahanJack(true); }
    });
    box.addView(baris);
    d.setContentView(box);
    d.show();
    d.getWindow().setLayout(-1, -2);
    tahanJack(false);
  }

  static void rupa(Button b, String teks, boolean nyala) {
    b.setText(teks);
    b.setAlpha(nyala ? 1f : 0.35f);
  }

  void saklar(LinearLayout l, final String nama, final String nomor, final String tandaNyala,
              final String matikan, final String nyalakan) {
    final Button b = tombol(l, nama);
    final String baca = "$t -D 0 get " + nomor;
    final Runnable[] jalan = new Runnable[2];      /* 0 = baca saja, 1 = ganti */
    final String[] perintah = {baca,
      "if [ \"$(" + baca + ")\" = " + tandaNyala + " ]; then " + matikan + "; else " + nyalakan + "; fi; " + baca};
    for (int i = 0; i < 2; i++) {
      final String isi = "t=/data/adb/karaoke/tinymix; " + perintah[i];
      jalan[i] = new Runnable() {
        public void run() {
          String hasil = null;
          try {
            Process p = new ProcessBuilder("su", "-c", isi).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String baris;
            while ((baris = r.readLine()) != null) hasil = baris.trim();   /* baris terakhir = posisi kini */
            p.waitFor();
          } catch (Exception ignored) {}
          final String h = hasil;
          runOnUiThread(new Runnable() {
            public void run() {
              if (h == null) { rupa(b, nama + " ?", false); return; }
              boolean nyala = h.equals(tandaNyala);
              rupa(b, nama + (nyala ? " ON" : " OFF"), nyala);
            }
          });
        }
      };
    }
    b.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { new Thread(jalan[1]).start(); }
    });
    new Thread(jalan[0]).start();
  }

  void jalankan(final String perintah) {
    aktif(false);
    status.setText("Tunggu...");
    new Thread(new Runnable() {
      public void run() {
        final StringBuilder hasil = new StringBuilder();
        try {
          Process p = new ProcessBuilder("su", "-c", perintah).redirectErrorStream(true).start();
          BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
          String baris;
          while ((baris = r.readLine()) != null) hasil.append(baris).append('\n');
          p.waitFor();
        } catch (Exception e) {
          hasil.append("Gagal: ").append(e.getMessage());
        }
        runOnUiThread(new Runnable() {
          public void run() {
            String hStr = hasil.toString();
            status.setText(hStr);
            perbaruiTombolPower(hStr);
            aktif(true);
          }
        });
      }
    }).start();
  }
}
