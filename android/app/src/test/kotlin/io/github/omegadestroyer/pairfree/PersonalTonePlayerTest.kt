package io.github.omegadestroyer.pairfree

import io.github.omegadestroyer.pairfree.hearing.PersonalRouteCheck
import io.github.omegadestroyer.pairfree.hearing.PersonalToneResponse
import io.github.omegadestroyer.pairfree.hearing.TonePlayer
import io.github.omegadestroyer.pairfree.hearing.personalRouteCheck
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PersonalTonePlayerTest {
    @Test
    fun aResponseIsLatchedOnceUntilTheToneFinishes() {
        val response = PersonalToneResponse()
        assertFalse(response.accept())
        assertFalse(response.readyToFinish)
        assertTrue(response.open())
        assertFalse(response.open())
        assertTrue(response.listening)
        assertTrue(response.accept())
        assertTrue(response.heard)
        assertTrue(response.readyToFinish)
        assertFalse(response.listening)
        assertFalse(response.accept())
        assertFalse(response.open())

        response.reset()
        assertFalse(response.heard)
        assertFalse(response.readyToFinish)
        assertFalse(response.accept())
        assertTrue(response.open())
        assertTrue(response.readyToFinish)
        assertFalse(response.heard)
    }

    @Test
    fun onlyExactSingleRouteIsAccepted() {
        assertEquals(PersonalRouteCheck.READY, personalRouteCheck(7, listOf(7), false, true))
        assertEquals(PersonalRouteCheck.READY, personalRouteCheck(7, listOf(7), true, false))
        for (ids in listOf(listOf(8), listOf(7, 8), listOf(7, 7))) {
            assertEquals(PersonalRouteCheck.REJECT, personalRouteCheck(7, ids, false, true))
            assertEquals(PersonalRouteCheck.REJECT, personalRouteCheck(7, ids, true, false))
        }
    }

    @Test
    fun unknownRouteWaitsOnlyWhileMutedAndWithinLead() {
        assertEquals(PersonalRouteCheck.WAIT, personalRouteCheck(7, emptyList(), false, true))
        assertEquals(PersonalRouteCheck.REJECT, personalRouteCheck(7, emptyList(), false, false))
        assertEquals(PersonalRouteCheck.REJECT, personalRouteCheck(7, emptyList(), true, true))
        assertEquals(PersonalRouteCheck.REJECT, personalRouteCheck(7, listOf(7), false, false))
    }

    @Test
    fun rampedSineHasBoundedPeakAndOnlyTheRequestedChannel() {
        val lead = 24_000
        val tail = 12_000
        for (side in listOf(TonePlayer.LEFT, TonePlayer.RIGHT)) {
            val samples = TonePlayer.sineSamples(1000f, -40f, 1, side, lead, tail)
            assertEquals((lead + 48_000 + tail) * 2, samples.size)
            assertTrue(samples.take(lead * 2).all { it == 0f })
            assertTrue(samples.takeLast(tail * 2).all { it == 0f })
            val channel = if (side == TonePlayer.LEFT) 0 else 1
            assertTrue((1 - channel until samples.size step 2).all { samples[it] == 0f })
            assertEquals(0f, samples[lead * 2 + channel])
            assertEquals(0f, samples[(lead + 47_999) * 2 + channel])
            assertEquals(0.01, samples.maxOf { abs(it) }.toDouble(), 1e-7)
        }
    }

    @Test
    fun ordinaryVendorToneHasSameLengthAndBothChannels() {
        val samples = TonePlayer.sineSamples(1000f, -60f, 1, TonePlayer.BOTH)
        assertEquals(96_000, samples.size)
        assertTrue((0 until samples.size step 2).all { samples[it] == samples[it + 1] })
        assertEquals(0.001, samples.maxOf { abs(it) }.toDouble(), 1e-7)
    }
}
