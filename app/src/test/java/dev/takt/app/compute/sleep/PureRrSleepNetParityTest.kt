package dev.takt.app.compute.sleep

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PureRrSleepNetParityTest {

    @Serializable
    private data class ParityFixture(
        val epochs: Int,
        val features: Int,
        val x: List<List<Float>>,
        val logits: List<List<Float>>
    )

    @Test
    fun pureKotlinEngineMatchesPyTorchLogitsWithin1e4AndRunsFast() {
        assertTrue("PureRrSleepNetEngine must load /takt_rr_sleep_nn_v2.bin from classpath", PureRrSleepNetEngine.isAvailable)

        val jsonText = javaClass.getResourceAsStream("/takt_rr_sleep_nn_parity.json")
            ?.bufferedReader()
            ?.use { it.readText() }
        assertNotNull("Parity fixture /takt_rr_sleep_nn_parity.json must exist in test resources", jsonText)

        val fixture = Json.decodeFromString(ParityFixture.serializer(), jsonText!!)
        val input = Array(fixture.epochs) { t ->
            FloatArray(fixture.features) { c -> fixture.x[t][c] }
        }
        val actual = PureRrSleepNetEngine.forwardLogits(input)
        assertNotNull(actual)
        assertEquals(fixture.epochs, actual!!.size)

        var maxAbsDiff = 0.0f
        var argmaxMatches = 0
        for (t in 0 until fixture.epochs) {
            var expArg = 0
            var actArg = 0
            for (c in 0 until 4) {
                val e = fixture.logits[t][c]
                val a = actual[t][c]
                val diff = abs(a - e)
                if (diff > maxAbsDiff) maxAbsDiff = diff
                if (e > fixture.logits[t][expArg]) expArg = c
                if (a > actual[t][actArg]) actArg = c
            }
            if (expArg == actArg) argmaxMatches++
        }
        println("PURE_KOTLIN_NN_PARITY: maxAbsDiff=$maxAbsDiff, argmaxMatches=$argmaxMatches/${fixture.epochs}")
        assertTrue("Pure-Kotlin NN logits must match PyTorch within 1e-4 (got $maxAbsDiff)", maxAbsDiff < 1e-4f)
        assertEquals("Argmax predictions must match PyTorch 100%", fixture.epochs, argmaxMatches)

        // Latency sanity check on a full 8-hour night (960 epochs)
        val fullNight = Array(960) { t -> input[t % fixture.epochs] }
        val t0 = System.nanoTime()
        val fullOut = PureRrSleepNetEngine.forwardLogits(fullNight)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        assertNotNull(fullOut)
        assertEquals(960, fullOut!!.size)
        println("PURE_KOTLIN_NN_LATENCY_8H: ${"%.1f".format(ms)} ms")
        assertTrue("8-hour night pure-Kotlin inference must stay < 1000 ms (got ${ms} ms)", ms < 1000.0)
    }
}
