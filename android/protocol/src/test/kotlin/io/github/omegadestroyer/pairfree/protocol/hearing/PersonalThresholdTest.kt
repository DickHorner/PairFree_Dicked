package io.github.omegadestroyer.pairfree.protocol.hearing

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PersonalThresholdTest {
    private fun run(hears: (Int) -> Boolean): ThresholdResult {
        val t = PersonalThresholdStaircase(-90, -20)
        var count = 0
        while (true) {
            val trial = t.current ?: break
            assertTrue(++count <= PersonalThresholdStaircase.MAX_TRIALS)
            assertTrue(trial.levelDbfs in -90..-20)
            t.answer(trial, hears(trial.levelDbfs))
        }
        return t.result!!
    }

    @Test
    fun confirmsInteriorThresholds() {
        for (db in -85..-25 step 5) {
            assertEquals(ThresholdResult(ThresholdStatus.VALID, db), run { it >= db })
        }
    }

    @Test
    fun boundariesAreNotThresholds() {
        assertEquals(ThresholdResult(ThresholdStatus.BELOW_RANGE), run { true })
        assertEquals(ThresholdResult(ThresholdStatus.ABOVE_RANGE), run { false })
        assertEquals(ThresholdResult(ThresholdStatus.UNCERTAIN), run { it >= -20 })
    }

    @Test
    fun startsQuietAndStepsUpFiveDownTen() {
        val t = PersonalThresholdStaircase(-90, -20)
        assertEquals(-90, t.current!!.levelDbfs)
        t.answer(t.current!!, false)
        assertEquals(-85, t.current!!.levelDbfs)
        t.answer(t.current!!, false)
        assertEquals(-80, t.current!!.levelDbfs)
        t.answer(t.current!!, true)
        assertEquals(-90, t.current!!.levelDbfs)
        assertNull(t.result)
    }

    @Test
    fun requiresRepeatedAscendingResponses() {
        val t = PersonalThresholdStaircase(-90, -20)
        var hits = 0
        while (t.current != null) {
            val trial = t.current!!
            val heard = trial.levelDbfs >= -60
            if (heard) hits++
            t.answer(trial, heard)
            if (hits < 3) assertNull(t.result)
        }
        assertEquals(ThresholdResult(ThresholdStatus.VALID, -60), t.result)
        assertEquals(3, hits)
    }

    @Test
    fun twoOfThreeAscendingResponsesAreEnough() {
        var atThreshold = 0
        val result = run { db ->
            when {
                db < -60 -> false
                db == -60 -> ++atThreshold <= 2
                else -> true
            }
        }
        assertEquals(ThresholdResult(ThresholdStatus.VALID, -60), result)
        assertEquals(3, atThreshold)
    }

    @Test
    fun runsOutOfTrialsWithoutInventingAThreshold() {
        val t = PersonalThresholdStaircase(-120, -5)
        var threshold = -100
        var count = 0
        while (true) {
            val trial = t.current ?: break
            val heard = trial.levelDbfs >= threshold
            if (heard) threshold += 5
            t.answer(trial, heard)
            count++
        }
        assertEquals(PersonalThresholdStaircase.MAX_TRIALS, count)
        assertEquals(ThresholdResult(ThresholdStatus.UNCERTAIN), t.result)
    }

    @Test
    fun rejectsLateAndForeignAnswers() {
        val t = PersonalThresholdStaircase(-90, -20)
        val first = t.current!!
        t.answer(PersonalThresholdStaircase(-90, -20).current!!, true)
        assertTrue(t.current === first)
        t.answer(first, false)
        val next = t.current!!
        t.answer(first, true)
        assertTrue(t.current === next)
        assertNull(t.result)
    }

    @Test
    fun contradictoryAnswersTerminateWithinBounds() {
        val random = Random(42)
        repeat(256) { run { random.nextBoolean() } }
    }
}
