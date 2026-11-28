/* Dumps the built-in RNNoise model (src/rnn_data.c) into the compact binary Mjolnir loads.
 * Layout, all integers little-endian:
 *   "RNNW", int32 version (1), int32 layer count (6)
 *   per layer, in the order input_dense, vad_gru, noise_gru, denoise_gru, denoise_output, vad_output:
 *     int8 kind (0 dense, 1 GRU), int8 activation (0 tanh, 1 sigmoid, 2 relu),
 *     int16 nb_inputs, int16 nb_neurons,
 *     int8 bias[g*N], int8 input_weights[M*g*N], and for a GRU int8 recurrent_weights[N*3N]
 *   where g is 1 for dense and 3 for GRU. Weights keep the C layout (index j*stride + i). */
#include <stdio.h>
#include "rnn.h"
#include "rnn_data.h"

extern const struct RNNModel rnnoise_model_orig;

static void put16(FILE *f, int v) { fputc(v & 0xff, f); fputc((v >> 8) & 0xff, f); }
static void put32(FILE *f, int v) { put16(f, v & 0xffff); put16(f, (v >> 16) & 0xffff); }

static void dense(FILE *f, const DenseLayer *l) {
  fputc(0, f); fputc(l->activation, f); put16(f, l->nb_inputs); put16(f, l->nb_neurons);
  fwrite(l->bias, 1, l->nb_neurons, f);
  fwrite(l->input_weights, 1, l->nb_inputs * l->nb_neurons, f);
}

static void gru(FILE *f, const GRULayer *l) {
  int n = l->nb_neurons;
  fputc(1, f); fputc(l->activation, f); put16(f, l->nb_inputs); put16(f, n);
  fwrite(l->bias, 1, 3 * n, f);
  fwrite(l->input_weights, 1, l->nb_inputs * 3 * n, f);
  fwrite(l->recurrent_weights, 1, n * 3 * n, f);
}

int main(int argc, char **argv) {
  const struct RNNModel *m = &rnnoise_model_orig;
  FILE *f;
  if (argc != 2) { fprintf(stderr, "usage: %s <out.bin>\n", argv[0]); return 1; }
  f = fopen(argv[1], "wb");
  if (!f) return 1;
  fputs("RNNW", f); put32(f, 1); put32(f, 6);
  dense(f, m->input_dense);
  gru(f, m->vad_gru);
  gru(f, m->noise_gru);
  gru(f, m->denoise_gru);
  dense(f, m->denoise_output);
  dense(f, m->vad_output);
  fclose(f);
  return 0;
}
