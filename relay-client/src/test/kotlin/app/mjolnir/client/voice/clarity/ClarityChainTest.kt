package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.clarity.ClarityTestAudio.FRAME
import app.mjolnir.client.voice.clarity.ClarityTestAudio.clip
import app.mjolnir.client.voice.clarity.ClarityTestAudio.loop
import app.mjolnir.client.voice.clarity.ClarityTestAudio.rmsDbfs
import app.mjolnir.client.voice.clarity.ClarityTestAudio.speech
import app.mjolnir.client.voice.clarity.ClarityTestAudio.toShorts
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClarityChainTest {
    private val settings = VoiceClaritySettings(noiseAuto = false, noiseStrength = 80, echoAuto = false, echoAmountDb = 20)

    /** Far-end speech, and a mic that hears it 80 ms later at -15 dB plus a fan. */
    private val far = speech(4.0, seed = 11)
    private val mic: ShortArray = run {
        val fan = loop(clip("speech_fan"), 2)
        toShorts(FloatArray(far.size / FRAME * FRAME) { i ->
            (if (i >= 80 * 48) 0.178f * far[i - 80 * 48] else 0f) + 0.5f * fan[i % fan.size]
        })
    }
    private val frames = mic.size / FRAME
    private fun farLevel(k: Int) = rmsDbfs(far, k * FRAME, (k + 1) * FRAME).toFloat()

    private fun newChain(echoEnabled: Boolean = true, memory: EchoMemory = InMemoryEchoMemory()): ClarityChain {
        val ref = FarEndReference()
        return ClarityChain(ref, EchoReducer(memory, ref).also { it.onCallStart("Speakers") }, NoiseRemover(), echoEnabled)
    }

    private fun runChain(chain: ClarityChain, onFrame: (Int, ShortArray, Float?) -> Unit = { _, _, _ -> }): ShortArray {
        val out = ShortArray(mic.size)
        val frame = ShortArray(FRAME)
        for (k in 0 until frames) {
            chain.far.push(farLevel(k), k * 20L)
            System.arraycopy(mic, k * FRAME, frame, 0, FRAME)
            val prob = chain.process(frame, FRAME, k * 20L, settings)
            System.arraycopy(frame, 0, out, k * FRAME, FRAME)
            onFrame(k, frame, prob)
        }
        return out
    }

    /** The stages by hand: [echoFirst] picks the order; echo gets the previous frame's probability. */
    private fun runByHand(echo: Boolean, echoFirst: Boolean = true): Pair<ShortArray, List<Float?>> {
        val ref = FarEndReference()
        val er = EchoReducer(InMemoryEchoMemory(), ref).also { it.onCallStart("Speakers") }
        val nr = NoiseRemover()
        val out = ShortArray(mic.size)
        val probs = ArrayList<Float?>()
        val frame = ShortArray(FRAME)
        var last: Float? = null
        for (k in 0 until frames) {
            ref.push(farLevel(k), k * 20L)
            System.arraycopy(mic, k * FRAME, frame, 0, FRAME)
            val prob: Float?
            if (echoFirst) {
                if (echo) er.process(frame, FRAME, k * 20L, settings, last)
                prob = nr.process(frame, FRAME, settings)
            } else {
                prob = nr.process(frame, FRAME, settings)
                if (echo) er.process(frame, FRAME, k * 20L, settings, last)
            }
            last = prob
            probs += prob
            System.arraycopy(frame, 0, out, k * FRAME, FRAME)
        }
        return out to probs
    }

    @Test fun runsEchoThenNoise() {
        val probs = ArrayList<Float?>()
        val out = runChain(newChain()) { _, _, p -> probs += p }
        val (expected, expectedProbs) = runByHand(echo = true)
        assertContentEquals(expected, out)
        assertEquals(expectedProbs, probs)
        val (reversed, _) = runByHand(echo = true, echoFirst = false)
        assertFalse(reversed.contentEquals(out), "the order matters, so the check above means something")
    }

    @Test fun echoDisabledSkipsEcho() {
        val out = runChain(newChain(echoEnabled = false))
        val (expected, _) = runByHand(echo = false)
        assertContentEquals(expected, out)
        val (withEcho, _) = runByHand(echo = true)
        assertFalse(withEcho.contentEquals(out))
    }

    @Test fun metersReportInputAndOutputRms() {
        val chain = newChain()
        val frame0 = ShortArray(FRAME)
        var checked = 0
        val out = ShortArray(FRAME)
        val input = ShortArray(FRAME)
        for (k in 0 until frames) {
            chain.far.push(farLevel(k), k * 20L)
            System.arraycopy(mic, k * FRAME, input, 0, FRAME)
            System.arraycopy(input, 0, frame0, 0, FRAME)
            chain.process(frame0, FRAME, k * 20L, settings)
            System.arraycopy(frame0, 0, out, 0, FRAME)
            assertTrue(abs(chain.inputLevelDb - rmsDbfs(input)) < 0.01, "frame $k input meter ${chain.inputLevelDb}")
            assertTrue(abs(chain.outputLevelDb - rmsDbfs(out)) < 0.01, "frame $k output meter ${chain.outputLevelDb}")
            checked++
        }
        assertTrue(chain.outputLevelDb < chain.inputLevelDb, "the chain removed something")
        assertEquals(frames, checked)
    }

    @Test fun silenceMetersAtMinus100() {
        val chain = newChain()
        val frame = ShortArray(FRAME)
        chain.process(frame, FRAME, 0, VoiceClaritySettings(noiseStrength = 0, noiseAuto = false))
        assertEquals(-100f, chain.inputLevelDb)
        assertEquals(-100f, chain.outputLevelDb)
    }

    /** Plays a speech clip as the far end with a -15 dB leak through a chain on Auto; returns when Auto reached 25 dB. */
    private fun runAutoEcho(chain: ClarityChain): Int {
        val farClip = loop(clip("speech_keyboard"), 4)
        val farF = FloatArray(farClip.size) { farClip[it].toFloat() }
        val micF = toShorts(FloatArray(farF.size) { i -> if (i >= 80 * 48) 0.178f * farF[i - 80 * 48] else 0f })
        val s = VoiceClaritySettings()
        val frame = ShortArray(FRAME)
        var reachedAt = -1
        for (k in 0 until farF.size / FRAME) {
            chain.far.push(rmsDbfs(farF, k * FRAME, (k + 1) * FRAME).toFloat(), k * 20L)
            System.arraycopy(micF, k * FRAME, frame, 0, FRAME)
            chain.process(frame, FRAME, k * 20L, s)
            if (reachedAt < 0 && chain.echo.effectiveAmountDb >= 25) reachedAt = k
        }
        return reachedAt
    }

    @Test fun autoEchoLearnsThroughTheChainWithTheRealVoiceProbability() {
        val chain = newChain()
        val reachedAt = runAutoEcho(chain)
        println("ClarityChainTest Auto echo through the chain: ${chain.echo.effectiveAmountDb} dB (reached 25 dB at ${reachedAt * 20} ms)")
        // Auto amount = clamp(leak + 45, 0, 30) = 30 dB for a -15 dB leak; it must get well off the 12 dB start.
        assertTrue(reachedAt in 0 until 400, "Auto reached ${chain.echo.effectiveAmountDb} dB, not 25 dB within 8 s")
        assertTrue(chain.echo.effectiveAmountDb >= 28, "Auto settled at ${chain.echo.effectiveAmountDb} dB")
    }

    @Test fun autoEchoRecoversFromALowRememberedLeakThroughTheChain() {
        // The same speaker key last held headphones (-61.5 dB); now it is speakers with a -15 dB leak.
        val chain = newChain(memory = InMemoryEchoMemory().also { it.remember("Speakers", -61.5f) })
        val reachedAt = runAutoEcho(chain)
        println("ClarityChainTest Auto echo from a low remembered leak: ${chain.echo.effectiveAmountDb} dB (reached 25 dB at ${reachedAt * 20} ms)")
        assertTrue(reachedAt in 0 until 400, "Auto reached ${chain.echo.effectiveAmountDb} dB, not 25 dB within 8 s")
        assertTrue(chain.echo.effectiveAmountDb >= 28, "Auto settled at ${chain.echo.effectiveAmountDb} dB")
    }

    @Test fun processingBudget() {
        val chain = newChain()
        val frame = ShortArray(FRAME)
        var k = 0
        fun step() {
            val f = k % frames
            chain.far.push(farLevel(f), k * 20L)
            System.arraycopy(mic, f * FRAME, frame, 0, FRAME)
            chain.process(frame, FRAME, k * 20L, settings)
            k++
        }
        repeat(1000) { step() } // warm-up for the JIT
        // Best of 5 timed batches, so one batch slowed by CI load or a GC pause doesn't fail the build.
        val count = 250
        val perFrameMs = (0 until 5).minOf {
            val start = System.nanoTime()
            repeat(count) { step() }
            (System.nanoTime() - start) / 1e6 / count
        }
        println("ClarityChainTest processingBudget: ${"%.3f".format(perFrameMs)} ms per 20 ms frame (best of 5)")
        assertTrue(perFrameMs <= 2.0, "average $perFrameMs ms per frame")
    }

    @Test fun theChainNeedsTheEchoReducersReference() {
        assertFailsWith<IllegalArgumentException> {
            ClarityChain(FarEndReference(), EchoReducer(InMemoryEchoMemory(), FarEndReference()), NoiseRemover(), true)
        }
    }

    @Test fun settingsDefaultsClampAndSerialize() {
        val d = VoiceClaritySettings()
        assertTrue(d.noiseAuto); assertEquals(60, d.noiseStrength)
        assertTrue(d.echoAuto); assertEquals(12, d.echoAmountDb)
        assertNull(d.microphone); assertNull(d.speaker)
        val wild = VoiceClaritySettings(noiseStrength = 140, echoAmountDb = -3).clamped()
        assertEquals(100, wild.noiseStrength); assertEquals(0, wild.echoAmountDb)
        assertEquals(30, VoiceClaritySettings(echoAmountDb = 31).clamped().echoAmountDb)
        assertEquals(0, VoiceClaritySettings(noiseStrength = -1).clamped().noiseStrength)
        val s = VoiceClaritySettings(noiseAuto = false, noiseStrength = 35, microphone = "USB Mic", speaker = "Speakers")
        assertEquals(s, Json.decodeFromString<VoiceClaritySettings>(Json.encodeToString(VoiceClaritySettings.serializer(), s)))
        assertEquals(VoiceClaritySettings(), Json.decodeFromString<VoiceClaritySettings>("{}"))
    }
}
