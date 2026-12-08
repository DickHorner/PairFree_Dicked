package io.github.omegadestroyer.pairfree.protocol.hearing

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/** Raw passes are retained; only agreeing valid passes produce a repeated threshold. */
public data class PersonalHearingPoint(val readings: List<ThresholdResult>) {
    init {
        require(readings.size in 1..2)
        require(readings.all { it.levelDbfs == null || it.levelDbfs in -120..-5 })
    }

    public val uncertaintyDb: Int?
        get() {
            val a = readings.first().levelDbfs ?: return null
            val b = readings.getOrNull(1)?.levelDbfs ?: return null
            return abs(a - b)
        }

    public val threshold: ThresholdResult
        get() {
            val first = readings.first()
            val second = readings.getOrNull(1) ?: return first
            if (first.status == second.status && first.status != ThresholdStatus.VALID) return first
            val spread = uncertaintyDb
            return if (spread != null && spread <= 5) {
                ThresholdResult(ThresholdStatus.VALID, readings.map { it.levelDbfs!! }.average().roundToInt())
            } else ThresholdResult(ThresholdStatus.UNCERTAIN)
        }
}

/**
 * The Personal Sound session, independent of Android audio. Both 1 kHz preflights must pass before other tones.
 * Repeat the anchor and repeat only uncertain points or points that would receive RTC boost. A heard silent trial
 * invalidates the session. The caller must enforce the checked device window, routing, tone duration and lifecycle.
 */
public class PersonalHearingTest(public val minDbfs: Int, public val maxDbfs: Int, private val random: Random = Random.Default) {
    public enum class State { RUNNING, COMPLETE, PREFLIGHT_FAILED, UNRELIABLE, CANCELLED }

    /** Null level means a silent trial, not a tone at the lower limit. */
    public class Trial(public val left: Boolean, public val hz: Int, public val levelDbfs: Int?, public val pauseMillis: Int)

    private data class Step(val left: Boolean, val hz: Int)

    private val steps = mutableListOf(Step(true, 1000), Step(false, 1000)).apply {
        for (left in listOf(true, false)) for (hz in ORDER.drop(1)) add(Step(left, hz))
    }
    private val primaryCount = steps.size
    private val readings = mutableMapOf<Step, MutableList<ThresholdResult>>()
    private var index = 0
    private var staircase = PersonalThresholdStaircase(minDbfs, maxDbfs)
    private var untilCatch = random.nextInt(8, 13)

    public var state: State = State.RUNNING
        private set
    public var current: Trial? = nextTrial()
        private set

    public val completed: Int get() = index
    public val total: Int get() = steps.size

    /** Includes raw passes even after a failed preflight, for explaining the result. */
    public fun measurements(left: Boolean): Map<Int, PersonalHearingPoint> = readings.entries.filter { it.key.left == left }
        .associate { it.key.hz to PersonalHearingPoint(it.value.toList()) }

    /** Only a completed reliable session may supply thresholds to the correction. */
    public fun thresholds(left: Boolean): Map<Int, ThresholdResult> =
        if (state == State.COMPLETE) measurements(left).mapValues { it.value.threshold } else emptyMap()

    public fun cancel() {
        if (state == State.RUNNING) finish(State.CANCELLED)
    }

    public fun answer(trial: Trial, heard: Boolean) {
        if (trial !== current) return
        if (trial.levelDbfs == null) {
            if (heard) finish(State.UNRELIABLE)
            else {
                untilCatch = random.nextInt(8, 13)
                current = nextTrial()
            }
            return
        }
        untilCatch--
        staircase.answer(staircase.current!!, heard)
        val result = staircase.result
        if (result != null) {
            val step = steps[index]
            val passes = readings.getOrPut(step) { mutableListOf() }
            passes.add(result)
            if (index < 2 && result.status != ThresholdStatus.VALID) {
                finish(State.PREFLIGHT_FAILED)
                return
            }
            if (step.hz == 1000 && passes.size == 2 && PersonalHearingPoint(passes).threshold.status != ThresholdStatus.VALID) {
                finish(State.UNRELIABLE)
                return
            }
            index++
            if (index == primaryCount) addRepeats()
            if (index == steps.size) {
                finish(State.COMPLETE)
                return
            }
            staircase = PersonalThresholdStaircase(minDbfs, maxDbfs)
        }
        current = nextTrial()
    }

    private fun addRepeats() {
        for (left in listOf(true, false)) {
            val points = measurements(left)
            val gains = RelativeThresholdCompensation.onFrequencies(points.mapValues { it.value.threshold }, FREQUENCIES)
            for ((hz, gain) in FREQUENCIES.zip(gains)) {
                val point = points.getValue(hz)
                if (point.readings.size == 1 && (gain > 0.0 || point.threshold.status == ThresholdStatus.UNCERTAIN)) steps.add(Step(left, hz))
            }
        }
    }

    private fun nextTrial(): Trial {
        val step = steps[index]
        return Trial(step.left, step.hz, if (untilCatch == 0) null else staircase.current!!.levelDbfs, random.nextInt(500, 1001))
    }

    private fun finish(result: State) {
        state = result
        current = null
    }

    public companion object {
        private val ORDER = listOf(1000, 2000, 3000, 4000, 6000, 8000, 1000, 500, 250, 125)
        public val FREQUENCIES: List<Int> = ORDER.distinct()
        public const val SECONDS: Int = 1
        public const val VERSION: Int = 1
    }
}
