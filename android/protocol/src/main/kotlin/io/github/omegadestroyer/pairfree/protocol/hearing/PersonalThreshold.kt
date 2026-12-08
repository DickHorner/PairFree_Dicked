package io.github.omegadestroyer.pairfree.protocol.hearing

/** A boundary or an uncertain result is not a measured threshold. */
public enum class ThresholdStatus { VALID, BELOW_RANGE, ABOVE_RANGE, UNCERTAIN }

public data class ThresholdResult(val status: ThresholdStatus, val levelDbfs: Int? = null) {
    init {
        require((status == ThresholdStatus.VALID) == (levelDbfs != null))
    }
}

/**
 * One frequency and one ear, including the 1 kHz preflight. Modified Hughson-Westlake: 5 dB up after a miss,
 * 10 dB down after a hit; confirm with at least two of three ascending presentations at the same level.
 * The caller supplies the device's checked digital peak-dBFS window. This class neither plays audio nor sets volume.
 */
public class PersonalThresholdStaircase(private val minDbfs: Int, private val maxDbfs: Int) {
    public class Trial(public val number: Int, public val levelDbfs: Int)

    init {
        // A digital grid, not a claim about acoustic safety. Both limits must be on the 5 dB grid.
        require(isValidWindow(minDbfs, maxDbfs))
    }

    public var current: Trial? = Trial(1, minDbfs)
        private set
    public var result: ThresholdResult? = null
        private set

    private var ascending = false
    private var heardAny = false
    private val responses = mutableMapOf<Int, MutableList<Boolean>>()

    /** Ignore a repeated or late callback, including one from a different test. */
    public fun answer(trial: Trial, heard: Boolean) {
        if (trial !== current) return
        val db = trial.levelDbfs
        if (db == minDbfs && heard) {
            done(ThresholdStatus.BELOW_RANGE)
            return
        }
        if (db == maxDbfs && !heard) {
            done(if (heardAny) ThresholdStatus.UNCERTAIN else ThresholdStatus.ABOVE_RANGE)
            return
        }
        if (heard) heardAny = true
        if (ascending) {
            val answers = responses.getOrPut(db) { mutableListOf() }
            if (answers.size == 3) answers.removeAt(0)
            answers.add(heard)
            if (answers.size == 3 && answers.count { it } >= 2) {
                if (db == maxDbfs) done(ThresholdStatus.UNCERTAIN) else done(ThresholdStatus.VALID, db)
                return
            }
        }
        if (trial.number >= MAX_TRIALS) {
            done(ThresholdStatus.UNCERTAIN)
            return
        }
        ascending = !heard
        val next = if (heard) maxOf(minDbfs, db - 10) else minOf(maxDbfs, db + 5)
        current = Trial(trial.number + 1, next)
    }

    private fun done(status: ThresholdStatus, db: Int? = null) {
        result = ThresholdResult(status, db)
        current = null
    }

    public companion object {
        public const val MAX_TRIALS: Int = 64

        /** Structural digital limits only; a device's acoustic limits must be checked separately. */
        public fun isValidWindow(minDbfs: Int, maxDbfs: Int): Boolean =
            minDbfs in -120..-20 && maxDbfs in (minDbfs + 15)..-5 && minDbfs % 5 == 0 && maxDbfs % 5 == 0
    }
}
