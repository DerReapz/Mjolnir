# RNNoise reference data

Mjolnir's noise removal (`relay-client/.../voice/denoise/`) is a Kotlin port of classic RNNoise 0.1
([xiph/rnnoise](https://github.com/xiph/rnnoise), BSD-3-Clause). It is pinned to the commit in `COMMIT`, which is
the last commit before the 2024 rewrite and still has the GRU model in `src/rnn_data.c`. This folder rebuilds,
from that commit, everything the port is checked against.

## Regenerate

```sh
tools/rnnoise-ref/build.sh            # needs git, gcc, and network access to github.com
RNNOISE_WORK=/tmp/rn tools/rnnoise-ref/build.sh   # reuse a clone/build dir
```

The script clones xiph/rnnoise into a temp dir outside the repo and checks out `COMMIT`. It builds with gcc,
then writes these files:

- `relay-client/src/main/resources/voice/rnnoise-weights.bin` is the model from `rnn_data.c`, made by
  `convert_weights.c`. Its layout is documented at the top of that file.
- `relay-client/src/test/resources/voice/clips/{speech_fan,speech_keyboard,noise_only}.pcm` are the
  synthetic clips from `gen_clips.c` (see `SOURCES.md` there).
- `*.expected.pcm` and `*.vad.txt` are the C denoiser's output and its per-half voice probability, made by
  `driver.c`. This is `examples/rnnoise_demo.c` with the VAD printed, every half kept, and clamped output.

The tests only read the committed files, so they never need C. Re-run the script only when changing
`COMMIT` or the clips, and then commit the regenerated files together.
