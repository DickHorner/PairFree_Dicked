package io.github.omegadestroyer.pairfree.protocol.hearing

import kotlin.math.ln

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RelativeThresholdCompensationTest {
    private fun profile(vararg points: Pair<Int, Int>): Map<Int, ThresholdResult> =
        points.toMap().mapValues { ThresholdResult(ThresholdStatus.VALID, it.value) }

    @Test
    fun normalShapeOnTheFiveDbGridNeedsNoCorrection() {
        val p = profile(250 to -50, 500 to -55, 1000 to -60, 2000 to -60, 3000 to -65, 4000 to -55, 6000 to -50, 8000 to -50)
        assertEquals(List(p.size) { 0.0 }, RelativeThresholdCompensation.onFrequencies(p, p.keys.toList()))
    }

    @Test
    fun offsetDoesNotChangeTheCorrection() {
        val p = profile(1000 to -60, 4000 to -35, 6000 to -25)
        val louder = p.mapValues { ThresholdResult(ThresholdStatus.VALID, it.value.levelDbfs!! - 10) }
        val freqs = listOf(1000, 4000, 5000, 6000)
        assertEquals(RelativeThresholdCompensation.onFrequencies(p, freqs), RelativeThresholdCompensation.onFrequencies(louder, freqs))
    }

    @Test
    fun partialGainAndCap() {
        val p = profile(1000 to -60, 4000 to -35, 6000 to -20)
        val gains = RelativeThresholdCompensation.onFrequencies(p, listOf(1000, 4000, 6000))
        assertEquals(0.0, gains[0])
        assertEquals(16.0 / 3.0, gains[1], 1e-9)
        assertEquals(6.0, gains[2])
    }

    @Test
    fun missingAnchorOrInvalidLevelIsNotEvidenceForBoost() {
        val p = profile(4000 to -35)
        assertEquals(listOf(0.0), RelativeThresholdCompensation.onFrequencies(p, listOf(4000)))
        assertEquals(listOf(0.0), RelativeThresholdCompensation.onFrequencies(p + (1000 to ThresholdResult(ThresholdStatus.BELOW_RANGE)), listOf(4000)))
        val corrupt = profile(1000 to -60, 4000 to Int.MAX_VALUE)
        assertEquals(listOf(0.0), RelativeThresholdCompensation.onFrequencies(corrupt, listOf(4000)))
    }

    @Test
    fun interpolationOnlyBetweenAdjacentValidReferencePoints() {
        val p = profile(125 to -10, 500 to -35, 1000 to -60, 4000 to -35, 8000 to -20) +
            (6000 to ThresholdResult(ThresholdStatus.UNCERTAIN))
        val freqs = listOf(125, 200, 300, 750, 3000, 5000, 6000, 7000, 9000)
        val gains = RelativeThresholdCompensation.onFrequencies(p, freqs)
        val at500 = (25.0 - 5.5 - 5.0) / 3.0
        assertEquals(at500 * (1.0 - ln(1.5) / ln(2.0)), gains[3], 1e-9)
        assertEquals(List(freqs.size - 1) { 0.0 }, gains.filterIndexed { i, _ -> i != 3 })
    }

    @Test
    fun sharedStereoUsesTheSmallerGainAndRequiresBothEars() {
        val l = profile(1000 to -60, 4000 to -35, 6000 to -20)
        val r = profile(1000 to -60, 4000 to -45)
        assertEquals(listOf(2.0, 0.0), RelativeThresholdCompensation.shared(l, r, listOf(4000, 6000)))
        assertEquals(listOf(0.0, 0.0), RelativeThresholdCompensation.shared(l, emptyMap(), listOf(4000, 6000)))
    }
}
