package io.github.omegadestroyer.pairfree

import io.github.omegadestroyer.pairfree.eq.Stored
import io.github.omegadestroyer.pairfree.eq.TextStore
import io.github.omegadestroyer.pairfree.hearing.PersonalHearingConditions
import io.github.omegadestroyer.pairfree.hearing.PersonalHearingProfiles
import io.github.omegadestroyer.pairfree.protocol.hearing.PersonalHearingTest
import io.github.omegadestroyer.pairfree.protocol.hearing.ThresholdStatus
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PersonalHearingStorageTest {
    private class MapStore(val map: MutableMap<String, String> = mutableMapOf()) : TextStore {
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    private val address = "00:11:22:33:44:55"
    private val second = "00:11:22:33:44:66"
    private val model = "test-model"
    private val conditions = PersonalHearingConditions(1_800_000_000_000, 4, 15, "stock:anc-off:v1")

    private fun completed(threshold: Int = -60): PersonalHearingTest {
        val test = PersonalHearingTest(-90, -20, Random(42))
        while (true) {
            val trial = test.current ?: break
            val db = when {
                trial.left && trial.hz == 4000 -> -35
                trial.hz == 125 -> 0
                else -> threshold
            }
            test.answer(trial, trial.levelDbfs?.let { it >= db } ?: false)
        }
        assertEquals(PersonalHearingTest.State.COMPLETE, test.state)
        return test
    }

    @Test
    fun roundTripRetainsRawPassesAndMeasurementConditions() {
        val store = MapStore()
        val test = completed()
        val written = PersonalHearingProfiles(store).save(address, model, conditions, test)
        val read = PersonalHearingProfiles(store).load(address, model)
        assertTrue(written != null)
        assertEquals(written, read)
        assertEquals(conditions, read!!.conditions)
        assertEquals(test.measurements(true), read.left)
        assertEquals(test.measurements(false), read.right)
        assertEquals(2, read.left.getValue(4000).readings.size)
        assertEquals(0, read.left.getValue(4000).uncertaintyDb)
        assertEquals(ThresholdStatus.ABOVE_RANGE, read.left.getValue(125).threshold.status)
        assertTrue(125 in read.right.keys)
        assertEquals(test.thresholds(true), read.thresholds(true))
    }

    @Test
    fun sameModelHasSeparatePhysicalDeviceProfilesAndDeletion() {
        val store = MapStore()
        val profiles = PersonalHearingProfiles(store)
        val a = profiles.save(address, model, conditions, completed(-60))
        val b = profiles.save(second, model, conditions, completed(-65))
        assertTrue(a != null && b != null && a != b)
        assertEquals(a, profiles.load(address, model))
        assertEquals(b, profiles.load(second, model))
        assertNull(profiles.load(address, "different-model"))
        profiles.delete(address)
        assertNull(PersonalHearingProfiles(store).load(address, model))
        assertEquals(b, profiles.load(second, model))
    }

    @Test
    fun incompleteFailedOrCancelledTestDoesNotOverwriteProfile() {
        val store = MapStore()
        val profiles = PersonalHearingProfiles(store)
        val saved = profiles.save(address, model, conditions, completed())
        assertTrue(saved != null)
        val aborted = PersonalHearingTest(-90, -20, Random(42))
        assertNull(profiles.save(address, model, conditions, aborted))
        aborted.cancel()
        assertNull(profiles.save(address, model, conditions, aborted))
        val failed = PersonalHearingTest(-90, -20, Random(42))
        while (failed.current != null) failed.answer(failed.current!!, false)
        assertEquals(PersonalHearingTest.State.PREFLIGHT_FAILED, failed.state)
        assertNull(profiles.save(address, model, conditions, failed))
        assertEquals(saved, profiles.load(address, model))
    }

    @Test
    fun rejectsMalformedIncompatibleAndMisaddressedRecords() {
        val store = MapStore()
        val profiles = PersonalHearingProfiles(store)
        profiles.save(address, model, conditions, completed())
        val key = store.map.keys.single()
        val good = Stored.objectOf(store.map.getValue(key))
        val bad = listOf(
            "not json", "[]", "{}", "x".repeat(16_385),
            JsonObject(good + ("version" to JsonPrimitive(2))).toString(),
            JsonObject(good + ("measurement_version" to JsonPrimitive(2))).toString(),
            JsonObject(good + ("address" to JsonPrimitive(second))).toString(),
            JsonObject(good + ("volume" to JsonPrimitive(1000))).toString(),
            JsonObject(good + ("min_dbfs" to JsonPrimitive(-200))).toString(),
        )
        for (text in bad) {
            store.map[key] = text
            assertNull(profiles.load(address, model))
        }
    }

    @Test
    fun rejectsMissingFrequencyFractionalLevelAndUnconfirmedBoost() {
        val store = MapStore()
        val profiles = PersonalHearingProfiles(store)
        profiles.save(address, model, conditions, completed())
        val key = store.map.keys.single()
        val good = Stored.objectOf(store.map.getValue(key))
        val left = (good["left"] as JsonArray).map { it as JsonObject }
        val boost = left.single { it["hz"] == JsonPrimitive(4000) }
        val readings = boost["readings"] as JsonArray
        val first = readings.first() as JsonObject
        val fractional = JsonObject(boost + ("readings" to JsonArray(listOf(JsonObject(first + ("dbfs" to JsonPrimitive(-35.5))), readings[1]))))
        val singlePass = JsonObject(boost + ("readings" to JsonArray(listOf(first))))
        val atLimit = JsonObject(boost + ("readings" to JsonArray(listOf(JsonObject(first + ("dbfs" to JsonPrimitive(-20))), readings[1]))))
        for (badLeft in listOf(
            left.filterNot { it["hz"] == JsonPrimitive(125) },
            left.map { if (it == boost) fractional else it },
            left.map { if (it == boost) singlePass else it },
            left.map { if (it == boost) atLimit else it },
        )) {
            store.map[key] = JsonObject(good + ("left" to JsonArray(badLeft))).toString()
            assertNull(profiles.load(address, model))
        }
    }
}
