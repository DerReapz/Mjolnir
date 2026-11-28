/* Reference driver for Mjolnir's Kotlin RNNoise port. Modelled on examples/rnnoise_demo.c:
 * reads 48 kHz mono s16le, converts each sample straight to a float in short scale, runs
 * rnnoise_process_frame on each 480-sample half and writes the output back as s16le.
 * Differences from the demo: every output half is written (the demo drops the first), the
 * float -> s16 conversion is clamped before truncation, and the per-half voice probability is
 * printed (one "%.6f" line per half) to the third argument. */
#include <stdio.h>
#include "rnnoise.h"

#define FRAME_SIZE 480

int main(int argc, char **argv) {
  int i;
  float x[FRAME_SIZE];
  FILE *f1, *fout, *fvad;
  DenoiseState *st;
  if (argc != 4) {
    fprintf(stderr, "usage: %s <in.pcm> <out.pcm> <vad.txt>\n", argv[0]);
    return 1;
  }
  st = rnnoise_create(NULL);
  f1 = fopen(argv[1], "rb");
  fout = fopen(argv[2], "wb");
  fvad = fopen(argv[3], "w");
  if (!f1 || !fout || !fvad) { fprintf(stderr, "cannot open files\n"); return 1; }
  while (1) {
    short tmp[FRAME_SIZE];
    float vad;
    if (fread(tmp, sizeof(short), FRAME_SIZE, f1) != FRAME_SIZE) break;
    for (i = 0; i < FRAME_SIZE; i++) x[i] = tmp[i];
    vad = rnnoise_process_frame(st, x, x);
    for (i = 0; i < FRAME_SIZE; i++) {
      float v = x[i];
      if (v > 32767.f) v = 32767.f;
      if (v < -32768.f) v = -32768.f;
      tmp[i] = (short)v;
    }
    fwrite(tmp, sizeof(short), FRAME_SIZE, fout);
    fprintf(fvad, "%.6f\n", vad);
  }
  rnnoise_destroy(st);
  fclose(f1);
  fclose(fout);
  fclose(fvad);
  return 0;
}
