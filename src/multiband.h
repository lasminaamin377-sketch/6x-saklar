/* Compressor multiband + auto untuk vokal, dipindah ke C dari multiband.h (DBX).
   3 pita (crossover LR4), tanpa tambahan jeda. Di dalam sini skala suara 1.0 = penuh.
   Setelannya bagian dari dbx.txt. OFF = suara tidak disentuh. */
enum { MB_ON, MB_AUTO, MB_TARGET, MB_AMOUNT, MB_SIB, MB_LOW, MB_HIGH, MB_NOISE,
       MB_THR, MB_RATIO, MB_ATT, MB_REL, MB_KNEE, MB_MAKEUP, MB_N };

typedef struct { float b0, b1, b2, a1, a2, z1, z2; } Bq;
typedef struct { float ms, rms, atk, rel, gr, level; } Pita;
typedef struct {
  Bq lp1[2], hp1[2], lp2[2], hp2[2], apl[2], aph[2];
  Pita pita[3];
  float thr[3], avg[3], out_avg, full, aktif_dtk, auto_db, auto_lin;
  int avg_ada, ctr;
} Mb;

static float mb_lin(float db) { return expf(db * 0.11512925f); }

static void bq_atur(Bq *q, float f, int tinggi) {
  float w = 6.2831853f * f / 48000.f, cw = cosf(w), al = sinf(w) / (2.f * 0.70710678f), a0 = 1.f + al;
  if (tinggi) { q->b0 = (1.f + cw) * 0.5f / a0; q->b1 = -(1.f + cw) / a0; }
  else        { q->b0 = (1.f - cw) * 0.5f / a0; q->b1 = (1.f - cw) / a0; }
  q->b2 = q->b0; q->a1 = -2.f * cw / a0; q->a2 = (1.f - al) / a0;
}

static float bq(Bq *q, float x) {
  float y = q->b0 * x + q->z1;
  q->z1 = nol_kecil(q->b1 * x - q->a1 * y + q->z2);
  q->z2 = nol_kecil(q->b2 * x - q->a2 * y);
  return y;
}

static void mb_reset(Mb *m) {
  memset(m, 0, sizeof(*m));
  m->auto_lin = 1.f;
  for (int i = 0; i < 3; i++) m->thr[i] = -30.f;
}

/* koefisien; dipanggil hanya kalau ada angka yang berubah */
static void mb_siap(Mb *m, const float *p) {
  float lo = p[MB_LOW] < 60 ? 60 : p[MB_LOW] > 600 ? 600 : p[MB_LOW];
  float hi = p[MB_HIGH] < 1500 ? 1500 : p[MB_HIGH] > 12000 ? 12000 : p[MB_HIGH];
  for (int k = 0; k < 2; k++) {
    bq_atur(&m->lp1[k], lo, 0); bq_atur(&m->hp1[k], lo, 1);
    bq_atur(&m->lp2[k], hi, 0); bq_atur(&m->hp2[k], hi, 1);
    bq_atur(&m->apl[k], hi, 0); bq_atur(&m->aph[k], hi, 1);
  }
  float a = p[MB_ATT], r = p[MB_REL];
  float rms[3] = {10.f, 5.f, 2.f};
  float at[3] = {fmaxf(a * 2.f, 5.f), a, fmaxf(a * 0.3f, 0.5f)};
  float re[3] = {r * 1.5f, r, fmaxf(r * 0.4f, 20.f)};
  for (int i = 0; i < 3; i++) {
    m->pita[i].rms = expf(-1.f / (rms[i] * 0.001f * 48000.f));
    m->pita[i].atk = expf(-1.f / (fmaxf(at[i], 0.05f) * 0.001f * 48000.f));
    m->pita[i].rel = expf(-1.f / (fmaxf(re[i], 1.f) * 0.001f * 48000.f));
  }
}

static float pita_gain(Pita *b, float x, float thr, float rasio, float knee) {
  b->ms = nol_kecil(b->rms * b->ms + (1.f - b->rms) * x * x);
  b->level = 10.f * log10f(b->ms + 1e-12f);
  float over = b->level - thr, slope = 1.f / fmaxf(rasio, 1.f) - 1.f, mau;
  if (knee < 0.1f) mau = over > 0.f ? slope * over : 0.f;
  else if (over <= -0.5f * knee) mau = 0.f;
  else if (over >= 0.5f * knee) mau = slope * over;
  else { float t = over + 0.5f * knee; mau = slope * t * t / (2.f * knee); }
  b->gr = mau < b->gr ? b->atk * b->gr + (1.f - b->atk) * mau : b->rel * b->gr + (1.f - b->rel) * mau;
  return mb_lin(b->gr);
}

static void mb_kendali(Mb *m, const float *p, int aktif) {
  const float dt = 32 / 48000.f;
  if (p[MB_AUTO]) {
    if (aktif) {
      m->aktif_dtk += dt;
      float tau = 0.3f + fminf(1.7f, m->aktif_dtk * 0.5f), k = 1.f - expf(-dt / tau);
      for (int i = 0; i < 3; i++) {
        float lv = powf(10.f, m->pita[i].level * 0.1f);
        if (!m->avg_ada) m->avg[i] = lv; else m->avg[i] += k * (lv - m->avg[i]);
      }
      m->avg_ada = 1;
    }
    float a = fminf(fmaxf(p[MB_AMOUNT], 0), 100) * 0.01f, s = fminf(fmaxf(p[MB_SIB], 0), 100) * 0.01f;
    float tengah = 6.f - 8.f * a, off[3] = {tengah + 1.f, tengah, 5.f - 9.f * s};
    for (int i = 0; i < 3; i++)
      m->thr[i] = (m->avg_ada ? 10.f * log10f(m->avg[i] + 1e-12f) : -40.f) + off[i];
  } else {
    m->thr[0] = p[MB_THR] + 2.f; m->thr[1] = p[MB_THR]; m->thr[2] = p[MB_THR] - 2.f;
  }
  if (p[MB_AUTO] && aktif && m->avg_ada && m->out_avg > 1e-12f) {
    float perlu = fminf(fmaxf(p[MB_TARGET] - 10.f * log10f(m->out_avg + 1e-12f), -6.f), 18.f);
    float tau = perlu > m->auto_db ? 1.2f : 0.3f;
    m->auto_db += (1.f - expf(-dt / tau)) * (perlu - m->auto_db);
  } else if (!p[MB_AUTO]) {
    m->auto_db += (1.f - expf(-dt / 0.3f)) * (0.f - m->auto_db);
  }
  m->auto_lin = mb_lin(m->auto_db);
}

static float mb_proses(Mb *m, const float *p, float x) {
  float rendah0 = bq(&m->lp1[1], bq(&m->lp1[0], x));
  float sisa = bq(&m->hp1[1], bq(&m->hp1[0], x));
  float tengah = bq(&m->lp2[1], bq(&m->lp2[0], sisa));
  float tinggi = bq(&m->hp2[1], bq(&m->hp2[0], sisa));
  float rendah = bq(&m->apl[1], bq(&m->apl[0], rendah0)) + bq(&m->aph[1], bq(&m->aph[0], rendah0));

  m->full += (1.f - expf(-1.f / (0.010f * 48000.f))) * (x * x - m->full);
  int aktif = m->full > expf(p[MB_NOISE] * 0.23025851f);
  if (++m->ctr >= 32) { m->ctr = 0; mb_kendali(m, p, aktif); }

  float r = p[MB_RATIO], knee = p[MB_KNEE];
  float y = rendah * pita_gain(&m->pita[0], rendah, m->thr[0], fmaxf(1.5f, r * 0.6f), knee)
          + tengah * pita_gain(&m->pita[1], tengah, m->thr[1], r, knee)
          + tinggi * pita_gain(&m->pita[2], tinggi, m->thr[2], fminf(20.f, r * 1.5f), knee);
  if (aktif) m->out_avg += (1.f - expf(-1.f / (1.5f * 48000.f))) * (y * y - m->out_avg);
  return y * m->auto_lin * mb_lin(p[MB_MAKEUP]);
}

static Mb mb_kiri, mb_kanan;
static float mb_snap[MB_N];
static float mb_campur = 0.f;     /* 0 = dilewati, 1 = penuh (pindah 15 ms) */

/* sekali tiap putaran */
static void mb_putaran(const float *p) {
  if (p[MB_ON] > 0.5f && mb_campur <= 0.f) {
    mb_reset(&mb_kiri); mb_reset(&mb_kanan); mb_siap(&mb_kiri, p); mb_siap(&mb_kanan, p);
  } else if (p[MB_LOW] != mb_snap[MB_LOW] || p[MB_HIGH] != mb_snap[MB_HIGH] ||
             p[MB_ATT] != mb_snap[MB_ATT] || p[MB_REL] != mb_snap[MB_REL]) {
    mb_siap(&mb_kiri, p); mb_siap(&mb_kanan, p);
  }
  memcpy(mb_snap, p, sizeof(mb_snap));
}

/* mengembalikan redaman terdalam (dB) */
static float mb_mic(float *l, float *r, int stereo) {
  int on = mb_snap[MB_ON] > 0.5f;
  if (!on && mb_campur <= 0.f) return 0.f;
  mb_campur += on ? 1.f / 720.f : -1.f / 720.f;
  mb_campur = mb_campur > 1.f ? 1.f : mb_campur < 0.f ? 0.f : mb_campur;
  float yl = mb_proses(&mb_kiri, mb_snap, *l / 32768.f) * 32768.f;
  float yr = stereo ? mb_proses(&mb_kanan, mb_snap, *r / 32768.f) * 32768.f : yl;
  *l += (yl - *l) * mb_campur;
  *r += (yr - *r) * mb_campur;
  float red = 0.f;
  for (int i = 0; i < 3; i++) red = fmaxf(red, -mb_kiri.pita[i].gr);
  return red * mb_campur;
}
