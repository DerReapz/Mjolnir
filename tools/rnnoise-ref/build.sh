#!/usr/bin/env bash
# Regenerates Mjolnir's RNNoise reference data from the pinned xiph/rnnoise commit:
#   relay-client/src/main/resources/voice/rnnoise-weights.bin   (the model, from src/rnn_data.c)
#   relay-client/src/test/resources/voice/clips/*.pcm           (synthesised test clips)
#   relay-client/src/test/resources/voice/clips/*.expected.pcm  (the C denoiser's output)
#   relay-client/src/test/resources/voice/clips/*.vad.txt       (the C denoiser's voice probability per half)
# Needs git, gcc and network access to github.com. Work happens in a temp dir outside the repo.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
COMMIT="$(tr -d '[:space:]' < "$HERE/COMMIT")"
WORK="${RNNOISE_WORK:-$(mktemp -d)}"
CLIPS="$REPO/relay-client/src/test/resources/voice/clips"
WEIGHTS="$REPO/relay-client/src/main/resources/voice/rnnoise-weights.bin"

echo "work dir: $WORK"
if [ ! -d "$WORK/rnnoise/.git" ]; then
  git clone --quiet https://github.com/xiph/rnnoise.git "$WORK/rnnoise"
fi
git -C "$WORK/rnnoise" -c advice.detachedHead=false checkout --quiet "$COMMIT"

SRC="$WORK/rnnoise/src"
CFLAGS=(-O2 -std=gnu99 -ffp-contract=off -I"$WORK/rnnoise/include" -I"$SRC")
LIB=("$SRC/denoise.c" "$SRC/rnn.c" "$SRC/rnn_data.c" "$SRC/pitch.c" "$SRC/celt_lpc.c" "$SRC/kiss_fft.c")

gcc "${CFLAGS[@]}" -o "$WORK/rnnoise_ref" "$HERE/driver.c" "${LIB[@]}" -lm
gcc "${CFLAGS[@]}" -o "$WORK/convert_weights" "$HERE/convert_weights.c" "$SRC/rnn.c" "$SRC/rnn_data.c" -lm
gcc -O2 -std=gnu99 -o "$WORK/gen_clips" "$HERE/gen_clips.c" -lm

mkdir -p "$CLIPS" "$(dirname "$WEIGHTS")"
"$WORK/convert_weights" "$WEIGHTS"
"$WORK/gen_clips" "$CLIPS"
for clip in speech_fan speech_keyboard noise_only; do
  "$WORK/rnnoise_ref" "$CLIPS/$clip.pcm" "$CLIPS/$clip.expected.pcm" "$CLIPS/$clip.vad.txt"
done
echo "weights: $(wc -c < "$WEIGHTS") bytes"
ls -l "$CLIPS"
