package io.github.omegadestroyer.pairfree.hearing

import io.github.omegadestroyer.pairfree.eq.Stored
import io.github.omegadestroyer.pairfree.eq.Stored.array
import io.github.omegadestroyer.pairfree.eq.Stored.objects
import io.github.omegadestroyer.pairfree.eq.TextStore
import io.github.omegadestroyer.pairfree.protocol.hearing.PersonalHearingPoint
import io.github.omegadestroyer.pairfree.protocol.hearing.PersonalHearingTest
import io.github.omegadestroyer.pairfree.protocol.hearing.PersonalThresholdStaircase
import io.github.omegadestroyer.pairfree.protocol.hearing.RelativeThresholdCompensation
import io.github.omegadestroyer.pairfree.protocol.hearing.ThresholdResult
import io.github.omegadestroyer.pairfree.protocol.hearing.ThresholdStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Conditions captured for one completed measurement, not a prescription for choosing a safe volume. */
internal data class PersonalHearingConditions(
    val measuredAtMs: Long,
    val volume: Int,
    val maxVolume: Int,
    /** Versioned identity of the verified device EQ/DSP baseline (including relevant modes), not a user-facing name. */
    val baseline: String,
) {
    init {
        require(measuredAtMs > 0 && maxVolume > 0 && volume in 1..maxVolume)
        require(baseline.isNotBlank() && baseline.length <= 512)
    }
}

/** Raw digital thresholds for one physical device; this is neither an EQ setting nor a clinical audiogram. */
internal data class PersonalHearingProfile(
    val address: String,
    val model: String,
    val conditions: PersonalHearingConditions,
    val minDbfs: Int,
    val maxDbfs: Int,
    val left: Map<Int, PersonalHearingPoint>,
    val right: Map<Int, PersonalHearingPoint>,
) {
    init {
        require(address.isNotBlank() && model.isNotBlank())
        require(address.length <= 128 && model.length <= 128)
        require(PersonalThresholdStaircase.isValidWindow(minDbfs, maxDbfs))
        for (ear in listOf(left, right)) {
            require(ear.keys == PersonalHearingTest.FREQUENCIES.toSet())
            val anchor = ear.getValue(1000)
            require(anchor.readings.size == 2 && anchor.threshold.status == ThresholdStatus.VALID)
            require(ear.values.all { point -> point.readings.all { r ->
                r.levelDbfs?.let { it in (minDbfs + 5)..(maxDbfs - 5) && it % 5 == 0 } ?: true
            } })
            val gains = RelativeThresholdCompensation.onFrequencies(ear.mapValues { it.value.threshold }, PersonalHearingTest.FREQUENCIES)
            require(PersonalHearingTest.FREQUENCIES.zip(gains).all { (hz, gain) ->
                gain == 0.0 || ear.getValue(hz).readings.size == 2
            })
        }
    }

    fun thresholds(left: Boolean): Map<Int, ThresholdResult> = (if (left) this.left else right).mapValues { it.value.threshold }
}

/** Like the equalizer's settings, one local JSON value per paired address, never one per model. */
internal class PersonalHearingProfiles(private val prefs: TextStore) {
    fun load(address: String, model: String): PersonalHearingProfile? = try {
        prefs.get(KEY + address)?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }?.let { text ->
            val o = Stored.objectOf(text)
            if (o.integer("version") != VERSION || o.integer("measurement_version") != PersonalHearingTest.VERSION ||
                o.text("address") != address || o.text("model") != model) null
            else PersonalHearingProfile(
                address, model,
                PersonalHearingConditions(o.long("measured_at_ms"), o.integer("volume"), o.integer("max_volume"), o.text("baseline")),
                o.integer("min_dbfs"), o.integer("max_dbfs"),
                readEar(o.array("left")), readEar(o.array("right")),
            )
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: ClassCastException) {
        null
    }

    /** Incomplete or unreliable sessions must leave the previous profile intact. */
    fun save(address: String, model: String, conditions: PersonalHearingConditions, test: PersonalHearingTest): PersonalHearingProfile? {
        if (test.state != PersonalHearingTest.State.COMPLETE) return null
        val profile = try {
            PersonalHearingProfile(address, model, conditions, test.minDbfs, test.maxDbfs, test.measurements(true), test.measurements(false))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val text = buildJsonObject {
            put("version", VERSION)
            put("measurement_version", PersonalHearingTest.VERSION)
            put("address", profile.address)
            put("model", profile.model)
            put("measured_at_ms", conditions.measuredAtMs)
            put("volume", conditions.volume)
            put("max_volume", conditions.maxVolume)
            put("baseline", conditions.baseline)
            put("min_dbfs", profile.minDbfs)
            put("max_dbfs", profile.maxDbfs)
            put("left", writeEar(profile.left))
            put("right", writeEar(profile.right))
        }.toString()
        if (text.length > MAX_TEXT) return null
        prefs.put(KEY + address, text)
        return profile
    }

    /** TextStore has no remove operation; replacing the value removes the stored measurement. */
    fun delete(address: String) = prefs.put(KEY + address, "")

    private fun writeEar(points: Map<Int, PersonalHearingPoint>): JsonArray = JsonArray(points.map { (hz, point) ->
        buildJsonObject {
            put("hz", hz)
            put("readings", JsonArray(point.readings.map { r ->
                buildJsonObject {
                    put("status", r.status.name)
                    r.levelDbfs?.let { put("dbfs", it) }
                }
            }))
        }
    })

    private fun readEar(array: JsonArray): Map<Int, PersonalHearingPoint> {
        require(array.size == PersonalHearingTest.FREQUENCIES.size)
        return array.objects().associate { point ->
            val readings = point.array("readings")
            require(readings.size in 1..2)
            point.integer("hz") to PersonalHearingPoint(readings.objects().map { r ->
                ThresholdResult(ThresholdStatus.valueOf(r.text("status")), if ("dbfs" in r) r.integer("dbfs") else null)
            })
        }
    }

    // Unlike old EQ files, these new measurement records must not turn a fractional or string value into a valid level.
    private fun JsonObject.integer(key: String): Int =
        requireNotNull((this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)

    private fun JsonObject.long(key: String): Long =
        requireNotNull((this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull)

    private fun JsonObject.text(key: String): String =
        requireNotNull((this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content)

    private companion object {
        const val KEY = "personal_hearing_"
        const val VERSION = 1
        const val MAX_TEXT = 16_384
    }
}
