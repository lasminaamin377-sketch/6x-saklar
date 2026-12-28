package id.karaoke.mixerke;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.SharedPreferences;
import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.widget.Toast;
import android.os.Handler;
import android.os.Looper;
import android.widget.RemoteViews;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

public class LayananMixer extends Service {
  public void onCreate() {
    super.onCreate();
    String ch = "mixerke_ch";
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationChannel nc = new NotificationChannel(ch, "MIXERKE Aktif", NotificationManager.IMPORTANCE_LOW);
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      if (nm != null) nm.createNotificationChannel(nc);
    }
    aktifIni = this;
    startForeground(1, buat());
    am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
    adaJack = cekJack();
    am.registerAudioDeviceCallback(pemantau, jeda);
  }

  /* ===== JACK =====
     Earphone kabel dicabut/dicolok membuat BALIK kacau; start.sh menormalkannya,
     jadi dijalankan otomatis. Hanya jack kabel yang dipantau, perangkat USB tidak,
     supaya start.sh tidak memicu dirinya sendiri. */
  AudioManager am;
  boolean adaJack;

  boolean cekJack() {
    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
      int t = d.getType();
      if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) return true;
    }
    return false;
  }

  /* tunggu 1,5 detik tenang dulu; colokan yang goyang dihitung sekali */
  void jackBerubah() {
    boolean kini = cekJack();
    if (kini == adaJack) return;
    adaJack = kini;
    jeda.removeCallbacks(sambungUsb);
    jeda.postDelayed(sambungUsb, 1500);
  }

  final AudioDeviceCallback pemantau = new AudioDeviceCallback() {
    public void onAudioDevicesAdded(AudioDeviceInfo[] d) { jackBerubah(); }
    public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { jackBerubah(); }
  };

  static volatile boolean menyambung = false;

  final Runnable sambungUsb = new Runnable() {
    public void run() {
      if (menyambung || (Utama.ini != null && Utama.ini.usbSibuk)) {   /* masih sibuk: coba lagi */
        jeda.postDelayed(this, 1000);
        return;
      }
      menyambung = true;
      Toast.makeText(LayananMixer.this, "Jack berubah, USB disambung ulang", Toast.LENGTH_SHORT).show();
      new Thread(new Runnable() {
        public void run() {
          try {
            Process p = new ProcessBuilder("su", "-c",
              "sh /data/adb/uac2-virtual/start.sh > /data/adb/karaoke/jack.log 2>&1").start();
            p.waitFor();
          } catch (Exception ignored) {}
          menyambung = false;
        }
      }).start();
    }
  };

  static LayananMixer aktifIni;
  static boolean online = false;
  static final Handler jeda = new Handler(Looper.getMainLooper());
  static final Runnable segarkan = new Runnable() {
    public void run() {
      if (aktifIni == null) return;
      NotificationManager nm = (NotificationManager) aktifIni.getSystemService(NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(1, aktifIni.buat());
    }
  };
  /* diberi jeda supaya geseran fader tidak membanjiri sistem */
  static void perbarui() {
    jeda.removeCallbacks(segarkan);
    jeda.postDelayed(segarkan, 250);
  }

  static final String[] CH = {"balik", "mik", "media", "monitor", "stream"};
  static final String[] NAMA = {"BALIK", "MIC", "MEDIA", "MONITOR", "STREAM"};
  static final int[] AWAL = {60, 100, 80, 100, 100};

  int id(String nama, String jenis) { return getResources().getIdentifier(nama, jenis, getPackageName()); }

  PendingIntent tekan(int ch, int op) {
    Intent i = new Intent(this, LayananMixer.class).putExtra("ch", ch).putExtra("op", op);
    /* 67108864 = FLAG_IMMUTABLE */
    return PendingIntent.getService(this, ch * 3 + op, i, PendingIntent.FLAG_UPDATE_CURRENT | 67108864);
  }

  /* ONLINE/OFFLINE berkedip selama start.sh berjalan */
  static boolean terang = true;
  static final Runnable kedipJudul = new Runnable() {
    public void run() {
      boolean sibuk = Utama.ini != null && Utama.ini.usbSibuk;
      terang = !sibuk || !terang;
      perbarui();
      if (sibuk) jeda.postDelayed(this, 500);
    }
  };

  RemoteViews isi(SharedPreferences p, String layout) {
    RemoteViews v = new RemoteViews(getPackageName(), id(layout, "layout"));
    v.setTextViewText(id("judul", "id"), online ? "MIXERKE ONLINE" : "MIXERKE OFFLINE");
    v.setTextColor(id("judul", "id"), !terang ? 0x00000000 : online ? 0xff00e676 : 0xffaaaaaa);
    v.setOnClickPendingIntent(id("judul", "id"), tekan(5, 0));
    for (int c = 0; c < CH.length; c++) {
      boolean bisu = p.getBoolean("bisu_" + NAMA[c], false);
      int n = id("n_" + CH[c], "id");
      v.setTextViewText(n, NAMA[c] + " " + (bisu ? "MUTE" : "" + p.getInt(CH[c], AWAL[c])));
      v.setInt(n, "setBackgroundColor", bisu ? 0xffd50000 : 0xff333333);
      v.setOnClickPendingIntent(n, tekan(c, 0));
      v.setOnClickPendingIntent(id("k_" + CH[c], "id"), tekan(c, 1));
      v.setOnClickPendingIntent(id("t_" + CH[c], "id"), tekan(c, 2));
    }
    Utama u = Utama.ini;
    v.setTextViewText(id("m_play", "id"), u != null && u.mediaPlaying ? "PAUSE" : "PLAY");
    v.setTextViewText(id("m_loop", "id"), Utama.NAMA_LOOP[p.getInt("mode_loop", 0)]);
    String[] tombol = {"m_prev", "m_play", "m_next", "m_loop"};
    for (int k = 0; k < tombol.length; k++) v.setOnClickPendingIntent(id(tombol[k], "id"), tekan(6, k));
    return v;
  }

  Notification buat() {
    SharedPreferences p = Utama.prefsNotif(this);
    RemoteViews kecil = isi(p, "notif");
    RemoteViews besar = isi(p, "notif_besar");
    Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
      ? new Notification.Builder(this, "mixerke_ch")
      : new Notification.Builder(this);
    b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
     .setCustomContentView(kecil)
     .setCustomBigContentView(besar)
     .setOngoing(true)
     .setOnlyAlertOnce(true);
    return b.build();
  }

  public int onStartCommand(Intent i, int f, int sid) {
    if (i != null && i.hasExtra("ch") && Utama.ini != null) {
      int ch = i.getIntExtra("ch", 0);
      if (ch == 6) Utama.ini.notifMedia(i.getIntExtra("op", 0));
      else if (ch < 5) Utama.ini.dariNotif(ch, i.getIntExtra("op", 0));
      else if (!online) {                      /* saat ONLINE diabaikan supaya suara tidak terputus */
        Utama.ini.jalankanUsb(true, new android.view.View(Utama.ini));
        jeda.removeCallbacks(kedipJudul);
        jeda.post(kedipJudul);
      }
    }
    return START_STICKY;
  }
  public void onDestroy() {
    aktifIni = null;
    am.unregisterAudioDeviceCallback(pemantau);
    jeda.removeCallbacks(sambungUsb);
    jeda.removeCallbacks(segarkan);
    jeda.removeCallbacks(kedipJudul);
    super.onDestroy();
  }
  public IBinder onBind(Intent i) { return null; }
}
