package id.karaoke.mixerke;

/* EQ 16 pita (biquad peaking RBJ), PCM 16-bit stereo 48 kHz */
class Eq {
  static final float[] F = {20, 31.5f, 50, 80, 125, 200, 315, 500, 800, 1250, 2000, 3150, 5000, 8000, 12500, 20000};
  static final int[] gain = new int[16];
  static volatile boolean on = true;
  static volatile int versi = 1;

  private int dipakai = 0;
  private double lim = 1;
  private final double[][] c = new double[16][5];
  private final double[][][] z = new double[16][2][2];

  private void hitung() {
    dipakai = versi;
    for (int i = 0; i < 16; i++) {
      double A = Math.pow(10, gain[i] / 40.0), w = 2 * Math.PI * F[i] / 48000.0;
      double al = Math.sin(w) / (2 * 2.1), a0 = 1 + al / A, cs = Math.cos(w);
      c[i][0] = (1 + al * A) / a0;
      c[i][1] = -2 * cs / a0;
      c[i][2] = (1 - al * A) / a0;
      c[i][3] = -2 * cs / a0;
      c[i][4] = (1 - al / A) / a0;
    }
  }

  void proses(byte[] b) {
    if (!on) return;
    if (dipakai != versi) hitung();
    double[] u = new double[2];
    for (int m = 0; m + 3 < b.length; m += 4) {
    for (int ch = 0; ch < 2; ch++) {
      int n = m + ch * 2;
      double x = (short) ((b[n] & 255) | (b[n + 1] << 8));
      for (int i = 0; i < 16; i++) {
        double[] k = c[i], s = z[i][ch];
        double y = k[0] * x + s[0];
        s[0] = k[1] * x - k[3] * y + s[1];
        s[1] = k[2] * x - k[4] * y;
        x = y;
      }
      u[ch] = x;
    }
    /* limiter stereo-link: hanya bekerja saat puncak melewati batas */
    double puncak = Math.max(Math.abs(u[0]), Math.abs(u[1]));
    lim += (1 - lim) * 0.0002;
    if (puncak * lim > 32000) lim = 32000 / puncak;
    for (int ch = 0; ch < 2; ch++) {
      int v = (int) (u[ch] * lim);
      b[m + ch * 2] = (byte) v;
      b[m + ch * 2 + 1] = (byte) (v >> 8);
    }
    }
  }
}
