# Voice clarity implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Clean up each person's microphone before it is sent. Machine-learning noise removal runs on both apps, echo reduction on the PC, with Auto and strength controls, a PC microphone/speaker picker, and a microphone check.

**Architecture:**
- A pure-Kotlin port of RNNoise 0.1 sits in `relay-client`.
- It is wrapped by a small processing chain (echo reducer, then noise remover) that `VoiceSession` runs between reading a capture frame and the speaking detector.
- The playout loop feeds a shared far-end reference to the echo reducer.
- Settings are a shared data class that each app stores in its existing config and pushes live into the controller.

**Tech Stack:** Kotlin/JVM, javax.sound (PC), Android `AudioRecord` (phone), Compose Desktop / Jetpack Compose. Reference outputs come from the C RNNoise, built with gcc by a helper script.

**Spec:** `docs/superpowers/specs/2026-11-28-voice-clarity-design.md`. Its "Builder decisions" section is binding.

## Global constraints
- **Audio:** 48 kHz mono 16-bit, 20 ms frames (960 samples). RNNoise works on 10 ms halves (480 samples).
- **Model:** RNNoise 0.1 from xiph/rnnoise, pinned to one commit, recorded in `tools/rnnoise-ref/COMMIT`. BSD-3-Clause, listed in both apps' licences.
- **Latency:** at most 10 ms added for a listener (RNNoise's own look-behind). No other lookahead.
- **Processing budget:** an average of 2 ms or less per 20 ms frame on the CI JVM.
- **Noise removal:**
  - Strength 0–100% maps to a gain floor from 0 dB to −40 dB.
  - At 0% the audio passes through bit-identical and the model is not run.
  - **Auto** (default on, both apps) ranges from about 30% in a quiet room to 100% in a loud one. The noise estimate averages over about 2 s, and the strength moves at most 1 dB per 100 ms.
- **Echo reduction:**
  - Amount 0–30 dB. **Auto** is on by default and starts at 12 dB.
  - **Learning:** the leak is learned only while others' playout is above −40 dBFS and the voice probability is below 0.3. It is remembered per output device name.
  - **Auto amount** = clamp(leak + 45 dB, 0, 30). A leak below −45 dB gives 0 dB.
  - **Double talk** (mic more than 6 dB above the predicted echo) relaxes the cut to a third.
  - **Timing:** attack about 10 ms, release about 150 ms. The delay search covers 0–200 ms in 10 ms steps.
  - **Where it runs:** on the PC always. On the phone only when `AcousticEchoCanceler.isAvailable()` is false.
- **Open-mic talking:** when the model runs, it is level detector AND (voice probability smoothed over 60 ms ≥ 0.5). Otherwise, level detector only.
- **Falling behind:**
  - "Behind" means the average processing over the last 1 s is above 12 ms per frame, or a single frame took more than 20 ms.
  - When behind, skip noise removal for that frame.
  - When behind for more than 1 s, pause noise removal for the rest of the call and show `Noise removal paused to keep your audio smooth.`
  - The stored setting doesn't change, and the slider area reads `Paused for this call`.
- **Copy (exact):**
  - `Voice`, `Noise removal`, `Echo reduction`, `Auto`, `Strength`, `Microphone`, `Speaker`, `Windows default`, `Test microphone`, `Your microphone`, `What others hear`, `Voice settings`, `Paused for this call`
  - `{device} isn't available — using the Windows default.`
  - `Using NVIDIA Broadcast or Krisp? Pick it here, and you can turn Mjolnir's noise removal off.`
  - `Noise removal paused to keep your audio smooth.`
  - Auto label format: `Auto · {n}%`, and for echo `Auto · {n} dB`.
- **Not in scope:** true echo cancelling, receive-side processing, per-person volume.
- **Full check:** `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline` must pass.

## Review focus
1. **A frame size or sample count other than 960** (a short read at the end of capture, or a device returning fewer samples) must never crash the pipeline or desynchronise the 10 ms halves. Owner: T2.
2. **A silent far end with a noisy room.** Echo reduction must not attenuate when nobody else is talking, even with a loud fan. Owner: T2.
3. **Changing settings mid-call,** including toggling Auto off and on and moving sliders fast, must not glitch or reset the model state in a way that makes audible clicks. The gain ramps. Owner: T3.
4. **A microphone and speaker on different devices with different latency,** for example a USB microphone with laptop speakers. The delay search must still find the echo. Owner: T2.
5. **The saved microphone is unplugged before or during a call.** Fall back to the default and show the notice once. The call continues. Owner: T4.

---

### Task 1: RNNoise in Kotlin, with reference outputs

**Files:**
- Create:
  - `tools/rnnoise-ref/COMMIT` (the pinned commit hash)
  - `tools/rnnoise-ref/build.sh`: clone at COMMIT, build with gcc, convert `rnn_data.c` weights to `rnnoise-weights.bin`, run the C denoiser over the clips and write the expected outputs
  - `tools/rnnoise-ref/README.md` (how to regenerate)
- Create:
  - `relay-client/src/main/resources/voice/rnnoise-weights.bin`
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/denoise/RnNoise.kt`
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/denoise/RnnModel.kt` (weight loading, dense and GRU layers)
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/denoise/Features.kt` (FFT, bands, pitch)
- Test resources: `relay-client/src/test/resources/voice/clips/{speech_fan,speech_keyboard,noise_only}.pcm` (48 kHz mono s16le, 2–4 s, generated or freely licensed, with the source in a `SOURCES.md`), plus matching `*.expected.pcm` and `*.vad.txt` from the C run.
- Test: `relay-client/src/test/kotlin/app/mjolnir/client/voice/denoise/RnNoiseTest.kt`
- Licence text: `relay-client/src/main/resources/voice/LICENSE-rnnoise.txt`

**Interfaces (produces):**
- `class RnNoise(weights: RnnWeights = RnnWeights.bundled())`
  - `fun processHalf(input: FloatArray, output: FloatArray, gainFloor: Float = 0f): Float` processes one 10 ms half (480 samples, in short-scale floats) and returns the voice probability from 0 to 1. `gainFloor` is a linear minimum band gain: 0 is RNNoise's normal output, 1 is a pass-through.
  - `fun reset()`
- `object RnnWeights { fun bundled(): RnnWeights }`, loaded once and shared.
- Constant: `const val RNNOISE_FRAME = 480`

Steps:
- [ ] **Step 1: Write the reference tooling.**
  - Write `tools/rnnoise-ref/build.sh`, plus a tiny C driver modelled on `examples/rnnoise_demo.c` that also prints the per-frame VAD.
  - Run it once with network access. Commit the weights binary, the clips, the expected outputs, `COMMIT` and `SOURCES.md`.
  - Expected: the script finishes and writes 3 expected `.pcm` and 3 `.vad.txt` files.
- [ ] **Step 2: Write the failing tests.**
  - `matchesReferenceOnClips`: for each clip, process the halves in order. The output must be within RMS 1e-3 relative to full scale of the expected output, and every VAD within 0.02.
  - `fullFloorPassesThroughAfterTheLookBehind`: with `gainFloor = 1f`, the output equals the input delayed by RNNoise's look-behind, within 1e-4.
  - `resetClearsState`: running a clip, resetting, then running it again gives identical output.
  - `processingBudget`: process 500 halves of `speech_fan` after a warm-up. The average must be 1 ms or less per half, which makes 2 ms or less per 20 ms frame. Print the timing.
- [ ] **Step 3:** Run `./gradlew :relay-client:test --tests '*RnNoiseTest*' --offline` and confirm it fails (the classes are missing).
- [ ] **Step 4: Implement the port.**
  - Do a faithful port of `denoise.c`, `rnn.c`, `pitch.c` and `celt_lpc.c` from the pinned commit. Use a real FFT of size 960, which is fine in Kotlin.
  - `gainFloor` clamps each band gain to at least that floor before interpolation.
  - Keep allocations out of the per-frame path.
- [ ] **Step 5:** Run the tests and confirm they pass. Commit `feat(voice): RNNoise noise removal in Kotlin, matched to the C reference`.

---

### Task 2: The clarity chain: noise remover, echo reducer, settings

**Files:**
- Create in `relay-client/src/main/kotlin/app/mjolnir/client/voice/clarity/`:
  - `VoiceClaritySettings.kt`
  - `NoiseRemover.kt`
  - `EchoReducer.kt`
  - `FarEndReference.kt`
  - `ClarityChain.kt`
- Test: `relay-client/src/test/kotlin/app/mjolnir/client/voice/clarity/{NoiseRemoverTest,EchoReducerTest,ClarityChainTest}.kt`

**Interfaces (produces):**
- `@Serializable data class VoiceClaritySettings(val noiseAuto: Boolean = true, val noiseStrength: Int = 60, val echoAuto: Boolean = true, val echoAmountDb: Int = 12, val microphone: String? = null, val speaker: String? = null)`
  - Strengths are clamped 0..100 and amounts 0..30.
  - A null device means the system default.
- `class FarEndReference`
  - `fun push(levelDb: Float, atMs: Long)`, called by playout per 20 ms frame with the mixed output's RMS in dBFS.
  - `fun levelAt(atMs: Long): Float` returns the level played at that time, or −100 if unknown. It keeps the last 400 ms.
- `class NoiseRemover(model: RnNoise = RnNoise())`
  - `fun process(frame: ShortArray, count: Int, settings: VoiceClaritySettings): Float?` works in place on `frame[0 until count]`. It returns the 20 ms voice probability, which is the max of the two halves, or null when the model didn't run (strength 0, paused, or skipped).
  - `val effectiveStrength: Int` is what Auto chose.
  - `val paused: Boolean`
  - `fun onCallStart()` resets the model and the pause.
  - Short frames are zero-padded internally, with the halves carried over correctly.
- `class EchoReducer(memory: EchoMemory)`
  - `fun process(frame: ShortArray, count: Int, nowMs: Long, settings: VoiceClaritySettings, voiceProb: Float?): Unit` works in place.
  - `val effectiveAmountDb: Int`
  - `fun onCallStart(speakerKey: String)`
- `interface EchoMemory { fun leakDb(speakerKey: String): Float?; fun remember(speakerKey: String, leakDb: Float) }`. The apps implement it in their config store. An in-memory implementation is provided for tests.
- `class ClarityChain(val far: FarEndReference, val echo: EchoReducer, val noise: NoiseRemover, val echoEnabled: Boolean)`
  - `fun process(frame: ShortArray, count: Int, nowMs: Long, settings: VoiceClaritySettings): Float?` runs echo (if enabled), then noise, and returns the voice probability.
  - `val inputLevelDb: Float`, `val outputLevelDb: Float` for the meters.
  - The echo stage gets the previous frame's voice probability.

Steps:
- [ ] **Step 1: Write the failing tests.** All clips come from T1's test resources. All gains ramp: no step changes larger than 1 dB per 10 ms in the output envelope.
  - `NoiseRemoverTest`:
    - strength 0 → bit-identical output and a null probability;
    - fixed 100% on `noise_only` → output RMS at least 20 dB lower;
    - fixed 30% vs 100% → 100% is quieter on the noise;
    - Auto on a quiet clip (white noise at −60 dBFS) settles at 40% or less, and on `speech_fan` at 80% or more, never moving faster than 1 dB per 100 ms;
    - a short frame (`count` 700, then 960) keeps working, and the total samples out equal the total in;
    - slow mode: an injected clock makes each frame take 25 ms → paused after 1 s, then the probability is null and the audio passes through.
  - `EchoReducerTest`, with synthetic far-end speech at −20 dBFS fed into `FarEndReference`, and the mic = far × leak delayed 80 ms:
    - far-end only, leak −15 dB, Auto → after learning, the mic output is at least 15 dB lower in the echo segments;
    - a fixed amount of 20 dB → at least 20 dB cut;
    - double talk (near-end speech 10 dB above the echo) → the near-end segment is cut by no more than a third of the amount;
    - headphones (leak −60 dB) → Auto gives 0 dB and the output is unchanged;
    - a silent far end with a loud fan on the mic → no attenuation;
    - mic and speaker latency of 150 ms → the echo is still found;
    - memory: a second `onCallStart` with the same speaker key starts from the remembered leak.
  - `ClarityChainTest`:
    - the order is echo, then noise;
    - `echoEnabled = false` skips echo;
    - the meters report the input and output RMS.
- [ ] **Step 2:** Run the tests and confirm they fail.
- [ ] **Step 3: Implement it.**
  - **NoiseRemover:**
    - Convert to float.
    - `gainFloor` = 10^((−0.4·strength)/20), so 1% ≈ −0.4 dB and 100% = −40 dB (0.01). Strength 0 never reaches the model.
    - Keep a non-speech noise estimate (EMA, τ ≈ 2 s, over halves with VAD < 0.3) to drive Auto. Auto's strength = lerp(30, 100) over a noise level of −60..−35 dBFS, slew-limited.
  - **EchoReducer:**
    - Envelope follower on the mic.
    - For each delay candidate (0–200 ms in 10 ms steps), track the correlation of the mic envelope with `far.levelAt(now − d)` over far-end-only periods, and pick the best with hysteresis.
    - Leak = the average (mic − far) dB at the best delay.
    - The predicted echo level drives the gain: attack 10 ms, release 150 ms.
- [ ] **Step 4:** Run the tests and confirm they pass. Commit `feat(voice): noise remover and echo reducer with Auto`.

---

### Task 3: Wire clarity into the voice session and controller

**Files:**
- Modify:
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/VoiceSession.kt`: the capture and playout loops, a new constructor parameter, and `switchDevices`
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/VoiceController.kt`: settings in, notices out, speaker key
  - `relay-client/src/main/kotlin/app/mjolnir/client/voice/AudioIo.kt`: `VoiceAudioFactory` gains `fun hasPlatformEchoCanceller(): Boolean = false` and `fun deviceKey(): String = "default"`
  - `relay-client/src/main/kotlin/app/mjolnir/client/Messages.kt`: the copy
- Create: `relay-client/src/main/kotlin/app/mjolnir/client/voice/clarity/MicCheck.kt`
- Test:
  - `relay-client/src/test/kotlin/app/mjolnir/client/voice/VoiceSessionTest.kt` (additions)
  - `VoiceControllerTest.kt` (additions)
  - `clarity/MicCheckTest.kt`

**Interfaces:**
- Consumes everything from T2.
- Produces:
  - `VoiceSession(..., clarity: ClarityChain? = null, claritySettings: () -> VoiceClaritySettings = { VoiceClaritySettings() })`. Capture runs `clarity.process` after `input.read` and before the detector. Open-mic voicing follows the Global constraints rule. Playout calls `clarity.far.push(level, nowMs())` after each mix.
  - `fun VoiceSession.switchDevices(input: AudioInput, output: AudioOutput)`: stops and swaps the devices. The link, roster and jitter buffers stay; the capture and playout loops restart on the new devices.
  - `VoiceController`:
    - `fun setClarity(settings: VoiceClaritySettings)`, applied live;
    - constructor `echoMemory: EchoMemory = InMemoryEchoMemory()`;
    - `val clarityStatus: StateFlow<ClarityStatus?>`, where `data class ClarityStatus(val noiseStrength: Int, val noisePaused: Boolean, val echoAmountDb: Int?, val inputLevelDb: Float, val outputLevelDb: Float)` is null when not in voice;
    - `fun switchDevices()`, which rebuilds the devices from the factory for the live session;
    - the existing `notices` flow also carries `Noise removal paused to keep your audio smooth.`
  - `class MicCheck(audio: VoiceAudioFactory, settings: () -> VoiceClaritySettings, scope: CoroutineScope, durationMs: Long = 10_000)`:
    - `fun start()`, `fun stop()`;
    - `val levels: StateFlow<Pair<Float, Float>?>` (your microphone, what others hear), in dBFS;
    - it runs capture plus the chain with no network, and never records or plays anything back.
  - `Messages`: every copy string in Global constraints. Constants are named after the copy, e.g. `NOISE_REMOVAL`, `ECHO_REDUCTION`. Functions: `autoPercent(n)`, `autoDb(n)` and `deviceUnavailable(name)`.

Steps:
- [ ] **Step 1: Write the failing tests.**
  - **VoiceSessionTest** (fake I/O over the real relay, as the existing tests do):
    - with clarity at 100% and A's input as `noise_only` on open mic, B receives nothing and A's speaking ring stays off;
    - with `speech_fan`, B receives frames;
    - changing settings mid-call takes effect within 200 ms, with no exception;
    - `switchDevices` keeps the same link: no relay leave or join, and B keeps hearing A after the swap;
    - playout pushes the far-end levels, so the echo chain sees B's audio.
  - **VoiceControllerTest:**
    - `setClarity` reaches a live session;
    - `clarityStatus` is non-null in voice and null after leaving;
    - a paused-noise status produces the notice exactly once.
  - **MicCheckTest:**
    - the levels update while running and stop after `durationMs`;
    - "what others hear" is lower than "your microphone" on `noise_only`.
  - **MessagesTest:** the exact copy, including `Auto · 60%`, `Auto · 12 dB` and the device fallback sentence.
- [ ] **Step 2:** Run the tests and confirm they fail.
- [ ] **Step 3: Implement it.**
  - `VoiceController.join` builds a `ClarityChain` for each session, with `echoEnabled = !audio.hasPlatformEchoCanceller()`, and calls `echo.onCallStart(audio.deviceKey())` and `noise.onCallStart()`.
  - Settings are read every frame through the provider, which is a volatile read.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :relay-client:test --offline` and confirm it passes, then run the voice tests 3 times with `--rerun-tasks`. Commit `feat(voice): clarity in every call, live settings, mic check`.

---

### Task 4: PC: device picker, Voice settings, licences

**Files:**
- Modify:
  - `desktop/src/main/kotlin/app/mjolnir/desktop/voice/DesktopAudio.kt`: open a named mixer, or the default when it's null or missing (and report the fallback)
  - `desktop/.../DesktopConfig.kt`: `val voice: VoiceClaritySettings = VoiceClaritySettings()` and `val echoLeaks: Map<String, Float> = emptyMap()`
  - `desktop/.../AppController.kt`: build the factory from the config, the `EchoMemory` backed by `echoLeaks`, `setClarity` on every change, the device-fallback notice once per device, and `switchDevices` when the mic or speaker changes mid-call
  - `desktop/.../ui/SettingsTab.kt`: a **Voice** card
  - `desktop/.../ui/VoicePanel.kt`: a `Voice settings` link that opens the Settings tab
  - `desktop/.../Licences.kt`: add `LICENSE-rnnoise.txt`
- Create: `desktop/src/main/kotlin/app/mjolnir/desktop/voice/AudioDevices.kt`, with `fun listMicrophones(): List<String>` and `fun listSpeakers(): List<String>`. These are mixer names that support 48 kHz mono 16-bit capture or playback.
- Test: `desktop/src/test/.../ui/VoiceSettingsTest.kt`, `desktop/src/test/.../voice/DesktopAudioTest.kt`, plus additions to `AppControllerTest`

**Interfaces:**
- Consumes `VoiceClaritySettings`, `EchoMemory`, `VoiceController.setClarity` / `clarityStatus` / `switchDevices`, `MicCheck`, and `Messages` (T2, T3).
- Produces `fun VoiceSettingsCard(settings, status: ClarityStatus?, mics: List<String>, speakers: List<String>, micCheck: Pair<Float,Float>?, onChange: (VoiceClaritySettings) -> Unit, onTestMic: () -> Unit)`, a stateless composable.

Steps:
- [ ] **Step 1: Write the failing tests.**
  - **VoiceSettingsTest:**
    - the card shows `Noise removal` with Auto on and `Auto · 60%` from the status;
    - turning Auto off enables the `Strength` slider, and moving it calls `onChange` with `noiseAuto = false` and the new strength;
    - the Echo reduction row is the same, in dB;
    - the Microphone dropdown lists `Windows default` first and then the given names, and picking one calls `onChange(microphone = name)`;
    - the NVIDIA hint text is exact;
    - `Test microphone` calls `onTestMic`, and the two meters `Your microphone` / `What others hear` render from `micCheck`;
    - a paused status shows `Paused for this call`.
  - **DesktopAudioTest:**
    - a missing named device falls back to the default and reports the name once (with the mixer lookup injected);
    - null means the default.
  - **AppControllerTest:**
    - changing the voice settings saves them to the config and calls `setClarity`;
    - changing the microphone while in voice calls `switchDevices`;
    - the echo leak is saved per speaker name;
    - the fallback notice text is `{device} isn't available — using the Windows default.`, and it appears once.
- [ ] **Step 2:** Run the tests and confirm they fail.
- [ ] **Step 3: Implement it.** Use the existing Forge controls: a `CheckRow`-style switch, a slider styled like the app's, and meters as thin bars.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :desktop:test --offline` and confirm it passes. Commit `feat(desktop): voice settings, device picker, mic check`.

---

### Task 5: Phone: Voice settings, echo-reduction rule, licences

**Files:**
- Modify:
  - `android/src/main/kotlin/app/mjolnir/android/voice/AndroidAudio.kt`: the factory implements `hasPlatformEchoCanceller()` = `AcousticEchoCanceler.isAvailable()` and `deviceKey()` = the current output route's type and name
  - the phone config (`PhoneConfig`, in the data package): `voice: VoiceClaritySettings`, `echoLeaks: Map<String, Float>`
  - `MjolnirApp.kt` / the container: the `EchoMemory` from the config, and `setClarity` on changes
  - the settings UI (the existing Settings screen, which the redesign calls "You"): a **Voice** section; and the voice panel (`ui/VoiceUi.kt`): a `Voice settings` link
- Create: `android/src/main/kotlin/app/mjolnir/android/ui/LicencesScreen.kt`, with **Open-source licences** listing Concentus (BSD-3-Clause) and RNNoise (BSD-3-Clause) and their texts from resources. It is reached from Settings → About.
- Test: `android/src/test/.../ui/VoiceSettingsViewModelTest.kt` (or additions to the existing settings ViewModel test), `LicencesTest.kt`

**Interfaces:** consumes T2 and T3, and the same copy as T4.

Steps:
- [ ] **Step 1: Write the failing tests.**
  - the noise Auto/slider changes persist and reach `setClarity`;
  - the echo section is hidden when the factory reports a platform echo canceller, and shown with Auto when it doesn't;
  - the mic check exposes the two levels;
  - a paused status shows `Paused for this call`;
  - the licences list contains both names and non-empty texts.
- [ ] **Step 2:** Run the tests and confirm they fail.
- [ ] **Step 3:** Implement it in the phone's existing settings style. There are no device pickers on the phone, because Android routes audio itself.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :android:testDebugUnitTest :android:lintDebug --offline` and confirm it passes. Commit `feat(android): voice settings and licences`.

---

### Task 6: Docs and full check

**Files:** `README.md` (Voice rooms section: noise removal, echo reduction, picker, NVIDIA hint), `docs/manual-verification.md` (a "Voice clarity" section).

- [ ] **Step 1: Write the docs.**
  - The README describes noise removal (Auto, strength), echo reduction (PC; phones without a built-in echo canceller), the PC microphone/speaker picker, the NVIDIA Broadcast/Krisp hint, and Test microphone.
  - The manual checklist:
    - PC on speakers with no headphones: the other side hears little or no echo;
    - typing and a fan behind the speaker: removed;
    - the slider audibly changes the result, and Auto shows its value;
    - NVIDIA Broadcast is selectable;
    - unplugging the chosen headset mid-call: the notice appears and the call continues;
    - Test microphone: both meters move;
    - phone: noise removal works, and the echo section is hidden on a phone with built-in echo cancelling;
    - an old phone with no echo canceller: the section is shown;
    - CPU: no stutter on a mid-range phone during a 10-minute call.
- [ ] **Step 2:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline` and confirm BUILD SUCCESSFUL.
- [ ] **Step 3:** Commit `docs: voice clarity`.
