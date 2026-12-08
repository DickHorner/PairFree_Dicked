package io.github.omegadestroyer.pairfree.protocol.hearing

import kotlin.math.ln


// HeadMatch NORMAL_RELATIVE_SHAPE_DB, commit a4a9efc6aced80a8337a5606ddcc0d3c8a6b1c7e.
// Derived there from ISO 389-8/HDA 200, not a universal IEM reference or an independently verified ISO table.
private val referenceDb = mapOf(250 to 12.5, 500 to 5.5, 1000 to 0.0, 2000 to -1.0, 3000 to -3.0, 4000 to 4.0, 6000 to 11.5, 8000 to 12.0)

/**
 * Experimental static correction of relative threshold shape, not clinical hearing loss. The input must contain
 * only confirmed thresholds as VALID; session-level repeatability checks belong to the measurement, not this fit.
 * Normalizing each ear separately removes a common level offset, including any broadband L/R difference.
 */
public object RelativeThresholdCompensation {
    public const val VERSION: Int = 1
    public const val REFERENCE_VERSION: String = "headmatch-a4a9efc6-hda200"
    private const val FRACTION = 1.0 / 3.0
    private const val DEADBAND_DB = 5.0
    private const val MAX_GAIN_DB = 6.0

    /** Target response in dB, not hardware band settings. No gain outside the reference or across missing measurements. */
    public fun onFrequencies(thresholds: Map<Int, ThresholdResult>, frequenciesHz: List<Int>): List<Double> {
        val anchor = level(thresholds[1000]) ?: return List(frequenciesHz.size) { 0.0 }
        val points = referenceDb.mapValues { (hz, ref) ->
            level(thresholds[hz])?.let { ((it - anchor - ref - DEADBAND_DB) * FRACTION).coerceIn(0.0, MAX_GAIN_DB) }
        }
        val hz = points.keys.toList()
        return frequenciesHz.map { f ->
            if (f in points) points[f] ?: 0.0
            else {
                val i = hz.indexOfLast { it < f }
                if (i < 0 || i == hz.lastIndex) 0.0
                else {
                    val lo = points[hz[i]]
                    val hi = points[hz[i + 1]]
                    if (lo == null || hi == null) 0.0
                    else lo + (hi - lo) * ln(f.toDouble() / hz[i]) / ln(hz[i + 1].toDouble() / hz[i])
                }
            }
        }
    }

    /** A shared stereo EQ must not exceed the correction supported by either ear. */
    public fun shared(left: Map<Int, ThresholdResult>, right: Map<Int, ThresholdResult>, frequenciesHz: List<Int>): List<Double> =
        onFrequencies(left, frequenciesHz).zip(onFrequencies(right, frequenciesHz)) { l, r -> minOf(l, r) }

    private fun level(result: ThresholdResult?): Int? = result?.levelDbfs?.takeIf { it in -120..-5 }
}
