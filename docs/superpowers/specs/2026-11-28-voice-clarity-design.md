# Voice clarity: noise removal, echo reduction, device choice: design

## Intent
Voice rooms work, but what other people hear is the raw microphone. The owner hears two problems on calls:
- **Background noise:** keyboards, fans, TV, people nearby.
- **Echo:** a PC on speakers sends the other people's voices back to them.

The owner wants something like NVIDIA RTX Voice: machine-learning noise removal, with control over how strongly it works and an automatic mode. Success is that people in a room stop hearing each other's rooms and their own voices coming back, without having to wear headphones or fiddle with settings.

## Goals
- Machine-learning **noise removal** on both apps, on the speaker's own device, before the audio is encoded and sent.
- A **strength slider** with **Auto**, on both apps.
- **Echo reduction** on the PC, where there is no echo cancelling today: Auto by default, with an adjustable amount.
- **PC microphone and speaker picker**, so NVIDIA Broadcast, Krisp, Windows Voice Clarity, a headset or USB microphone can be chosen.
- A **microphone check** in settings: a live level meter showing what the others will hear.

## Non-goals
- True acoustic echo cancelling, the kind that removes echo even while both people talk at once (option 2, Google's call-audio engine). It can be added later; this design must not block it.
- Processing other people's audio on the receiving side. Each person cleans their own microphone.
- Video, music mode, and per-person volume. Per-person volume could be a later request.

## Anti-goals (a failure even if it works)
- Voices sound robotic, underwater or chopped. Speech quality comes before removing the last bit of noise.
- The ends of words are cut off, or quiet speakers vanish.
- Noticeable added delay: total added processing must stay at or under 10 ms.
- Phone battery drain or audio dropouts from the extra processing.
- Anything that needs a native library or a separate install. This keeps the project's pure-Java/Kotlin approach, like Concentus.

## Constraints
- **Pipeline:**
  - Audio is 48 kHz mono, 16-bit, in 20 ms frames (960 samples).
  - The capture loop in `relay-client/.../voice/VoiceSession.kt` reads a frame, runs the speaking detector, applies the push-to-talk or open-mic gate, then Opus-encodes it.
  - Processing goes between the read and the detector, so the speaking detector and open mic see cleaned audio.
- **Phone:** it already enables Android's `AcousticEchoCanceler` and `NoiseSuppressor` where available (`android/.../voice/AndroidAudio.kt`). Those stay on. The ML noise removal runs after them.
- **PC capture and playback:** `javax.sound.sampled` on the default devices (`desktop/.../voice/DesktopAudio.kt`).
- **Licence:** RNNoise is BSD-3-Clause, so it must be added to the open-source licences screen.

## Approaches considered
1. **Everything in Mjolnir's own code (chosen by the owner).**
   - RNNoise rewritten in Kotlin, with its trained weights included, running on both apps.
   - On the PC, echo reduction by auto-attenuating the microphone while others' voices play.
   - Strength slider plus Auto.
   - The PC device picker.
   - *Why chosen:* no extra components, works on every device, and ships soonest.
   - *Accepted limitation:* when both people talk at the same moment on PC speakers, some echo may get through or the PC user's reply may be briefly quieter.
2. **Google's call-audio engine** (WebRTC audio processing: AEC3 echo cancelling, noise suppression, automatic gain) through native Windows and Android libraries, plus RNNoise.
   - Real echo cancelling during double talk.
   - *Not chosen now:* native builds for Windows and Android, a larger app, and a harder CI build. It remains the upgrade path if echo on speakers is still a problem.
3. **DeepFilterNet through ONNX Runtime.**
   - Higher-quality noise removal.
   - *Not chosen:* a much larger app, heavy phone CPU, and still no echo cancelling.

## Design

### 1. Noise removal (both apps)
- **Model:** RNNoise, ported to Kotlin in `relay-client/.../voice/denoise/`, with its published weights included as a resource. It works on 10 ms frames (480 samples), so each 20 ms frame is processed in two halves. It also outputs a voice probability per frame.
- **Strength:**
  - The slider runs 0–100%. 0% is off: the audio passes through untouched and the model isn't run.
  - Strength sets the deepest cut the model may apply, from 0 dB at 0% to −40 dB at 100% (a gain floor per band).
  - This keeps a little natural room sound at mid settings, rather than a gate that slams shut.
- **Auto (the default):**
  - Mjolnir estimates the room's noise level from the frames the model marks as non-speech, using a slow average over about 2 s.
  - It sets the strength itself: about 30% in a quiet room, rising to 100% in a loud one.
  - It never changes faster than 1 dB per 100 ms, so the sound doesn't pump.
- **Speaking detection:**
  - On open mic, the "talking" decision uses the model's voice probability together with the existing level threshold, so a fan or keyboard no longer opens the mic.
  - The speaking ring follows the same decision.
- **Default:** on, Auto, on both apps.

### 2. Echo reduction: auto-attenuate (PC)
- **The idea:** while other people's voices are playing from the PC's speakers, turn the PC's microphone down, so their voices aren't sent back to them.
- **How it decides:**
  - The playout loop reports the level of the mixed audio it just played.
  - The capture side compares that with the microphone level, accounting for the delay between speaker and microphone (searched over 0–300 ms and adjusted as it goes).
  - **Far-end only** (others talking, the PC user silent): the microphone is cut by the **echo reduction amount**.
  - **Double talk** (the PC user clearly louder than the expected echo): the cut is relaxed to a third, so the PC user can still interrupt. This is the accepted limitation.
  - **Timing:** attack about 10 ms, release about 150 ms, so word endings aren't clipped.
- **Amount:** a slider from 0 to 30 dB. **Auto (the default)** picks the amount from how strongly the speakers leak into the microphone, as measured during calls.
- **Headphones:** when there is no measurable leak (the speakers aren't heard by the microphone), Auto attenuates nothing, so headphone users notice no effect.
- **Phone:** Android's echo canceller stays on. If the phone reports that it has none, the same auto-attenuate runs there too.
- Noise removal runs after echo reduction.

### 3. PC device picker
- **Location:** PC Settings → Voice. There are **Microphone** and **Speaker** dropdowns listing what Windows offers, with "Windows default" as the first entry and the default choice.
- **Saved choice:** stored in the PC's config. If the saved device disappears, for example a headset is unplugged, Mjolnir falls back to the Windows default and says so once: `{device} isn't available — using the Windows default.`
- **Changing during a call:** a change made while in voice restarts only the audio devices; the user stays in the room.
- **NVIDIA Broadcast:** a hint under the Microphone list: `Using NVIDIA Broadcast or Krisp? Pick it here, and you can turn Mjolnir's noise removal off.`

### 4. Settings and the microphone check
- **Where:**
  - **PC:** a **Voice** card in Settings.
  - **Phone:** You → Voice.
  - The voice panel on both apps has a **Voice settings** link.
- **Contents:**
  - **Noise removal:** an Auto switch and the strength slider, which is greyed out while Auto is on and shows what Auto chose, e.g. "Auto · 60%".
  - **Echo reduction:** PC only, or a phone without Android's echo canceller. The same Auto switch and slider (0–30 dB).
  - **Microphone check:** a **Test microphone** button shows two live meters, "Your microphone" and "What others hear", for 10 seconds. There is no recording or playback.
- **Storage:** settings are per device, stored locally, and take effect immediately, even mid-call.
- **Copy:** `Voice`, `Noise removal`, `Echo reduction`, `Auto`, `Strength`, `Microphone`, `Speaker`, `Windows default`, `Test microphone`, `Your microphone`, `What others hear`, `Voice settings`.

### 5. Performance budget
- **Speed:** at most 2 ms of processing per 20 ms frame on a mid-range phone (measured in a benchmark test on the JVM), and no more than 10 ms of added delay.
- **Fallback:** if a device can't keep up, it skips noise removal for that frame rather than causing a dropout. If it falls behind for more than 1 s, it turns noise removal off for the rest of the call and shows `Noise removal paused to keep your audio smooth.`

## Left to the builder
- Exactly how the RNNoise port is laid out: its feature extraction, GRU layers and pitch filter, matching the reference output on test clips.
- The exact speaker-to-microphone delay estimate and its smoothing.
- The meter look, within the existing Forge style.
- How the PC lists audio devices with `AudioSystem.getMixerInfo()`, filtered to the ones that support 48 kHz mono 16-bit capture or playback.

## Testing expectations
- **RNNoise port:** its output matches the reference C implementation within a small tolerance on several standard noisy clips, checked into test resources.
- **Strength 0:** returns the input unchanged, bit for bit.
- **Auto:** stays low on a quiet clip and goes high on a noisy one, without changing too fast.
- **Echo reduction:** a synthetic echo, made by playing a voice through a simulated delay and gain, is cut by at least the set amount. With double talk, the near-end voice still comes through.
- **Fan noise:** a clip of fan noise alone doesn't open an open mic or light the speaking ring.
- **Performance test:** within the budget above on CI (JVM).
- **Device picker:** listing, saving, falling back to the default, and switching mid-call.
- **Manual on devices:**
  - a PC on speakers with no headphones: the other side hears little or no echo;
  - typing and a fan behind a speaker: removed;
  - the slider audibly changes the result;
  - NVIDIA Broadcast is selectable.

## Builder decisions (answers to the pre-plan review; Claude's calls, not the owner's)
1. **The model:**
   - Use classic **RNNoise 0.1**: about 85k parameters, GRU layers, the weights in `rnn_data.c` from xiph/rnnoise, pinned to one commit.
   - Convert the weights once into a compact binary resource of about 90–200 KB. The app-size objection to option 3 was about tens of MB, so this is fine.
   - Reference outputs come from building that same C commit with gcc (available here and on CI runners) in a small script under `tools/rnnoise-ref/`. The expected outputs are committed as test resources, so tests never need C.
   - **Test clips:** short (2–4 s) 48 kHz mono clips: speech with fan, speech with keyboard, silence with noise. Generated or freely licensed, with their source noted.
2. **Delay:**
   - The ≤10 ms budget is the extra latency a listener hears. RNNoise's own 10 ms look-behind counts, and it is the whole budget.
   - So: no extra lookahead anywhere. The two 10 ms halves of each 20 ms frame are processed in place with RNNoise's own overlap (output lags by one half-frame, which is that 10 ms). Echo reduction only smooths gain and adds no delay.
   - "2 ms per frame" is a processing-time budget, separate from this.
3. **Echo reduction, Auto:**
   - **Starting amount:** 12 dB, before anything is measured.
   - **Learning:** the speaker-to-mic leak is measured only during far-end-only moments (others' playout above −40 dBFS and mic voice probability below 0.3). It is averaged over the call.
   - **Remembered** per output device, keyed by the speaker name ("Windows default" counts as one).
   - **Headphones:** if the measured leak is below −45 dB, Auto applies 0 dB.
   - Auto amount = clamp(leak + 45 dB, 0, 30).
   - **Double talk:** mic energy more than 6 dB above the predicted echo level.
4. **Wiring:**
   - `VoiceSession` gets a shared `FarEndReference`. The playout loop writes each mixed frame's level and timestamp; capture reads it.
   - The delay search (0–300 ms, in 10 ms steps, adapting slowly) absorbs device latency, including a microphone on a different device from the speakers.
   - On the phone it is only used when Android reports no `AcousticEchoCanceler`.
5. **Open-mic talking decision:**
   - When the model runs, a frame counts as voiced only if the level detector says yes AND the model's voice probability, smoothed over 60 ms, is ≥ 0.5.
   - The existing hold and release times stay as they are.
   - When the model isn't running (strength 0, or paused), the level detector alone decides, exactly as today.
6. **Performance fallback:**
   - "Behind" means the average processing time over the last 1 s is above 12 ms per 20 ms frame, or a frame took more than 20 ms.
   - The CI benchmark asserts an average of ≤ 2 ms per frame on the CI JVM, which is a sanity check, not a phone guarantee. Phone performance is checked in the manual pass.
7. **Settings:**
   - **Shared model:** a `VoiceClaritySettings` data class in relay-client (noise Auto/strength, echo Auto/amount, mic/speaker names, which the phone ignores).
   - **Storage:** each app keeps it in its existing config store (PC `DesktopConfig`, phone its config store).
   - **Live changes:** `VoiceController` passes changes to the live session.
   - **Pausing:** the performance pause lasts for that call only. The stored setting doesn't change, and the slider area reads `Paused for this call`.
8. **Licences:**
   - The PC has a licences screen (`desktop/.../Licences.kt`): add RNNoise and its BSD-3-Clause text there.
   - The phone has none, so add a short **Open-source licences** list under You → About, covering Concentus and RNNoise. The same text appears on both apps.
9. **Device change mid-call:** `VoiceSession` gains `switchDevices(input, output)`. It stops and swaps the audio devices while the room link, roster and jitter buffers stay, so the user doesn't rejoin the room.
