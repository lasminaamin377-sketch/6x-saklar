/* Halaman kompresor DBX (tahan MUTE MIC): input gain, skala, compressor, multiband, limiter.
   Rumus dari compressor.h, vocal_scale.h, multiband.h (DBX). Dibaca dari dbx.txt:
   angka x100, urutan = enum di bawah (sama dengan DBX_KEY di Utama.java). */
enum { D_BYP, D_IN, D_SK_ON, D_SK_RATIO, D_SK_PIVOT, D_SK_SMOOTH, D_SK_FLOOR, D_SK_MAXB,
       D_C_ON, D_THR, D_RATIO, D_ATT, D_REL, D_KNEE, D_MAKEUP,
       D_LIM_ON, D_CEIL, D_OUT, D_LINK, D_MB, D_N = D_MB + 14 };

#include "multiband.h"

static volatile float dbx_p[D_N] = {0, 0, 0, 2.7f, -6, 60, -75, 18, 0, -20, 4, 10, 200, 6, 0,
                                    0, -1, 0, 1, 0, 1, -18, 50, 50, 200, 4500, -50, -20, 4, 10, 200, 6, 0};

static void baca_dbx(void) {
  int v[D_N], i;
  FILE *f = fopen("/data/adb/karaoke/dbx.txt", "r");
  if (!f) return;
  for (i = 0; i < D_N && fscanf(f, "%d", &v[i]) == 1; i++);
  fclose(f);
  if (i == D_N) for (i = 0; i < D_N; i++) dbx_p[i] = v[i] / 100.f;
}

/* meter halaman: hanya angka tampilan */
static volatile float m_in = 0.f, m_gr = 0.f, m_skala = 0.f;

typedef struct { float ms, gr; } Komp;
#define SK_PANJANG 1024
#define SK_TUNDA 288                        /* 6 ms */

static struct {
  float p[D_N];                             /* salinan setelan, diambil sekali per putaran */
  float g_in, g_out;                        /* penguatan yang dihaluskan */
  float cw, sw;                             /* bobot compressor dan skala (0..1) */
  float c_atk, c_rel, c_rms;
  Komp kl, kr;
  float dl[SK_PANJANG], dr[SK_PANJANG], sk_ms, sk_db, sk_coef, sk_g;
  int sk_idx;
  float l_atk, l_rel, l_grl, l_grr;
  float red;                                /* redaman sampel ini (dB) */
  int stereo;
} dx = { .g_in = 1.f, .g_out = 1.f };

static float db_senyap(float db) { return db <= -89.f ? 0.f : mb_lin(db); }

static void dbx_putaran(int stereo) {
  for (int i = 0; i < D_N; i++) dx.p[i] = dbx_p[i];
  float *p = dx.p;
  if (p[D_BYP] > 0.5f) { p[D_IN] = 0; p[D_OUT] = 0; p[D_SK_ON] = 0; p[D_C_ON] = 0; p[D_LIM_ON] = 0; p[D_MB + MB_ON] = 0; }
  dx.stereo = stereo;
  dx.c_atk = expf(-1.f / (fmaxf(p[D_ATT], 0.05f) * 0.001f * 48000.f));
  dx.c_rel = expf(-1.f / (fmaxf(p[D_REL], 1.f) * 0.001f * 48000.f));
  dx.c_rms = expf(-1.f / (0.005f * 48000.f));
  dx.sk_coef = expf(-1.f / (fminf(fmaxf(p[D_SK_SMOOTH], 5.f), 500.f) * 0.001f * 48000.f));
  dx.sk_g = expf(-1.f / (0.005f * 48000.f));
  dx.l_atk = expf(-1.f / (0.0005f * 48000.f));
  dx.l_rel = expf(-1.f / (0.080f * 48000.f));
  mb_putaran(p + D_MB);
}

static void haluskan(float *g, float mau) {
  *g += (mau - *g) * 0.004f;
  if (fabsf(mau - *g) < 1e-4f) *g = mau;
}

static float geser(float w, int on) {          /* pindah ON/OFF 15 ms */
  w += on ? 1.f / 720.f : -1.f / 720.f;
  return w > 1.f ? 1.f : w < 0.f ? 0.f : w;
}

static void dbx_masuk(float *l, float *r) {
  haluskan(&dx.g_in, db_senyap(dx.p[D_IN]));
  if (dx.g_in != 1.f) { *l *= dx.g_in; *r *= dx.g_in; }
  dx.red = 0.f;
}

static void dbx_skala(float *l, float *r) {
  const float *p = dx.p;
  int on = p[D_SK_ON] > 0.5f;
  if (!on && dx.sw <= 0.f) return;             /* OFF: tanpa tunda sama sekali */
  if (dx.sw <= 0.f) { memset(dx.dl, 0, sizeof(dx.dl)); memset(dx.dr, 0, sizeof(dx.dr)); dx.sk_idx = 0; dx.sk_ms = 0; dx.sk_db = 0; }
  dx.sw = geser(dx.sw, on);
  float a = *l / 32768.f, b = *r / 32768.f;
  float daya = dx.stereo ? 0.5f * (a * a + b * b) : a * a;
  dx.sk_ms = nol_kecil(dx.sk_coef * dx.sk_ms + (1.f - dx.sk_coef) * daya);
  float level = 10.f * log10f(dx.sk_ms + 1e-12f), mau = 0.f, rasio = fmaxf(1.f, p[D_SK_RATIO]);
  if (rasio > 1.001f)
    mau = fminf((p[D_SK_PIVOT] - fmaxf(level, p[D_SK_FLOOR])) * (1.f - 1.f / rasio), p[D_SK_MAXB]);
  dx.sk_db = dx.sk_g * dx.sk_db + (1.f - dx.sk_g) * mau;
  float g = mb_lin(dx.sk_db);
  dx.dl[dx.sk_idx] = *l;
  dx.dr[dx.sk_idx] = *r;
  int rd = dx.sk_idx - SK_TUNDA;
  if (rd < 0) rd += SK_PANJANG;
  *l += (dx.dl[rd] * g - *l) * dx.sw;
  *r += (dx.dr[rd] * g - *r) * dx.sw;
  if (++dx.sk_idx >= SK_PANJANG) dx.sk_idx = 0;
  if (dx.sk_db < 0) dx.red -= dx.sk_db * dx.sw;
}

static float komp_gain(Komp *k, float x) {
  const float *p = dx.p;
  k->ms = nol_kecil(dx.c_rms * k->ms + (1.f - dx.c_rms) * x * x);
  float over = 10.f * log10f(k->ms + 1e-12f) - p[D_THR];
  float slope = 1.f / fmaxf(p[D_RATIO], 1.f) - 1.f, knee = p[D_KNEE], mau;
  if (knee < 0.1f) mau = over > 0.f ? slope * over : 0.f;
  else if (over <= -0.5f * knee) mau = 0.f;
  else if (over >= 0.5f * knee) mau = slope * over;
  else { float t = over + 0.5f * knee; mau = slope * t * t / (2.f * knee); }
  k->gr = mau < k->gr ? dx.c_atk * k->gr + (1.f - dx.c_atk) * mau : dx.c_rel * k->gr + (1.f - dx.c_rel) * mau;
  return mb_lin(k->gr + p[D_MAKEUP]);
}

/* l, r = suara sebelum compressor; lama_l, lama_r = hasil compressor lama. Hasil ke l, r. */
static void dbx_komp(float *l, float *r, float lama_l, float lama_r) {
  int on = dx.p[D_C_ON] > 0.5f;
  if (!on && dx.cw <= 0.f) { *l = lama_l; *r = lama_r; return; }
  if (dx.cw <= 0.f) { memset(&dx.kl, 0, sizeof(Komp)); memset(&dx.kr, 0, sizeof(Komp)); }
  dx.cw = geser(dx.cw, on);
  float gl = komp_gain(&dx.kl, *l / 32768.f), gr = gl, red = -dx.kl.gr;
  if (dx.stereo) {
    gr = komp_gain(&dx.kr, *r / 32768.f);
    red = fmaxf(red, -dx.kr.gr);
    if (dx.p[D_LINK] > 0.5f) gl = gr = fminf(gl, gr);
  }
  *l = lama_l + (*l * gl - lama_l) * dx.cw;
  *r = lama_r + (*r * gr - lama_r) * dx.cw;
  dx.red += red * dx.cw;
}

static float lim_gain(float *gr, float x, float plafon) {
  float db = 20.f * log10f(fabsf(x) + 1e-9f), mau = db > plafon ? plafon - db : 0.f;
  *gr = mau < *gr ? dx.l_atk * *gr + (1.f - dx.l_atk) * mau : dx.l_rel * *gr + (1.f - dx.l_rel) * mau;
  return mb_lin(*gr);
}

/* limiter strip + fader keluaran, sesudah reverb */
static void dbx_akhir(float *l, float *r) {
  const float *p = dx.p;
  if (p[D_LIM_ON] > 0.5f) {
    float plafon = p[D_CEIL], maks = mb_lin(plafon) * 32768.f;
    float gl = lim_gain(&dx.l_grl, *l / 32768.f, plafon), gr = gl, red = -dx.l_grl;
    if (dx.stereo) {
      gr = lim_gain(&dx.l_grr, *r / 32768.f, plafon);
      red = fmaxf(red, -dx.l_grr);
      if (p[D_LINK] > 0.5f) gl = gr = fminf(gl, gr);
    }
    *l = fmaxf(-maks, fminf(maks, *l * gl));
    *r = fmaxf(-maks, fminf(maks, *r * gr));
    dx.red += red;
  } else dx.l_grl = dx.l_grr = 0.f;
  haluskan(&dx.g_out, db_senyap(p[D_OUT]));
  if (dx.g_out != 1.f) { *l *= dx.g_out; *r *= dx.g_out; }
  if (dx.red > m_gr) m_gr = dx.red;
}

static void catat_dbx(void) {
  FILE *f = fopen("/data/adb/karaoke/dbx_meter.tmp", "w");
  if (!f) return;
  float in = 20.f * log10f(m_in / 32768.f + 1e-6f), gr = m_gr;
  m_in = 0.f; m_gr = 0.f;
  fprintf(f, "%.1f %.1f %.1f %.1f %.1f %.1f %.1f\n", in, gr, m_skala,
          mb_kiri.thr[0], mb_kiri.thr[1], mb_kiri.thr[2], mb_kiri.auto_db);
  fclose(f);
  rename("/data/adb/karaoke/dbx_meter.tmp", "/data/adb/karaoke/dbx_meter.txt");
}
