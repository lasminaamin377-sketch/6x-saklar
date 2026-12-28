#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/ioctl.h>
#include <linux/input.h>
#include <sound/asound.h>
#include <unistd.h>
#include <tinyalsa/asoundlib.h>

#define N 128
#define CAP 48000

typedef struct {
  int16_t d[CAP*2];
  unsigned h, t;
  pthread_mutex_t mu;
} Ring;

static Ring lagu = { .mu = PTHREAD_MUTEX_INITIALIZER };
static Ring usb = { .mu = PTHREAD_MUTEX_INITIALIZER };
static Ring media_ring = { .mu = PTHREAD_MUTEX_INITIALIZER };
static int uac_card = 2;

/* 6 Parallel Comb + 3 All-Pass Lush Wet Reverb (48kHz) */
#define C1 1557
#define C2 1617
#define C3 1491
#define C4 1422
#define C5 1277
#define C6 1356
#define A1 225
#define A2 556
#define A3 441

static float cb1L[C1], cb2L[C2], cb3L[C3], cb4L[C4], cb5L[C5], cb6L[C6];
static float cb1R[C1+23], cb2R[C2+23], cb3R[C3+23], cb4R[C4+23], cb5R[C5+23], cb6R[C6+23];
static int ci1, ci2, ci3, ci4, ci5, ci6, ci1R, ci2R, ci3R, ci4R, ci5R, ci6R;
static float lp1L, lp2L, lp3L, lp4L, lp5L, lp6L, lp1R, lp2R, lp3R, lp4R, lp5R, lp6R;
static float prev_rL = 0.0f, prev_rR = 0.0f;
static float ap1L[A1], ap2L[A2], ap3L[A3], ap1R[A1+19], ap2R[A2+19], ap3R[A3+19];
static int ai1, ai2, ai3, ai1R, ai2R, ai3R;
static float comp_env = 0.0f;

static int cari_uac_card(void) {
  FILE *f = fopen("/proc/asound/cards", "r");
  if (!f) return 2;
  char line[256];
  int card = -1, found = 2;
  while (fgets(line, sizeof(line), f)) {
    int c;
    if (sscanf(line, " %d [", &c) == 1) card = c;
    if (card >= 0 && strstr(line, "UAC2Gadget")) { found = card; break; }
  }
  fclose(f);
  return found;
}

static struct pcm *buka(int card, int dev, int flags, int period, int count) {
  struct pcm_config c = {0};
  c.channels = 2; c.rate = 48000; c.format = PCM_FORMAT_S16_LE;
  c.period_size = period; c.period_count = count;
  for (;;) {
    int k = card < 0 ? cari_uac_card() : card;       /* < 0 = kartu USB, dicari ulang */
    struct pcm *p = pcm_open(k, dev, flags, &c);
    if (pcm_is_ready(p)) return p;
    fprintf(stderr, "buka %d,%d: %s\n", k, dev, pcm_get_error(p));
    pcm_close(p); sleep(1);
  }
}

static void isi(Ring *r, const int16_t *b, int n) {
  pthread_mutex_lock(&r->mu);
  for (int i = 0; i < n; i++, r->h++) {
    r->d[r->h%CAP*2] = b[i*2]; r->d[r->h%CAP*2+1] = b[i*2+1];
  }
  if (r->h - r->t > 8192) r->t = r->h - 4096;
  pthread_mutex_unlock(&r->mu);
}

static int ambil(Ring *r, int16_t *b, int n, int penuh) {
  pthread_mutex_lock(&r->mu);
  if (penuh && r->h - r->t < (unsigned)n) { pthread_mutex_unlock(&r->mu); return 0; }
  for (int i = 0; i < n; i++) {
    b[i*2] = b[i*2+1] = 0;
    if (r->t != r->h) {
      b[i*2] = r->d[r->t%CAP*2]; b[i*2+1] = r->d[r->t%CAP*2+1]; r->t++;
    }
  }
  pthread_mutex_unlock(&r->mu);
  return n;
}

static void *masuk(void *x) {
  int16_t b[N*2];
  struct pcm *p = buka(-1, 0, PCM_IN, 1024, 4);
  for (;;) {
    int n = pcm_readi(p, b, N);
    if (n <= 0) { pcm_close(p); usleep(100000); p = buka(-1, 0, PCM_IN, 1024, 4); continue; }
    isi(&lagu, b, n);
  }
  return x;
}

/* ===== MIK PUNYA JALUR SENDIRI =====
   Kalau mik tersentak (misalnya perekam video menekan REKAM), MEDIA, BALIK,
   monitor dan stream jalan terus. Mik disambung lagi sesudah keadaan tenang. */
#ifndef KARTU0
#define KARTU0 "/proc/asound/card0"
#endif
static Ring mik_ring = { .mu = PTHREAD_MUTEX_INITIALIZER };
static pthread_cond_t mik_ada;
static volatile int segarkan_mik = 0;
static unsigned long long rekam_awal = 0;   /* jalur rekam yang sudah terbuka sebelum kita */

/* jalur rekam mana saja yang sedang terbuka */
static unsigned long long jalur_rekam(void) {
  unsigned long long m = 0;
  for (int d = 0; d < 64; d++) {
    char nama[96], isinya[8] = {0};
    snprintf(nama, sizeof(nama), KARTU0 "/pcm%dc/sub0/status", d);
    int fd = open(nama, O_RDONLY);
    if (fd < 0) continue;
    if (read(fd, isinya, 6) > 0 && strncmp(isinya, "closed", 6)) m |= 1ULL << d;
    close(fd);
  }
  return m;
}

/* setelan chip yang sama dengan jalan.sh. Hanya dipasang saat tidak ada perekam lain. */
static void pasang_chip(void) {
  int r = system("t(){ /data/adb/karaoke/tinymix -D 0 set \"$@\" >/dev/null 2>&1; };"
         "t 9 16; t 57 16; t 68 36; t 69 36; t 72 37; t 73 37;"
         "t 76 1 1; t 77 37 37; t 186 UAIF0; t 204 1; t 211 1;"
         "t 60 12 12; t 63 174 174; t 93 0; t 141 1; t 178 SIFS0;"
         "t 308 1; t 313 1; t 357 1");
  (void)r;
}

/* ===== PENJAGA SAKLAR =====
   Android mematikan saklar jalur tiap ada kejadian (jack dicabut/dicolok, kamera).
   Penjaga TIDUR sampai kernel memberi tahu ada saklar berubah, menunggu tenang
   setengah detik, lalu memasang lagi yang berbeda dari jalan.sh. */
#ifndef KENDALI
#define KENDALI "/dev/snd/controlC0"
#endif
static volatile int mik_terbuka = 1;
typedef struct { int id, nilai; } Saklar;
static const Saklar S_EAR[] = {{60,12},{63,174},{93,0},{141,1},{178,1 /* SIFS0 */},{308,1},{313,1},{357,1}};
static const Saklar S_MIK[] = {{9,16},{57,16},{68,36},{69,36},{72,37},{73,37},{76,1},{77,37},
                              {186,8 /* UAIF0 */},{204,1},{211,1}};

static int periksa(struct mixer *m, const Saklar *t, int n, int pasang) {
  int salah = 0;
  for (int i = 0; i < n; i++) {
    struct mixer_ctl *c = mixer_get_ctl(m, t[i].id);
    if (!c) continue;
    unsigned banyak = mixer_ctl_get_num_values(c);
    for (unsigned k = 0; k < banyak; k++)
      if (mixer_ctl_get_value(c, k) != t[i].nilai) {
        salah++;
        if (pasang) mixer_ctl_set_value(c, k, t[i].nilai);
      }
  }
  return salah;
}

static void *penjaga(void *x) {
  struct mixer *m = mixer_open(0);
  int fd = open(KENDALI, O_RDONLY), ya = 1, tertunda = 0;
  if (!m || fd < 0) { printf("penjaga saklar tidak bisa jalan\n"); fflush(stdout); return x; }
  if (ioctl(fd, SNDRV_CTL_IOCTL_SUBSCRIBE_EVENTS, &ya) < 0) { perror("penjaga saklar"); }
  for (;;) {
    struct pollfd p = { .fd = fd, .events = POLLIN };
    struct snd_ctl_event ev;
    /* tidur tanpa batas; hanya kalau mik menunggu perekam selesai, bangun tiap detik */
    int r = poll(&p, 1, tertunda ? 1000 : -1);
    if (r < 0) { usleep(200000); continue; }
    if (r > 0) {                                     /* ada perubahan: tunggu tenang */
      int n = 0;
      do { if (read(fd, &ev, sizeof(ev)) <= 0) { usleep(200000); break; } }
      while (++n < 2000 && poll(&p, 1, 500) > 0);
    }
    if (periksa(m, S_EAR, sizeof(S_EAR) / sizeof(*S_EAR), 1)) {
      printf("saklar earphone dinyalakan lagi\n"); fflush(stdout);
    }
    tertunda = 0;
    if (periksa(m, S_MIK, sizeof(S_MIK) / sizeof(*S_MIK), 0)) {
      unsigned long long lain = jalur_rekam() & ~rekam_awal;
      if (mik_terbuka) lain &= ~(1ULL << 9);
      if (lain) tertunda = 1;                        /* ada perekam lain: jangan disentuh */
      else {
        periksa(m, S_MIK, sizeof(S_MIK) / sizeof(*S_MIK), 1);
        if (mik_terbuka) segarkan_mik = 1;           /* sambung ulang mik */
        printf("saklar mik dinyalakan lagi\n"); fflush(stdout);
      }
    }
  }
  return x;
}

static void *masuk_mik(void *x) {
  struct pcm *p = x;
  int16_t b[N*2];
  for (;;) {
    int n = segarkan_mik ? 0 : pcm_readi(p, b, N);
    if (n <= 0) {
      if (segarkan_mik) printf("perekam lain selesai, mik disegarkan\n");
      else printf("mik tersentak: %s\n", pcm_get_error(p));
      fflush(stdout);
      pcm_close(p);
      mik_terbuka = 0;
      for (int tenang = 0; tenang < 15; ) {          /* 1,5 detik tanpa perekam lain */
        usleep(100000);
        if (jalur_rekam() & ~rekam_awal) tenang = 0; else tenang++;
      }
      pasang_chip();
      p = buka(0, 9, PCM_IN, 256, 3);
      mik_terbuka = 1;
      segarkan_mik = 0;
      printf("mik disambung lagi\n"); fflush(stdout);
      continue;
    }
    isi(&mik_ring, b, n);
    pthread_cond_signal(&mik_ada);
  }
  return NULL;
}

/* 1 = dapat suara mik; 0 = mik sedang hilang, diisi hening dan putaran tetap jalan */
static int ambil_mik(int16_t *b) {
  static int hilang = 0;
  pthread_mutex_lock(&mik_ring.mu);
  if (!hilang && mik_ring.h - mik_ring.t < N) {
    struct timespec batas_;
    clock_gettime(CLOCK_MONOTONIC, &batas_);
    batas_.tv_nsec += 15000000;                       /* tunggu paling lama 15 ms */
    if (batas_.tv_nsec >= 1000000000) { batas_.tv_nsec -= 1000000000; batas_.tv_sec++; }
    while (mik_ring.h - mik_ring.t < N)
      if (pthread_cond_timedwait(&mik_ada, &mik_ring.mu, &batas_) == ETIMEDOUT) break;
  }
  hilang = mik_ring.h - mik_ring.t < N;
  if (!hilang && mik_ring.h - mik_ring.t > 1024) mik_ring.t = mik_ring.h - N;   /* jangan menumpuk */
  pthread_mutex_unlock(&mik_ring.mu);
  if (hilang) { memset(b, 0, N * 4); return 0; }
  ambil(&mik_ring, b, N, 0);
  return 1;
}

static void *masuk_media(void *x) {
  uint8_t raw[N*4];
  int off = 0;
  for (;;) {
    int fd = open("/data/adb/karaoke/media.fifo", O_RDONLY);
    if (fd < 0) { usleep(200000); continue; }
    off = 0;
    for (;;) {
      int r = read(fd, raw + off, sizeof(raw) - off);
      if (r <= 0) break;
      off += r;
      int frames = off / 4;
      if (frames > 0) {
        isi(&media_ring, (int16_t *)raw, frames);
        int rem = off % 4;
        for (int i = 0; i < rem; i++) raw[i] = raw[frames * 4 + i];
        off = rem;
      }
    }
    close(fd);
    usleep(50000);
  }
  return x;
}

static void *kirim(void *x) {
  int16_t b[N*2];
  usleep(250000);
  struct pcm *p = buka(-1, 0, PCM_OUT, 256, 4);
  for (;;) {
    /* buang antrean lama supaya jeda STREAM tidak menumpuk */
    pthread_mutex_lock(&usb.mu);
    if (usb.h - usb.t > 4096) usb.t = usb.h - 256;   /* tumpukan besar (saat START) */
    else if (usb.h - usb.t > 1024) usb.t++;          /* sedikit-sedikit, tak terdengar */
    pthread_mutex_unlock(&usb.mu);
    if (!ambil(&usb, b, N, 1)) { usleep(2000); continue; }
    if (pcm_writei(p, b, N) < 0) { pcm_close(p); usleep(100000); p = buka(-1, 0, PCM_OUT, 256, 4); }
  }
  return x;
}

/* angka sangat kecil (ekor gema yang hampir habis) dijadikan nol supaya tidak membebani CPU */
static float nol_kecil(float v) { return fabsf(v) < 1e-20f ? 0.f : v; }

#include "dbx.h"

static float comb_proc(float in, float *buf, int *idx, int len, float *lp, float fb, float damp) {
  float out = buf[*idx];
  *lp = nol_kecil(out * (1.0f - damp) + (*lp) * damp);
  buf[*idx] = nol_kecil(in + (*lp) * fb);
  if (++(*idx) >= len) *idx = 0;
  return out;
}

static float allpass_proc(float in, float *buf, int *idx, int len) {
  float b = buf[*idx];
  float out = -in + b;
  buf[*idx] = nol_kecil(in + b * 0.55f);
  if (++(*idx) >= len) *idx = 0;
  return out;
}

/* ===== REVERB ADVANCE: tersendiri, serba otomatis ===== */
#define PD 960   /* gema menyusul 20 ms; suara asli tidak tertunda */
static const int AL[2][6] = {{1557,1617,1491,1422,1277,1356},{1580,1640,1514,1445,1300,1379}};
static const int PL[2][2] = {{225,556},{244,575}};
static float ac[2][6][1700], alp[2][6], aap[2][2][600], apd[2][PD];
static int ai[2][6], api[2][2], pdi;

static void reverb_adv(float *l, float *r, float wet, float gerbang) {
  static float fb[2][6], lp_in[2], cepat, lambat, t60 = 1.8f, mau_t60 = 1.8f, level = 1.0f;
  static int sejak = 48000, hitung = 0;
  float p = fabsf(*l) > fabsf(*r) ? fabsf(*l) : fabsf(*r);
  cepat = p > cepat ? p : cepat * 0.998f;                 /* lepas ~10 ms */
  lambat += (cepat - lambat) * 0.0007f;                   /* ~30 ms */
  if (sejak < 96000) sejak++;
  /* awal suku kata: di atas -35 dB, melonjak, minimal 100 ms dari yang lalu */
  if (cepat > 580.0f && cepat > lambat * 1.8f && sejak > 4800) {
    float x = (sejak / 48.0f - 200.0f) / 400.0f;          /* 200 ms = cepat, 600 ms = lambat */
    x = x < 0 ? 0 : x > 1 ? 1 : x;
    mau_t60 += ((1.0f + 1.8f * x) - mau_t60) * 0.5f;
    sejak = 0;
  } else if (sejak > 28800 && cepat > 580.0f) mau_t60 = 2.8f;   /* nada panjang */
  t60 += (mau_t60 - t60) * 0.00004f;                      /* berubah halus ~0,5 detik */
  if (hitung-- <= 0) {
    hitung = 480;
    for (int c = 0; c < 2; c++)
      for (int i = 0; i < 6; i++) fb[c][i] = powf(10.0f, -3.0f * AL[c][i] / (t60 * 48000.0f));
  }
  /* keras (> -24 dB): gema merunduk; pelan: lembut; jeda: mengembang */
  float mau = cepat > 2070.0f ? 0.5f : cepat > 580.0f ? 0.7f : 1.0f;
  level += (mau - level) * (mau < level ? 0.0021f : 0.00007f);
  float tajam = (cepat > 2000.0f && cepat > lambat * 5.0f) ? 0.4f : 1.0f;
  float in[2] = {*l, *r}, out[2];
  for (int c = 0; c < 2; c++) {
    lp_in[c] = nol_kecil(lp_in[c] + (in[c] * gerbang * tajam - lp_in[c]) * 0.55f);   /* desis diredam (~6 kHz) */
    float v = apd[c][pdi] * 0.22f;
    apd[c][pdi] = lp_in[c];
    float y = 0;
    for (int i = 0; i < 6; i++) y += comb_proc(v, ac[c][i], &ai[c][i], AL[c][i], &alp[c][i], fb[c][i], 0.25f);
    for (int i = 0; i < 2; i++) y = allpass_proc(y, aap[c][i], &api[c][i], PL[c][i]);
    out[c] = y;
  }
  if (++pdi >= PD) pdi = 0;
  *l += out[0] * wet * level;
  *r += out[1] * wet * level;
}

static int16_t batas(int v) { return v > 32767 ? 32767 : v < -32768 ? -32768 : v; }
static int skala_led(int puncak) { int s = puncak * 100 / 32767; return s > 100 ? 100 : s; }

/* PENGAMAN PECAH: tanpa jeda. Hanya bekerja kalau jumlah suara melewati batas 16-bit;
   selain itu angkanya tidak diubah sama sekali. */
static void aman(int *l, int *r, float *g) {
  int a = abs(*l), b = abs(*r), p = a > b ? a : b;
  if (*g < 1.0f) { *g += (1.0f - *g) * 0.0002f; if (*g > 0.999f) *g = 1.0f; }   /* lepas ~100 ms */
  if (p * *g > 32767.0f) *g = 32767.0f / p;
  if (*g < 1.0f) { *l = (int)(*l * *g); *r = (int)(*r * *g); }
}

/* earphone bermasalah: tutup dan buka ulang di sini, supaya putaran mic dan STREAM tidak berhenti */
static struct pcm *mon_baru = NULL;

static void *pulihkan_mon(void *lama) {
  pcm_close((struct pcm *)lama);
  sleep(1);
  struct pcm *p = buka(0, 0, PCM_OUT, 256, 4);
  __atomic_store_n(&mon_baru, p, __ATOMIC_RELEASE);
  printf("earphone tersambung lagi\n"); fflush(stdout);
  return NULL;
}

static volatile int v_balik, v_mik, v_media, v_mon, v_stream;
static volatile int led_on = 1;
static volatile int p_comp = 40, p_rev_wet = 55, p_rev_room = 75, p_mic_stereo = 0;
static volatile int led_balik, led_mik, led_media, led_mon, led_stream;

/* BOOST MIC (penguat otomatis), dibaca dari boost.txt: on kekuatan */
static volatile int boost_on = 0, boost_kuat = 50;

static void baca_boost(void) {
  int on, k;
  FILE *f = fopen("/data/adb/karaoke/boost.txt", "r");
  if (!f) return;
  if (fscanf(f, "%d %d", &on, &k) == 2) { boost_on = on; boost_kuat = k; }
  fclose(f);
}

static float lunak(float v) {
  float a = fabsf(v);
  if (a <= 26000.0f) return v;
  a = 26000.0f + 6700.0f * tanhf((a - 26000.0f) / 6700.0f);
  return v < 0 ? -a : a;
}

/* tanpa lookahead: tidak menambah jeda */
static void boost_mic(float *l, float *r) {
  static float g = 1.0f;
  static int tahan = 0;
  if (!boost_on) { g = 1.0f; return; }
  float p = fabsf(*l) > fabsf(*r) ? fabsf(*l) : fabsf(*r);
  float maks = powf(10.0f, boost_kuat * 0.3f / 20.0f);  /* 0..30 dB */
  float mau = 14000.0f / (p + 1.0f);
  if (mau > maks) mau = maks;
  if (mau < 1.0f) mau = 1.0f;
  if (mau < g) { g += (mau - g) * 0.014f; tahan = 14400; }  /* turun ~1,5 ms, tahan 300 ms */
  else if (tahan > 0) tahan--;
  else g += (mau - g) * 0.000014f;                          /* naik ~1,5 detik */
  *l = lunak(*l * g);
  *r = lunak(*r * g);
}

/* mode reverb, dibaca dari rev.txt: 0 biasa, 1 advance, 2 off */
static volatile int rev_mode = 0;

static void baca_rev(void) {
  int m;
  FILE *f = fopen("/data/adb/karaoke/rev.txt", "r");
  if (!f) return;
  if (fscanf(f, "%d", &m) == 1) rev_mode = m;
  fclose(f);
}

/* kompresor rinci, dibaca dari komp.txt:
   on, titik(dB x10), rasio(x10), penguatan(dB x10), attack(ms x10), release(ms x10)
   KOSONG = slider belum disentuh, pakai rumus v6 dari p_comp */
#define KOSONG -100000
static volatile int k_on = KOSONG, k_thr = KOSONG, k_rasio = KOSONG,
                    k_makeup = KOSONG, k_att = KOSONG, k_rel = KOSONG;

static void baca_komp(void) {
  int v[6], i;
  FILE *f = fopen("/data/adb/karaoke/komp.txt", "r");
  if (!f) return;
  for (i = 0; i < 6 && fscanf(f, "%d", &v[i]) == 1; i++);
  fclose(f);
  if (i < 6) return;
  k_on = v[0]; k_thr = v[1]; k_rasio = v[2]; k_makeup = v[3]; k_att = v[4]; k_rel = v[5];
}

/* GATE + LOW CUT (dari effects.h DBX: HighPass + Gate), dibaca dari gate.txt: on ambang(dB)
   Tanpa tambahan jeda. Saat OFF suara tidak disentuh sama sekali. */
static volatile int gate_on = 0, gate_db = -55, gate_hpf = 100, gate_rel = 200;

static void baca_gate(void) {
  int on, db, hp = 100, rl = 200;
  FILE *f = fopen("/data/adb/karaoke/gate.txt", "r");
  if (!f) return;
  if (fscanf(f, "%d %d %d %d", &on, &db, &hp, &rl) >= 2) {
    gate_on = on; gate_db = db < -80 ? -80 : db > -20 ? -20 : db;
    gate_hpf = hp < 40 ? 40 : hp > 300 ? 300 : hp;
    gate_rel = rl < 20 ? 20 : rl > 1000 ? 1000 : rl;
  }
  fclose(f);
}

static void gate_mic(float *l, float *r) {
  static float campur = 0.f;                       /* 0 = lurus, 1 = gate penuh (pindah 15 ms) */
  static float b0, b1, a1, a2, atk, rel, env_rel;  /* dihitung sekali */
  static float z1[2], z2[2], env, gain = 1.f, hold, ambang;
  static int siap = 0, buka_ = 1, db_lama = 0, hp_lama = 0, rl_lama = 0;
  int hp = gate_hpf, rl = gate_rel;
  int on = gate_on, db = gate_db;
  if (!on && campur <= 0.f) return;
  if (!siap || hp != hp_lama || rl != rl_lama) {   /* high-pass Butterworth */
    float w = 6.2831853f * hp / 48000.f, cw = cosf(w), al = sinf(w) / (2.f * 0.70710678f), a0 = 1.f + al;
    b0 = (1.f + cw) * 0.5f / a0; b1 = -(1.f + cw) / a0;
    a1 = -2.f * cw / a0; a2 = (1.f - al) / a0;
    atk = expf(-1.f / (0.001f * 48000.f));
    rel = expf(-1.f / (rl * 0.001f * 48000.f));
    env_rel = expf(-1.f / (0.030f * 48000.f));
    siap = 1; hp_lama = hp; rl_lama = rl;
  }
  if (campur <= 0.f) { z1[0] = z1[1] = z2[0] = z2[1] = 0.f; env = 0.f; gain = 1.f; hold = 0.f; buka_ = 1; }
  if (db != db_lama) { db_lama = db; ambang = 32768.f * powf(10.f, db / 20.f); }
  float u[2] = {*l, *r}, y[2];
  for (int c = 0; c < 2; c++) {
    y[c] = b0 * u[c] + z1[c];
    z1[c] = nol_kecil(b1 * u[c] - a1 * y[c] + z2[c]);
    z2[c] = nol_kecil(b0 * u[c] - a2 * y[c]);
  }
  float p = fabsf(y[0]) > fabsf(y[1]) ? fabsf(y[0]) : fabsf(y[1]);
  env = p > env ? p : env_rel * env + (1.f - env_rel) * p;
  if (env > ambang) { buka_ = 1; hold = 0.060f * 48000.f; }
  else if (env < ambang * 0.7f) { if (hold > 0.f) hold -= 1.f; else buka_ = 0; }
  float mau = buka_ ? 1.f : 0.0056f;               /* tertutup = ditekan ~45 dB */
  gain = mau > gain ? atk * gain + (1.f - atk) * mau : rel * gain + (1.f - rel) * mau;
  campur += on ? 1.f / 720.f : -1.f / 720.f;
  campur = campur > 1.f ? 1.f : campur < 0.f ? 0.f : campur;
  *l += (y[0] * gain - *l) * campur;
  *r += (y[1] * gain - *r) * campur;
}

/* waktu olah terlama per putaran (mikrodetik); jatah 2667. Hanya mengukur. */
static volatile unsigned olah_kini = 0, olah_puncak = 0;

/* penunjuk antrean (ms), hanya hidup saat lampu indikator hidup; tidak mengubah suara */
#define ANTRE "/data/adb/karaoke/antre.txt"

static unsigned antre_ms(Ring *r) {
  pthread_mutex_lock(&r->mu);
  unsigned n = r->h - r->t;
  pthread_mutex_unlock(&r->mu);
  return n / 48;
}

static void catat_antre(void) {
  static int hitung = 0, mati = 0;
  static unsigned puncak[3];
  if (!led_on) {
    if (!mati) {
      FILE *f = fopen(ANTRE, "w");
      if (f) { fprintf(f, "ANTREAN: mati (LED OFF)\n"); fclose(f); }
      mati = 1; hitung = 0; puncak[0] = puncak[1] = puncak[2] = 0;
    }
    return;
  }
  if (mati) { unlink(ANTRE); mati = 0; }
  unsigned a[3] = { antre_ms(&lagu), antre_ms(&media_ring), antre_ms(&usb) };
  hitung++;
  if (hitung <= 50) return;                 /* lewati sekitar 3 detik pertama */
  for (int i = 0; i < 3; i++) if (a[i] > puncak[i]) puncak[i] = a[i];
  if (hitung % 16) return;                  /* tulis sekitar 1 kali per detik */
  FILE *f = fopen(ANTRE ".tmp", "w");
  if (!f) return;
  fprintf(f, "ANTREAN ms (kini/puncak)\nBALIK %u/%u  MEDIA %u/%u  STREAM %u/%u\n",
          a[0], puncak[0], a[1], puncak[1], a[2], puncak[2]);
  fprintf(f, "OLAH us (kini/puncak) %u/%u dari 2667\n", olah_kini, olah_puncak);
  olah_kini = 0;
  fclose(f);
  rename(ANTRE ".tmp", ANTRE);
}

/* cadangan BALIK. Suara dari USB datang per gumpalan 1024 sampel (21 ms).
   Habis kosong: tunggu terisi 2 gumpalan. Menipis: isi ulang halus (ulang 1 sampel
   tiap 4 putaran) sampai titik terendahnya kembali sekitar 20 ms. */
#define BALIK_MULAI 2048
#define BALIK_LANTAI 960
static int balik_siap(unsigned n) {
  static unsigned terendah = ~0u, tambah = 0;
  static int putaran = 0, tunggu = 1;
  int siap = 1;
  pthread_mutex_lock(&lagu.mu);
  unsigned ada = lagu.h - lagu.t;
  if (tunggu && ada >= BALIK_MULAI) { tunggu = 0; terendah = ~0u; putaran = 0; tambah = 0; }
  else if (!tunggu && ada < n) tunggu = 1;
  if (tunggu) siap = 0;
  else {
    if (ada < terendah) terendah = ada;
    if (++putaran >= 750) {                     /* 2 detik */
      tambah = terendah < BALIK_LANTAI - 192 ? BALIK_LANTAI - terendah : 0;
      terendah = ~0u;
      putaran = 0;
    }
    if (tambah && !(putaran & 3) && lagu.t) { lagu.t--; tambah--; }
  }
  pthread_mutex_unlock(&lagu.mu);
  return siap;
}

static void *kontrol(void *x) {
  unlink(ANTRE);
  for (;;) {
    FILE *f = fopen("/data/adb/karaoke/vol.txt", "r");
    if (f) {
      int a, b, c, d, e, g = 1, cp = 40, rw = 55, rr = 75, ms = 0;
      int cnt = fscanf(f, "%d %d %d %d %d %d %d %d %d %d", &a, &b, &c, &d, &e, &g, &cp, &rw, &rr, &ms);
      if (cnt >= 5) {
        v_balik = a; v_mik = b; v_media = c; v_mon = d; v_stream = e;
        if (cnt >= 6) led_on = g;
        if (cnt >= 9) { p_comp = cp; p_rev_wet = rw; p_rev_room = rr; }
        if (cnt >= 10) p_mic_stereo = ms;
      }
      fclose(f);
    }
    baca_boost();
    baca_gate();
    baca_dbx();
    baca_rev();
    baca_komp();
    catat_antre();
    if (led_on) {
      catat_dbx();
      FILE *m = fopen("/data/adb/karaoke/meter.tmp", "w");
      if (m) {
        fprintf(m, "%d %d %d %d %d\n", led_balik, led_mik, led_media, led_mon, led_stream);
        fclose(m);
        rename("/data/adb/karaoke/meter.tmp", "/data/adb/karaoke/meter.txt");
      }
    }
    usleep(60000);
  }
  return x;
}

/* ===== PENAHAN JACK =====
   Laporan jack ditahan (EVIOCGRAB) supaya Android tidak tahu earphone dicolok,
   jadi tidak pindah jalur. Hanya mulai menahan saat jack kosong. Mixer mati =
   otomatis lepas. Saklar: tahan.txt (1 nyala), diatur aplikasi. */
#define TAHAN "/data/adb/karaoke/tahan.txt"

static int buka_jack(void) {
  for (int i = 0; i < 32; i++) {
    char jalur[32], nama[128] = {0};
    snprintf(jalur, sizeof(jalur), "/dev/input/event%d", i);
    int fd = open(jalur, O_RDONLY);
    if (fd < 0) continue;
    if (ioctl(fd, EVIOCGNAME(sizeof(nama) - 1), nama) >= 0 && strstr(nama, "Headset Jack")) return fd;
    close(fd);
  }
  return -1;
}

static void *penahan_jack(void *x) {
  int fd = -1, kosong = 0;
  for (;;) {
    usleep(500000);
    int mau = 0;
    FILE *f = fopen(TAHAN, "r");
    if (f) { if (fscanf(f, "%d", &mau) != 1) mau = 0; fclose(f); }
    if (mau != 1) {
      if (fd >= 0) { close(fd); fd = -1; printf("jack dilepas\n"); fflush(stdout); }
      kosong = 0;
      continue;
    }
    if (fd >= 0) continue;                       /* sudah ditahan */
    int j = buka_jack();
    if (j < 0) continue;
    unsigned long sw[4] = {0};
    if (ioctl(j, EVIOCGSW(sizeof(sw)), sw) < 0 || (sw[0] & (1UL << SW_HEADPHONE_INSERT))) kosong = 0;
    else kosong++;
    if (kosong >= 4 && ioctl(j, EVIOCGRAB, 1) == 0) { fd = j; printf("jack ditahan\n"); fflush(stdout); }
    else close(j);
  }
  return x;
}

int main(int argc, char **argv) {
  nice(-19);
  uac_card = cari_uac_card();
  v_balik    = argc > 1 ? atoi(argv[1]) : 60;
  v_mik      = argc > 2 ? atoi(argv[2]) : 100;
  v_media    = argc > 3 ? atoi(argv[3]) : 80;
  v_mon      = argc > 4 ? atoi(argv[4]) : 100;
  v_stream   = argc > 5 ? atoi(argv[5]) : 100;
  led_on     = argc > 6 ? atoi(argv[6]) : 1;
  p_comp     = argc > 7 ? atoi(argv[7]) : 40;
  p_rev_wet  = argc > 8 ? atoi(argv[8]) : 55;
  p_rev_room   = argc > 9 ? atoi(argv[9]) : 75;
  p_mic_stereo = argc > 10 ? atoi(argv[10]) : 0;

  int16_t mic[N*2], balik[N*2], media[N*2], out_mon[N*2], out_usb[N*2];
  int pk_balik = 0, pk_mik = 0, pk_media = 0, pk_mon = 0, pk_stream = 0;
  int hitung_led = 0;
  float g_mon = 1.0f, g_str = 1.0f;
  struct pcm *mon_rusak = NULL;

  rekam_awal = jalur_rekam();
  unlink(TAHAN);                                 /* tiap START: penahan mati */
  { pthread_t j; pthread_create(&j, NULL, penahan_jack, NULL); }
  { pthread_condattr_t at; pthread_condattr_init(&at);
    pthread_condattr_setclock(&at, CLOCK_MONOTONIC); pthread_cond_init(&mik_ada, &at); }

  pthread_t a, b, c, d, e;
  pthread_create(&a, NULL, masuk, NULL);
  pthread_create(&b, NULL, kirim, NULL);
  pthread_create(&c, NULL, kontrol, NULL);
  pthread_create(&d, NULL, masuk_media, NULL);

  struct pcm *in = buka(0, 9, PCM_IN, 256, 3);
  struct pcm *mon = buka(0, 0, PCM_OUT, 256, 4);

  printf("MIXERKE Wet Reverb (uac=%d): comp=%d%% rev=%d%% room=%d%%\n",
         uac_card, p_comp, p_rev_wet, p_rev_room);
  fflush(stdout);
  pthread_create(&e, NULL, masuk_mik, in);
  { pthread_t j; pthread_create(&j, NULL, penjaga, NULL); }

  for (;;) {
    int mik_ada_ = ambil_mik(mic);
    int n = N;

    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);

    if (balik_siap(n)) ambil(&lagu, balik, n, 0);
    else memset(balik, 0, n * 4);
    ambil(&media_ring, media, n, 0);

    int hitung_peak = led_on;
    float comp_amt = p_comp / 100.0f;
    float thresh = 22000.0f - comp_amt * 15000.0f;
    float makeup = 1.0f + comp_amt * 0.85f;
    float rasio = 1.0f + comp_amt * 5.0f;
    float a_lama = 0.85f, a_baru = 0.15f, r_lama = 0.9985f, r_baru = 0.0015f;
    int komp_on = p_comp > 0;
    { int v;
      if ((v = k_on) != KOSONG) komp_on = v;
      if ((v = k_thr) != KOSONG) thresh = 32767.0f * powf(10.0f, v / 200.0f);
      if ((v = k_rasio) != KOSONG && v >= 10) rasio = v / 10.0f;
      if ((v = k_makeup) != KOSONG) makeup = powf(10.0f, v / 200.0f);
      if ((v = k_att) != KOSONG && v > 0) { a_baru = 1.0f - expf(-1.0f / (v * 4.8f)); a_lama = 1.0f - a_baru; }
      if ((v = k_rel) != KOSONG && v > 0) { r_baru = 1.0f - expf(-1.0f / (v * 4.8f)); r_lama = 1.0f - r_baru; }
    }
    float wet = (p_rev_wet / 100.0f) * 0.85f;
    float fb  = 0.78f + (p_rev_room / 100.0f) * 0.18f;
    float damp = 0.04f;

    dbx_putaran(p_mic_stereo == 2);

    for (int i = 0; i < n; i++) {
      float sL, sR;
      if (p_mic_stereo == 1) {
        sL = sR = (float)mic[i*2];
      } else if (p_mic_stereo == 2) {
        sL = (float)mic[i*2];
        sR = (float)mic[i*2+1];
      } else {
        sL = sR = (float)mic[i*2+1];
      }

      dbx_masuk(&sL, &sR);
      { float a = fmaxf(fabsf(sL), fabsf(sR)); if (a > m_in) m_in = a; }
      gate_mic(&sL, &sR);
      /* REVERB ADVANCE: baca level mentah (sebelum booster), -45 dB = 184 */
      static float env_raw = 0.0f, gerbang = 1.0f;
      float pr = fabsf(sL) > fabsf(sR) ? fabsf(sL) : fabsf(sR);
      env_raw = pr > env_raw ? pr : env_raw * 0.9995f;
      gerbang += ((env_raw < 184.0f ? 0.0f : 1.0f) - gerbang) * 0.002f;

      boost_mic(&sL, &sR);

      dbx_skala(&sL, &sR);
      m_skala = dx.p[D_SK_ON] > 0.5f ? dx.sk_db : 0.f;
      float sblm_l = sL, sblm_r = sR;

      if (komp_on) {
        float peak = fabsf(sL) > fabsf(sR) ? fabsf(sL) : fabsf(sR);
        if (peak > comp_env) comp_env = a_lama * comp_env + a_baru * peak;
        else comp_env = r_lama * comp_env + r_baru * peak;

        float gain = 1.0f;
        if (comp_env > thresh) {
          float over = comp_env - thresh;
          float target = thresh + over / rasio;
          gain = target / (comp_env + 1.0f);
        }
        sL = sL * gain * makeup;
        sR = sR * gain * makeup;
      }

      { float lama_l = sL, lama_r = sR; sL = sblm_l; sR = sblm_r; dbx_komp(&sL, &sR, lama_l, lama_r); }
      dx.red += mb_mic(&sL, &sR, p_mic_stereo == 2);

      if (rev_mode == 1) {
        reverb_adv(&sL, &sR, wet, gerbang);
      } else if (rev_mode == 0 && p_rev_wet > 0) {
        float inL = sL * 0.22f;
        float inR = sR * 0.22f;

        float rL = comb_proc(inL, cb1L, &ci1, C1, &lp1L, fb, damp)
                 + comb_proc(inL, cb2L, &ci2, C2, &lp2L, fb, damp)
                 + comb_proc(inL, cb3L, &ci3, C3, &lp3L, fb, damp)
                 + comb_proc(inL, cb4L, &ci4, C4, &lp4L, fb, damp)
                 + comb_proc(inL, cb5L, &ci5, C5, &lp5L, fb, damp)
                 + comb_proc(inL, cb6L, &ci6, C6, &lp6L, fb, damp);

        float rR = comb_proc(inR, cb1R, &ci1R, C1+23, &lp1R, fb, damp)
                 + comb_proc(inR, cb2R, &ci2R, C2+23, &lp2R, fb, damp)
                 + comb_proc(inR, cb3R, &ci3R, C3+23, &lp3R, fb, damp)
                 + comb_proc(inR, cb4R, &ci4R, C4+23, &lp4R, fb, damp)
                 + comb_proc(inR, cb5R, &ci5R, C5+23, &lp5R, fb, damp)
                 + comb_proc(inR, cb6R, &ci6R, C6+23, &lp6R, fb, damp);

        rL = allpass_proc(rL, ap1L, &ai1, A1);
        rL = allpass_proc(rL, ap2L, &ai2, A2);
        rL = allpass_proc(rL, ap3L, &ai3, A3);

        rR = allpass_proc(rR, ap1R, &ai1R, A1+19);
        rR = allpass_proc(rR, ap2R, &ai2R, A2+19);
        rR = allpass_proc(rR, ap3R, &ai3R, A3+19);

        /* High-Frequency Air/Shimmer Exciter (nyesss/ssss) pada ekor reverb */
        float airL = rL - prev_rL; prev_rL = rL;
        float airR = rR - prev_rR; prev_rR = rR;
        sL += (rL + airL * 0.65f) * wet;
        sR += (rR + airR * 0.65f) * wet;
      }

      dbx_akhir(&sL, &sR);

      static int g[5] = {-1, -1, -1, -1, -1};
      {
        int mau[5] = {v_balik, v_mik, v_media, v_mon, v_stream};
        for (int k = 0; k < 5; k++) {
          if (g[k] < 0) g[k] = mau[k];
          else if (g[k] < mau[k]) g[k]++;
          else if (g[k] > mau[k]) g[k]--;
        }
      }

      int bL = balik[i*2]   * g[0] / 100;
      int bR = balik[i*2+1] * g[0] / 100;

      int mL = ((int)sL)    * g[1] / 100;
      int mR = ((int)sR)    * g[1] / 100;

      int dL = media[i*2]   * g[2] / 100;
      int dR = media[i*2+1] * g[2] / 100;

      int monL = (bL + mL + dL) * g[3] / 100;
      int monR = (bR + mR + dR) * g[3] / 100;

      int strL = (mL + dL) * g[4] / 100;
      int strR = (mR + dR) * g[4] / 100;

      aman(&monL, &monR, &g_mon);
      aman(&strL, &strR, &g_str);

      out_mon[i*2]   = batas(monL);
      out_mon[i*2+1] = batas(monR);
      out_usb[i*2]   = batas(strL);
      out_usb[i*2+1] = batas(strR);

      if (hitung_peak) {
        int ab = abs((bL + bR) / 2); if (ab > pk_balik)  pk_balik  = ab;
        int am = abs((mL + mR) / 2); if (am > pk_mik)    pk_mik    = am;
        int ad = abs((dL + dR) / 2); if (ad > pk_media)  pk_media  = ad;
        int ao = abs((out_mon[i*2] + out_mon[i*2+1]) / 2); if (ao > pk_mon)    pk_mon    = ao;
        int as = abs((out_usb[i*2] + out_usb[i*2+1]) / 2); if (as > pk_stream) pk_stream = as;
      }
    }

    isi(&usb, out_usb, n);

    clock_gettime(CLOCK_MONOTONIC, &t1);
    if (led_on) {
      unsigned us = (t1.tv_sec - t0.tv_sec) * 1000000 + (t1.tv_nsec - t0.tv_nsec) / 1000;
      static int lewati = 1125;                    /* 3 detik pertama tidak dihitung */
      if (lewati > 0) lewati--;
      else {
        if (us > olah_kini) olah_kini = us;
        if (us > olah_puncak) olah_puncak = us;
      }
    }
    if (!mon && !mon_rusak) mon = __atomic_exchange_n(&mon_baru, NULL, __ATOMIC_ACQUIRE);
    if (mon && pcm_writei(mon, out_mon, n) < 0) {
      printf("earphone error: %s\n", pcm_get_error(mon)); fflush(stdout);
      mon_rusak = mon; mon = NULL;
    }
    if (!mik_ada_ && !mon) usleep(2667);           /* tidak ada pengatur waktu: jangan berputar liar */
    if (mon_rusak) {                               /* kalau jalur gagal dibuat, dicoba lagi */
      pthread_t t;
      if (pthread_create(&t, NULL, pulihkan_mon, mon_rusak) == 0) { pthread_detach(t); mon_rusak = NULL; }
    }

    if (hitung_peak) {
      hitung_led += n;
      if (hitung_led >= 2880) {
        led_balik  = skala_led(pk_balik);
        led_mik    = skala_led(pk_mik);
        led_media  = skala_led(pk_media);
        led_mon    = skala_led(pk_mon);
        led_stream = skala_led(pk_stream);
        hitung_led = 0;
        pk_balik = pk_mik = pk_media = pk_mon = pk_stream = 0;
      }
    }
  }
}
