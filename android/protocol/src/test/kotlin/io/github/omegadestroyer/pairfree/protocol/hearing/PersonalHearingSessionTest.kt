package io.github.omegadestroyer.pairfree.protocol.hearing

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PersonalHearingSessionTest {
    private fun session() = PersonalHearingTest(-90, -20, Random(42))

    private fun run(t: PersonalHearingTest, threshold: (Boolean, Int, Int) -> Int) {
        var count = 0
        while (true) {
            val trial = t.current ?: break
            assertTrue(++count < 3000)
            assertTrue(trial.pauseMillis in 500..1000)
            val passes = t.measurements(trial.left)[trial.hz]?.readings?.size ?: 0
            t.answer(trial, trial.levelDbfs?.let { it >= threshold(trial.left, trial.hz, passes) } ?: false)
        }
    }

    @Test
    fun preflightBothEarsBeforeOtherFrequencies() {
        val t = session()
        assertTrue(t.current!!.left)
        assertEquals(1000, t.current!!.hz)
        while (t.measurements(true).isEmpty()) {
            val trial = t.current!!
            t.answer(trial, trial.levelDbfs?.let { it >= -60 } ?: false)
        }
        assertTrue(!t.current!!.left)
        assertEquals(1000, t.current!!.hz)
        assertTrue(t.thresholds(true).isEmpty())
    }

    @Test
    fun measuresAllFrequenciesAndRepeatsOnlyCandidatesAndAnchors() {
        val t = session()
        run(t) { left, hz, _ -> if (left && hz == 4000) -35 else if (left) -60 else -65 }
        assertEquals(PersonalHearingTest.State.COMPLETE, t.state)
        assertEquals(setOf(125, 250, 500, 1000, 2000, 3000, 4000, 6000, 8000), t.thresholds(true).keys)
        assertEquals(t.thresholds(true).keys, t.thresholds(false).keys)
        assertEquals(2, t.measurements(true).getValue(1000).readings.size)
        assertEquals(2, t.measurements(false).getValue(1000).readings.size)
        assertEquals(2, t.measurements(true).getValue(4000).readings.size)
        assertEquals(1, t.measurements(false).getValue(4000).readings.size)
        assertEquals(0, t.measurements(true).getValue(4000).uncertaintyDb)
        assertEquals(-60, t.thresholds(true).getValue(125).levelDbfs)
        assertEquals(-65, t.thresholds(false).getValue(125).levelDbfs)
        assertEquals(t.total, t.completed)
    }

    @Test
    fun aBadPreflightStopsWithoutExportingThresholds() {
        val t = session()
        run(t) { _, _, _ -> 0 }
        assertEquals(PersonalHearingTest.State.PREFLIGHT_FAILED, t.state)
        assertEquals(ThresholdStatus.ABOVE_RANGE, t.measurements(true).getValue(1000).threshold.status)
        assertTrue(t.measurements(false).isEmpty())
        assertTrue(t.thresholds(true).isEmpty())
    }

    @Test
    fun rightEarFloorStopsAfterLeftPreflight() {
        val t = session()
        run(t) { left, _, _ -> if (left) -60 else -100 }
        assertEquals(PersonalHearingTest.State.PREFLIGHT_FAILED, t.state)
        assertEquals(ThresholdStatus.VALID, t.measurements(true).getValue(1000).threshold.status)
        assertEquals(ThresholdStatus.BELOW_RANGE, t.measurements(false).getValue(1000).threshold.status)
        assertTrue(t.thresholds(true).isEmpty())
    }

    @Test
    fun corruptRawLevelsCannotProduceAnAggregatedThreshold() {
        val bad = ThresholdResult(ThresholdStatus.VALID, Int.MIN_VALUE)
        val valid = ThresholdResult(ThresholdStatus.VALID, -60)
        assertTrue(runCatching { PersonalHearingPoint(listOf(bad, valid)) }.isFailure)
    }

    @Test
    fun silentFalsePositiveInvalidatesSession() {
        val t = session()
        while (t.current!!.levelDbfs != null) {
            val trial = t.current!!
            t.answer(trial, trial.levelDbfs!! >= -60)
        }
        t.answer(t.current!!, true)
        assertEquals(PersonalHearingTest.State.UNRELIABLE, t.state)
        assertNull(t.current)
        assertTrue(t.thresholds(true).isEmpty())
        assertTrue(t.thresholds(false).isEmpty())
    }

    @Test
    fun discordantCorrectionCandidateIsNotUsed() {
        val t = session()
        run(t) { left, hz, passes -> if (left && hz == 4000) if (passes == 0) -35 else -50 else -60 }
        assertEquals(PersonalHearingTest.State.COMPLETE, t.state)
        val point = t.measurements(true).getValue(4000)
        assertEquals(listOf(-35, -50), point.readings.map { it.levelDbfs })
        assertEquals(15, point.uncertaintyDb)
        assertEquals(ThresholdResult(ThresholdStatus.UNCERTAIN), point.threshold)
        assertEquals(listOf(0.0), RelativeThresholdCompensation.onFrequencies(t.thresholds(true), listOf(4000)))
    }

    @Test
    fun inconsistentAnchorPreventsCorrection() {
        val t = session()
        run(t) { left, hz, passes -> if (left && hz == 1000 && passes == 1) -45 else -60 }
        assertEquals(PersonalHearingTest.State.UNRELIABLE, t.state)
        assertTrue(t.thresholds(true).isEmpty())
        assertTrue(t.thresholds(false).isEmpty())
    }

    @Test
    fun cancelAndStaleCallbacksDoNotAdvance() {
        val t = session()
        val trial = t.current!!
        t.answer(trial, false)
        val next = t.current!!
        t.answer(trial, true)
        assertTrue(t.current === next)
        t.cancel()
        t.answer(next, true)
        assertEquals(PersonalHearingTest.State.CANCELLED, t.state)
        assertNull(t.current)
        assertTrue(t.thresholds(true).isEmpty())
    }
}
