package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.clarity.ClarityTestAudio.FRAME
import app.mjolnir.client.voice.clarity.ClarityTestAudio.clip
import app.mjolnir.client.voice.clarity.ClarityTestAudio.energy
import app.mjolnir.client.voice.clarity.ClarityTestAudio.loop
import app.mjolnir.client.voice.clarity.ClarityTestAudio.ratioDb
import app.mjolnir.client.voice.clarity.ClarityTestAudio.rmsDbfs
import app.mjolnir.client.voice.clarity.ClarityTestAudio.speech
import app.mjolnir.client.voice.clarity.ClarityTestAudio.toShorts
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EchoReducerTest {
    private val auto = VoiceClaritySettings(echoAuto = true)
    private fun fixed(db: Int) = VoiceClaritySettings(echoAuto = false, echoAmountDb = db)

    /** One simulated call: far-end speech is played (and reported to the reference); the mic hears it back. */
    private class Call(
        val far: FloatArray,
        val delayMs: Int = 80,
        val leakDb: Double = -15.0,
        val near: FloatArray? = null,
        val extra: ShortArray? = null,
        val farSilent: Boolean = false,
    ) {
        val frames = far.size / FRAME
        val echo = FloatArray(frames * FRAME).also { e ->
            val leak = 10.0.pow(leakDb / 20).toFloat()
            val d = delayMs * 48
            for (i in e.indices) if (i >= d && !farSilent) e[i] = leak * far[i - d]
        }
        val mic: ShortArray = toShorts(FloatArray(frames * FRAME) { i ->
            echo[i] + (near?.getOrNull(i) ?: 0f) + (extra?.let { it[i % it.size].toFloat() } ?: 0f)
        })
        val out = ShortArray(mic.size)

        fun nearActive(k: Int): Boolean = near != null && rmsDbfs(near, k * FRAME, (k + 1) * FRAME) > -50

        fun run(
            reducer: EchoReducer,
            settings: VoiceClaritySettings,
            fromFrame: Int = 0,
            toFrame: Int = frames,
            onFrame: (Int) -> Unit = {},
            // The model's voice probability for the previous frame: high while the near end talks.
            probOf: (Int) -> Float? = { k -> if (k > 0 && nearActive(k - 1)) 0.9f else 0.05f },
        ) {
            val frame = ShortArray(FRAME)
            for (k in fromFrame until toFrame) {
                val farLevel = if (farSilent) -100f else rmsDbfs(far, k * FRAME, (k + 1) * FRAME).toFloat()
                reducer.far.push(farLevel, k * 20L)
                System.arraycopy(mic, k * FRAME, frame, 0, FRAME)
                reducer.process(frame, FRAME, k * 20L, settings, probOf(k))
                System.arraycopy(frame, 0, out, k * FRAME, FRAME)
                onFrame(k)
            }
        }

        /** Frames from [from] on where the echo itself is audible. */
        fun echoFrames(from: Int): List<Int> = (from until frames).filter { rmsDbfs(echo, it * FRAME, (it + 1) * FRAME) > -50 }

        /** How much quieter the output is than the mic over [frames], in dB. */
        fun cutDb(frames: List<Int>): Double {
            var inE = 0.0; var outE = 0.0
            for (k in frames) {
                inE += energy(mic, k * FRAME, (k + 1) * FRAME)
                outE += energy(out, k * FRAME, (k + 1) * FRAME)
            }
            return ratioDb(inE, outE)
        }
    }

    private fun reducer(memory: EchoMemory = InMemoryEchoMemory(), key: String = "Speakers") =
        EchoReducer(memory, FarEndReference()).also { it.onCallStart(key) }

    @Test fun autoLearnsTheLeakAndCutsTheEcho() {
        val call = Call(speech(10.0, seed = 1), leakDb = -15.0)
        val r = reducer()
        call.run(r, auto)
        val cut = call.cutDb(call.echoFrames(from = 300)) // the last 4 s, after 6 s of learning
        println("EchoReducerTest Auto, leak -15 dB: amount ${r.effectiveAmountDb} dB, cut ${"%.2f".format(cut)} dB")
        // Auto amount = clamp(leak + 45, 0, 30): 30 dB for a -15 dB leak.
        assertEquals(30, r.effectiveAmountDb)
        assertTrue(cut >= 15, "echo only $cut dB lower")
    }

    @Test fun autoScalesWithTheLeak() {
        val call = Call(speech(10.0, seed = 9), leakDb = -30.0)
        val r = reducer()
        call.run(r, auto)
        val cut = call.cutDb(call.echoFrames(from = 300))
        println("EchoReducerTest Auto, leak -30 dB: amount ${r.effectiveAmountDb} dB, cut ${"%.2f".format(cut)} dB")
        assertEquals(15, r.effectiveAmountDb)
        assertTrue(cut >= 14.5, "echo only $cut dB lower")
    }

    @Test fun fixedAmountCutsAtLeastThatMuch() {
        val call = Call(speech(10.0, seed = 2), leakDb = -15.0)
        val r = reducer()
        call.run(r, fixed(20))
        val cut = call.cutDb(call.echoFrames(from = 300))
        println("EchoReducerTest fixed 20 dB: cut ${"%.2f".format(cut)} dB")
        assertTrue(cut >= 20, "cut $cut dB")
        assertNoGainSteps(call.mic, call.out)
    }

    /** The applied gain (out/in on loud samples) never jumps: at most 0.1 dB per sample. */
    private fun assertNoGainSteps(input: ShortArray, output: ShortArray) {
        var lastIndex = -1
        var lastDb = 0.0
        for (i in input.indices) {
            if (abs(input[i].toInt()) < 2000) continue
            val db = 20 * log10(abs(output[i].toDouble()).coerceAtLeast(0.5) / abs(input[i].toDouble()))
            if (lastIndex >= 0) {
                val step = abs(db - lastDb) / (i - lastIndex)
                assertTrue(step <= 0.1, "gain moved ${"%.3f".format(step)} dB per sample at sample $i")
            }
            lastIndex = i; lastDb = db
        }
    }

    @Test fun doubleTalkRelaxesTheCutToAThird() {
        val seconds = 9.0
        val far = speech(seconds, seed = 3)
        // The near end starts at 5 s, about 10 dB above the -35 dBFS echo.
        val near = speech(seconds, seed = 4, levelDb = -25.0).also { it.fill(0f, 0, 5 * 48_000) }
        val call = Call(far, leakDb = -15.0, near = near)
        val r = reducer()
        call.run(r, fixed(20))
        // The cut the near-end voice gets: each 10 ms block's gain, weighted by the near end's energy in it.
        var nearE = 0.0; var keptE = 0.0
        for (b in (5 * 48_000 / 480) until call.frames * 2) {
            val from = b * 480; val to = from + 480
            val ne = energy(near, from, to)
            val inE = energy(call.mic, from, to)
            if (ne <= 0 || inE <= 0) continue
            nearE += ne
            keptE += ne * energy(call.out, from, to) / inE
        }
        val cut = ratioDb(nearE, keptE)
        println("EchoReducerTest double talk, fixed 20 dB: near end cut ${"%.2f".format(cut)} dB")
        assertTrue(cut <= 20.0 / 3, "near end cut $cut dB, more than a third of 20 dB")
    }

    @Test fun headphonesGetNoAttenuation() {
        val call = Call(speech(9.0, seed = 5), leakDb = -60.0)
        val r = reducer()
        call.run(r, auto)
        println("EchoReducerTest headphones: amount ${r.effectiveAmountDb} dB")
        assertEquals(0, r.effectiveAmountDb)
        val from = 300 * FRAME // after 6 s
        assertContentEquals(call.mic.copyOfRange(from, call.mic.size), call.out.copyOfRange(from, call.out.size))
    }

    @Test fun withNoiseRemovalOffNearTalkIsNotLearnedAsEcho() {
        val seconds = 12.0
        val far = speech(seconds, seed = 13)
        // The near end talks from 5 s on, about 10 dB above the -35 dBFS echo; no voice probability at all.
        val near = speech(seconds, seed = 14, levelDb = -25.0).also { it.fill(0f, 0, 5 * 48_000) }
        val call = Call(far, leakDb = -15.0, near = near)
        val r = reducer()
        call.run(r, auto, probOf = { null })
        val cut = nearCutDb(call, near, fromSample = 5 * 48_000)
        println("EchoReducerTest no VAD, near talk: leak ${"%.1f".format(r.leakDb)} dB, amount ${r.effectiveAmountDb} dB, near end cut ${"%.2f".format(cut)} dB")
        assertTrue(abs(r.leakDb + 15) <= 1.5, "learned leak ${r.leakDb} dB, true -15 dB")
        assertTrue(cut <= r.effectiveAmountDb / 3.0, "near end cut $cut dB, more than a third of ${r.effectiveAmountDb} dB")
    }

    /** A call on speakers (leak -15 dB) under a key that remembers a headphones leak of -61.5 dB. */
    private fun assertRecoversFromALowRememberedLeak(probOf: (Int) -> Float?, label: String) {
        val memory = InMemoryEchoMemory().also { it.remember("Windows default", -61.5f) }
        val call = Call(speech(20.0, seed = 16), leakDb = -15.0)
        val r = reducer(memory, "Windows default")
        var reachedAt = -1
        call.run(r, auto, probOf = probOf, onFrame = { k -> if (reachedAt < 0 && r.effectiveAmountDb >= 28) reachedAt = k })
        println("EchoReducerTest low remembered leak, $label: leak ${"%.1f".format(r.leakDb)} dB, amount ${r.effectiveAmountDb} dB, delay ${r.delayMs} ms, reached 28 dB at ${reachedAt * 20} ms")
        assertTrue(abs(r.leakDb + 15) <= 1.5, "$label: leak ${r.leakDb} dB, true -15 dB")
        assertEquals(30, r.effectiveAmountDb, label)
        assertTrue(reachedAt in 0 until 250, "$label: Auto reached 28 dB at frame $reachedAt, not within 5 s")
        assertTrue(abs(r.delayMs - 80) <= 20, "$label: delay ${r.delayMs} ms")
        assertTrue(abs(assertNotNull(memory.leakDb("Windows default")) + 15) <= 1.5, "$label: the new leak is remembered")
    }

    @Test fun aLowRememberedLeakRecovers() {
        assertRecoversFromALowRememberedLeak({ null }, "no voice probability")
        assertRecoversFromALowRememberedLeak({ 0.9f }, "voice probability stuck high")
    }

    @Test fun headphonesInANoisyRoomGetNoAttenuation() {
        // Room noise at -50 dBFS on the mic (noise_only is about -27.5 dBFS), and no audible echo (leak -60 dB).
        val room = loop(clip("noise_only"), 3).let { n -> ShortArray(n.size) { (n[it] * 0.075).toInt().toShort() } }
        val call = Call(speech(9.0, seed = 15), leakDb = -60.0, extra = room)
        val r = reducer()
        call.run(r, auto)
        println("EchoReducerTest headphones, room at ${"%.1f".format(rmsDbfs(room))} dBFS: leak ${"%.1f".format(r.leakDb)} dB, amount ${r.effectiveAmountDb} dB")
        assertEquals(0, r.effectiveAmountDb)
        val from = 300 * FRAME
        assertContentEquals(call.mic.copyOfRange(from, call.mic.size), call.out.copyOfRange(from, call.out.size))
    }

    /** The cut the near-end voice gets from [fromSample]: each 10 ms block's gain, weighted by the near end's energy. */
    private fun nearCutDb(call: Call, near: FloatArray, fromSample: Int): Double {
        var nearE = 0.0; var keptE = 0.0
        for (b in fromSample / 480 until call.frames * 2) {
            val from = b * 480; val to = from + 480
            val ne = energy(near, from, to)
            val inE = energy(call.mic, from, to)
            if (ne <= 0 || inE <= 0) continue
            nearE += ne
            keptE += ne * energy(call.out, from, to) / inE
        }
        return ratioDb(nearE, keptE)
    }

    @Test fun aSilentFarEndWithALoudFanIsNotAttenuated() {
        val fan = loop(clip("noise_only"), 3)
        val call = Call(FloatArray(fan.size), extra = fan, farSilent = true)
        val r = reducer()
        call.run(r, auto)
        assertContentEquals(call.mic, call.out)
    }

    @Test fun findsTheEchoAt150Ms() {
        val call = Call(speech(10.0, seed = 6), delayMs = 150, leakDb = -15.0)
        val r = reducer()
        call.run(r, fixed(20))
        val cut = call.cutDb(call.echoFrames(from = 300))
        println("EchoReducerTest 150 ms latency: delay ${r.delayMs} ms, cut ${"%.2f".format(cut)} dB")
        assertTrue(abs(r.delayMs - 150) <= 20, "found the echo at ${r.delayMs} ms")
        assertTrue(cut >= 20, "cut $cut dB")
    }

    /** Windows: the far-end time is taken before the device queue and DirectSound latency, so real delays pass 200 ms. */
    @Test fun findsTheEchoAt260Ms() {
        val call = Call(speech(10.0, seed = 6), delayMs = 260, leakDb = -15.0)
        val r = reducer()
        call.run(r, fixed(20))
        val cut = call.cutDb(call.echoFrames(from = 300))
        println("EchoReducerTest 260 ms latency: delay ${r.delayMs} ms, cut ${"%.2f".format(cut)} dB")
        assertTrue(abs(r.delayMs - 260) <= 20, "found the echo at ${r.delayMs} ms")
        assertTrue(cut >= 20, "cut $cut dB")
    }

    /** A steady leak isn't rewritten every 2.5 s: on the PC each write rewrites config.json. */
    @Test fun anUnchangedLeakIsNotRememberedAgain() {
        val writes = mutableListOf<Float>()
        val memory = object : EchoMemory {
            override fun leakDb(speakerKey: String): Float? = null
            override fun remember(speakerKey: String, leakDb: Float) { writes += leakDb }
        }
        val call = Call(speech(30.0, seed = 7), leakDb = -15.0)
        call.run(reducer(memory, "Speakers"), auto)
        println("EchoReducerTest steady leak: remembered $writes")
        assertTrue(writes.isNotEmpty(), "the leak is remembered")
        assertTrue(abs(writes.last() + 15) <= 2, "remembered ${writes.last()} dB")
        for (i in 1 until writes.size) assertTrue(abs(writes[i] - writes[i - 1]) >= 0.5f, "rewritten with a change under 0.5 dB: $writes")
    }

    @Test fun aNewCallStartsFromTheRememberedLeak() {
        val memory = InMemoryEchoMemory()
        val call = Call(speech(10.0, seed = 7), leakDb = -15.0)
        val first = reducer(memory, "Speakers")
        assertEquals(12, first.effectiveAmountDb, "Auto starts at 12 dB before anything is measured")
        call.run(first, auto)
        val remembered = assertNotNull(memory.leakDb("Speakers"))
        println("EchoReducerTest memory: remembered leak ${"%.1f".format(remembered)} dB")
        assertTrue(abs(remembered + 15) <= 2, "remembered leak $remembered dB")

        val second = EchoReducer(memory, FarEndReference())
        second.onCallStart("Speakers")
        assertEquals(30, second.effectiveAmountDb, "starts from the remembered leak")
        second.onCallStart("Headset")
        assertEquals(12, second.effectiveAmountDb, "another speaker starts fresh")
    }

    @Test fun farEndReferenceReportsWhatPlayedAndForgetsAfter400Ms() {
        val far = FarEndReference()
        assertEquals(-100f, far.levelAt(0))
        for (k in 0 until 30) far.push(-20f - k, k * 20L)
        assertEquals(-20f - 29, far.levelAt(29 * 20L + 5))
        assertEquals(-20f - 25, far.levelAt(25 * 20L))
        assertEquals(-20f - 25, far.levelAt(25 * 20L + 19))
        assertEquals(-100f, far.levelAt(29 * 20L - 400 - 20), "older than 400 ms is forgotten")
        assertEquals(-100f, far.levelAt(29 * 20L + 200), "nothing played yet at that time")
    }

    @Test fun settingsAreClampedHere() {
        val call = Call(speech(3.0, seed = 8), leakDb = -15.0)
        val r = reducer()
        call.run(r, fixed(99))
        assertEquals(30, r.effectiveAmountDb)
        assertTrue(sqrt(energy(call.out)) > 0)
    }
}
