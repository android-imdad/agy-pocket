package io.github.androidimdad.agypocket.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffTest {
    @Test
    fun ceilingDoublesFromTheBase() {
        val backoff = Backoff(baseMillis = 1_000, capMillis = 60_000, random = { 1.0 })
        val delays = List(8) { backoff.nextDelayMillis() }
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000), delays)
    }

    @Test
    fun neverExceedsTheCapEvenAfterManyAttempts() {
        val backoff = Backoff(baseMillis = 1_000, capMillis = 60_000, random = { 1.0 })
        repeat(1_000) { assertTrue(backoff.nextDelayMillis() <= 60_000) }
        assertEquals(60_000, backoff.ceilingMillis(Int.MAX_VALUE))
        assertEquals(60_000, backoff.ceilingMillis(62))
    }

    @Test
    fun resetStartsOverAtTheBase() {
        val backoff = Backoff(baseMillis = 1_000, capMillis = 60_000, random = { 1.0 })
        repeat(10) { backoff.nextDelayMillis() }
        assertEquals(60_000, backoff.nextDelayMillis())
        backoff.reset()
        assertEquals(0, backoff.attempt)
        assertEquals(1_000, backoff.nextDelayMillis())
        assertEquals(2_000, backoff.nextDelayMillis())
    }

    @Test
    fun jitterStaysWithinHalfToFullCeiling() {
        val seeded = Random(42)
        val backoff = Backoff(baseMillis = 1_000, capMillis = 60_000, random = { seeded.nextDouble() })
        val seen = HashSet<Long>()
        repeat(500) { run ->
            if (run % 25 == 0) backoff.reset()
            val ceiling = backoff.ceilingMillis(backoff.attempt)
            val delay = backoff.nextDelayMillis()
            assertTrue("delay $delay below ${ceiling / 2}", delay >= ceiling / 2)
            assertTrue("delay $delay above $ceiling", delay <= ceiling)
            seen += delay
        }
        assertTrue("jitter should vary the delays", seen.size > 100)
    }

    @Test
    fun jitterExtremesAreHalfAndFullCeiling() {
        val low = Backoff(baseMillis = 1_000, capMillis = 60_000, random = { 0.0 })
        assertEquals(listOf(500L, 1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000), List(8) { low.nextDelayMillis() })
        // Out-of-range random values are clamped.
        assertEquals(1_000, Backoff(random = { 7.0 }).nextDelayMillis())
        assertEquals(500, Backoff(random = { -3.0 }).nextDelayMillis())
    }

    @Test
    fun defaultRandomStaysInBounds() {
        val backoff = Backoff()
        repeat(200) {
            val ceiling = backoff.ceilingMillis(backoff.attempt)
            val delay = backoff.nextDelayMillis()
            assertTrue(delay in ceiling / 2..ceiling)
        }
    }
}
