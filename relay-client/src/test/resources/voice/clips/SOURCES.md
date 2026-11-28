# Test clip sources

All three clips are synthetic, made by `tools/rnnoise-ref/gen_clips.c` (run by `tools/rnnoise-ref/build.sh`).
No recordings are used, so there is nothing to license. Each clip is 3 s of 48 kHz mono s16le.

- `speech_fan.pcm`: a speech-like voice plus fan noise.
- `speech_keyboard.pcm`: a speech-like voice plus keyboard clicks over a faint room-noise floor.
- `noise_only.pcm`: fan noise plus a few clicks, with no voice.

How the sounds are made:

- **Voice:** a Rosenberg glottal pulse train with a slowly wandering pitch (about 120–150 Hz) goes through three
  formant resonators. Their targets glide between the vowels /a i u e o/ within each syllable. Syllables last
  170–250 ms with raised-cosine envelopes and 40–160 ms gaps between them, and a little breath noise is added.
- **Fan:** pink noise (Paul Kellet's filter) that is low-passed, plus brown noise, plus 100/200/300 Hz hum.
- **Keyboard:** 5–15 ms broadband bursts tilted toward the highs, with a fast exponential decay, at irregular
  80–250 ms intervals.

All randomness comes from a fixed-seed xorshift generator.

`*.expected.pcm` and `*.vad.txt` are the C RNNoise output for each clip at the commit in
`tools/rnnoise-ref/COMMIT`, written by `tools/rnnoise-ref/driver.c`. There is one output half and one voice
probability for every 480-sample input half, with nothing dropped.
