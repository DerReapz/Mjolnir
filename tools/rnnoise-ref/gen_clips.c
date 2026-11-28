/* Synthesises Mjolnir's RNNoise test clips deterministically: 48 kHz mono s16le, 3 s each.
 *   speech_fan.pcm      speech-like voice + fan noise (filtered pink and brown noise + mains hum)
 *   speech_keyboard.pcm speech-like voice + keyboard clicks + a faint room-noise floor
 *   noise_only.pcm      fan noise + a few clicks, no voice
 * The voice is a glottal pulse train (Rosenberg pulse, wandering pitch) through three formant
 * resonators whose targets move between vowels, cut into syllables by raised-cosine envelopes,
 * with a little breath noise. All randomness comes from a fixed-seed xorshift generator.
 * Usage: gen_clips <out dir> */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define RATE 48000
#define LEN (3 * RATE)
#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static unsigned int rng_state;
static double urand(void) { /* [-1, 1) */
  rng_state ^= rng_state << 13; rng_state ^= rng_state >> 17; rng_state ^= rng_state << 5;
  return (rng_state / 4294967296.0) * 2.0 - 1.0;
}

typedef struct { double b0, a1, a2, y1, y2; } Reson;
static void reson_set(Reson *r, double freq, double bw) {
  double rad = exp(-M_PI * bw / RATE);
  r->a1 = 2 * rad * cos(2 * M_PI * freq / RATE);
  r->a2 = -rad * rad;
  r->b0 = 1 - r->a1 - r->a2; /* unity gain at DC-ish, keeps levels sane */
}
static double reson_run(Reson *r, double x) {
  double y = r->b0 * x + r->a1 * r->y1 + r->a2 * r->y2;
  r->y2 = r->y1; r->y1 = y;
  return y;
}

static const double vowels[5][3] = {
  {730, 1090, 2440}, {270, 2290, 3010}, {300, 870, 2240}, {530, 1840, 2480}, {570, 840, 2410}
};

/* Adds a voice with peak amplitude about `level` (short scale) to out. */
static void add_voice(double *out, unsigned int seed, double level) {
  Reson f[3];
  double phase = 0, breath_lp = 0;
  double f0_base = 120 + 30 * ((seed % 7) / 6.0);
  int pos = (int)(0.25 * RATE);
  rng_state = seed;
  memset(f, 0, sizeof f);
  while (pos < LEN - RATE / 10) {
    int syl = (int)((0.17 + 0.08 * (urand() + 1) / 2) * RATE);
    int gap = (int)((0.04 + 0.12 * (urand() + 1) / 2) * RATE);
    int v0 = (int)((urand() + 1) * 2.5) % 5, v1 = (int)((urand() + 1) * 2.5) % 5;
    double peak = 0.6 + 0.4 * (urand() + 1) / 2;
    int i;
    if (pos + syl >= LEN) break;
    for (i = 0; i < syl; i++) {
      double t = (double)i / syl;
      double env = sin(M_PI * t); env = env * env * peak;
      double f0 = f0_base * (1 + 0.12 * sin(2 * M_PI * (pos + i) / (1.3 * RATE)) - 0.08 * t);
      double glot, x;
      int k;
      phase += f0 / RATE;
      if (phase >= 1) phase -= 1;
      /* Rosenberg glottal pulse: opening 0..0.4, closing 0.4..0.56, closed after. */
      if (phase < 0.4) glot = 0.5 * (1 - cos(M_PI * phase / 0.4));
      else if (phase < 0.56) glot = cos(M_PI * (phase - 0.4) / 0.32);
      else glot = 0;
      breath_lp = 0.7 * breath_lp + 0.3 * urand();
      x = glot - 0.5 + 0.08 * breath_lp;
      for (k = 0; k < 3; k++) {
        double fr = vowels[v0][k] + (vowels[v1][k] - vowels[v0][k]) * t;
        reson_set(&f[k], fr, 60 + 40 * k);
      }
      x = reson_run(&f[0], x) + 0.5 * reson_run(&f[1], x) + 0.25 * reson_run(&f[2], x);
      out[pos + i] += level * env * x;
    }
    pos += syl + gap;
  }
}

/* Fan: pink noise (Kellet filter) low-passed, brown noise, mains hum with harmonics. */
static void add_fan(double *out, unsigned int seed, double level) {
  double b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0, lp = 0, brown = 0;
  int i;
  rng_state = seed;
  for (i = 0; i < LEN; i++) {
    double w = urand(), pink;
    b0 = 0.99886 * b0 + w * 0.0555179; b1 = 0.99332 * b1 + w * 0.0750759;
    b2 = 0.96900 * b2 + w * 0.1538520; b3 = 0.86650 * b3 + w * 0.3104856;
    b4 = 0.55000 * b4 + w * 0.5329522; b5 = -0.7616 * b5 - w * 0.0168980;
    pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362; b6 = w * 0.115926;
    lp = 0.85 * lp + 0.15 * pink;
    brown = 0.995 * brown + 0.05 * urand();
    out[i] += level * (0.6 * lp + 0.8 * brown
        + 0.15 * sin(2 * M_PI * 100 * i / RATE) + 0.07 * sin(2 * M_PI * 200 * i / RATE)
        + 0.04 * sin(2 * M_PI * 300 * i / RATE + 0.5));
  }
}

/* Keyboard: short broadband bursts with fast exponential decay at irregular intervals. */
static void add_clicks(double *out, unsigned int seed, double level, double min_gap, double max_gap) {
  int pos;
  rng_state = seed;
  pos = (int)(0.1 * RATE);
  while (pos < LEN) {
    int len = (int)((0.005 + 0.010 * (urand() + 1) / 2) * RATE);
    double amp = level * (0.5 + 0.5 * (urand() + 1) / 2);
    double prev = 0, tau = len / 5.0;
    int i;
    for (i = 0; i < len && pos + i < LEN; i++) {
      double w = urand();
      double hp = w - 0.6 * prev; /* tilt towards the highs */
      prev = w;
      out[pos + i] += amp * exp(-i / tau) * hp;
    }
    pos += (int)((min_gap + (max_gap - min_gap) * (urand() + 1) / 2) * RATE);
  }
}

static void add_floor(double *out, unsigned int seed, double level) {
  double lp = 0;
  int i;
  rng_state = seed;
  for (i = 0; i < LEN; i++) { lp = 0.5 * lp + 0.5 * urand(); out[i] += level * lp; }
}

static int write_clip(const char *dir, const char *name, const double *x) {
  char path[4096];
  FILE *f;
  int i;
  snprintf(path, sizeof path, "%s/%s", dir, name);
  f = fopen(path, "wb");
  if (!f) { perror(path); return 1; }
  for (i = 0; i < LEN; i++) {
    double v = floor(x[i] + 0.5);
    short s;
    if (v > 32767) v = 32767;
    if (v < -32768) v = -32768;
    s = (short)v;
    fputc(s & 0xff, f); fputc((s >> 8) & 0xff, f);
  }
  fclose(f);
  return 0;
}

int main(int argc, char **argv) {
  static double a[LEN], b[LEN], c[LEN];
  if (argc != 2) { fprintf(stderr, "usage: %s <out dir>\n", argv[0]); return 1; }
  add_voice(a, 0x1234567u, 9000);
  add_fan(a, 0x2468ACEu, 1500);
  add_voice(b, 0x7654321u, 9000);
  add_clicks(b, 0x13579BDu, 5000, 0.08, 0.25);
  add_floor(b, 0x0F0F0F0u, 60);
  add_fan(c, 0x5A5A5A5u, 1500);
  add_clicks(c, 0x3C3C3C3u, 3000, 0.4, 0.9);
  return write_clip(argv[1], "speech_fan.pcm", a)
      || write_clip(argv[1], "speech_keyboard.pcm", b)
      || write_clip(argv[1], "noise_only.pcm", c);
}
