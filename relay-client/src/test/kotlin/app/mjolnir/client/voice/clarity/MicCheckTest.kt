package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.AudioInput
import app.mjolnir.client.voice.AudioOutput
import app.mjolnir.client.voice.ClipMic
import app.mjolnir.client.voice.VoiceAudioFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MicCheckTest {
    /** Plays [clip] as the microphone; there is no speaker to give. */
    private class Audio(private val clip: String) : VoiceAudioFactory {
        val mics = Collections.synchronizedList(mutableListOf<ClipMic>())
        override fun input(): AudioInput = ClipMic(ClarityTestAudio.clip(clip)).also { mics += it }
        override fun output(): AudioOutput = error("the microphone check never plays anything")
    }

    private fun test(block: suspend CoroutineScope.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try { withTimeout(30_000) { block(scope) } } finally { scope.cancel() }
    }

    private suspend fun eventually(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { while (!cond()) delay(10) }
        assertTrue(cond(), what)
    }

    @Test fun levelsUpdateWhileRunningAndStopAfterTheDuration() = test { scope ->
        val audio = Audio("speech_fan")
        val check = MicCheck(audio, { VoiceClaritySettings() }, scope, durationMs = 2_000)
        assertNull(check.levels.value)
        check.start()
        val seen = Collections.synchronizedSet(mutableSetOf<Pair<Float, Float>>())
        eventually("levels arrive") { check.levels.value?.let { seen += it } != null }
        eventually("and keep changing") { check.levels.value?.let { seen += it }; seen.size >= 5 }
        eventually("it stops by itself") { check.levels.value == null && audio.mics.single().stopped }
        assertEquals(100, audio.mics.single().reads, "2 s of audio")
    }

    @Test fun stopEndsItAtOnce() = test { scope ->
        val audio = Audio("speech_fan")
        val check = MicCheck(audio, { VoiceClaritySettings() }, scope)
        check.start()
        eventually("levels arrive") { check.levels.value != null }
        check.stop()
        assertNull(check.levels.value)
        eventually("the microphone stops") { audio.mics.single().stopped }
        delay(200)
        assertNull(check.levels.value, "nothing after stop")
    }

    @Test fun whatOthersHearIsQuieterOnNoise() = test { scope ->
        val audio = Audio("noise_only")
        val check = MicCheck(audio, { VoiceClaritySettings(noiseAuto = false, noiseStrength = 100) }, scope, durationMs = 5_000)
        check.start()
        eventually("half a second in") { (audio.mics.firstOrNull()?.reads ?: 0) >= 25 }
        val samples = mutableListOf<Pair<Float, Float>>()
        while (samples.size < 20) { check.levels.value?.let { samples += it }; delay(40) }
        check.stop()
        val mic = samples.map { it.first }.average(); val others = samples.map { it.second }.average()
        assertTrue(mic > -40, "the fan is loud: $mic dBFS")
        assertTrue(others < mic - 10, "what others hear ($others dBFS) is well under your microphone ($mic dBFS)")
        assertEquals(1, audio.mics.size)
    }
}
