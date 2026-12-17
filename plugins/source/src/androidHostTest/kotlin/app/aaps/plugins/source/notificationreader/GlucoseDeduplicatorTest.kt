package app.aaps.plugins.source.notificationreader

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class GlucoseDeduplicatorTest {

    private val min1 = 60_000L
    private val min3 = 3 * 60_000L
    private val min5 = 5 * 60_000L
    private val min15 = 15 * 60_000L
    private val bg = 100

    private class MemStore : GlucoseDeduplicator.StateStore {

        var data: String? = null
        override fun load(): String? = data
        override fun save(json: String) {
            data = json
        }
    }

    /** The times stored while the app reposts [value] every 30 seconds, from [from] to [to] included. */
    private fun GlucoseDeduplicator.reposts(from: Long, to: Long, value: Int): List<Long> =
        (from..to step 30_000L).mapNotNull { process("p", it, value) }

    /** A deduplicator recreated after one stored the reading at 0 and the unchanged reading of 5 minutes. */
    private fun restartedAfterUnchangedReading(): GlucoseDeduplicator {
        val store = MemStore()
        val cfg = configWith("p" to 5)
        GlucoseDeduplicator(cfg, store).apply {
            process("p", 0L, bg)
            reposts(30_000L, min5 + min1, bg)
        }
        return GlucoseDeduplicator(cfg, store)
    }

    /** A deduplicator that loads the state 4.0.1 saved for a reading stored at 0. */
    private fun savedBy401(intervalMs: Long = min5) =
        GlucoseDeduplicator(configWith("p" to 5), MemStore().apply { data = """[{"p":"p","t":0,"i":$intervalMs,"pi":0,"c":0}]""" })

    private fun configWith(vararg packages: Pair<String, Int?>): PackageConfig {
        val entries = packages.joinToString(",") { (pkg, interval) ->
            val intervalField = interval?.let { ", \"intervalMinutes\": $it" } ?: ""
            """{ "package": "$pkg", "sensor": "Unknown"$intervalField }"""
        }
        return PackageConfig.fromJson("""{ "version": 2, "packages": [$entries] }""")
    }

    // ----- basic -----

    @Test
    fun `first reading is always accepted`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        assertThat(d.process("p", 0L, bg)).isNotNull()
    }

    @Test
    fun `seed from package metadata`() {
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.currentIntervalMs("p")).isEqualTo(min1)
    }

    @Test
    fun `seed default when package has no metadata`() {
        val d = GlucoseDeduplicator(configWith("p" to null), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `unknown package uses default seed`() {
        val d = GlucoseDeduplicator(configWith(), MemStore())
        assertThat(d.process("unknown", 0L, bg)).isNotNull()
        assertThat(d.currentIntervalMs("unknown")).isEqualTo(min5)
    }

    // ----- duplicate window -----

    @Test
    fun `reading within window is rejected`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        // threshold = 5min - 1min margin = 4min
        assertThat(d.process("p", 30_000L, bg)).isNull()
        assertThat(d.process("p", 3 * min1, bg)).isNull()
    }

    @Test
    fun `new value at or after window is accepted`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        // gap exactly 4min → accepted (gap < threshold is false)
        assertThat(d.process("p", 4 * min1, bg + 1)).isNotNull()
    }

    @Test
    fun `unchanged value is accepted once the next reading is due (stable BG)`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.process("p", min5 + min1, bg)).isNotNull()
    }

    // ----- the value tells a new reading from a repost -----

    @Test
    fun `an unchanged value is not stored again before the next reading is due`() {
        // Dexcom G7 2.15.0 reposts its notification with the current value every 30 seconds,
        // also four minutes after a reading, while the next reading is still a minute away.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.reposts(30_000L, 4 * min1 + 30_000L, bg)).isEmpty()
    }

    @Test
    fun `a new value is stored as soon as it appears`() {
        // The unchanged reading due at 5 minutes is only stored with the repost at 6:30, so the new value
        // of the reading at 10 minutes comes 3.5 minutes later.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.process("p", min5 + min1 + 30_000L, bg)
        assertThat(d.process("p", 2 * min5, bg + 3)).isNotNull()
    }

    @Test
    fun `a value change within a fifth of the interval is notification noise`() {
        // At a reading Dexcom can post the new and the old value within seconds of each other.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.process("p", min5, bg + 3)
        assertThat(d.process("p", min5 + 2_000L, bg)).isNull()
    }

    @Test
    fun `a new value shown just after its reading was due is not hidden by the old one`() {
        // The app shows the new reading some seconds after the 5-minute mark; until then it reposts the old value.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.reposts(30_000L, min5, bg)).isEmpty()
        assertThat(d.process("p", min5 + 20_000L, bg + 3)).isEqualTo(min5 + 20_000L)
    }

    @Test
    fun `an unchanged value is stored at the time its reading was due`() {
        // The unchanged reading of 5 minutes is taken with the repost at 6:00, not before: until then
        // the app may still show the new value of that reading.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.reposts(30_000L, min5 + 30_000L, bg)).isEmpty()
        assertThat(d.process("p", min5 + min1, bg)).isEqualTo(min5)
    }

    @Test
    fun `dexcom G7 stream stores each reading once, at its time`() {
        // Dexcom G7 2.15.0 reposts the value it shows every 30 seconds. Its readings come every 5 minutes
        // at 2:43 into the cycle; three stretches keep the same value over several readings.
        val values = listOf(100, 100, 100, 104, 104, 110, 110, 110, 110, 108, 108, 100)
        val readings = values.indices.map { 163_000L + it * min5 }
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        val stored = mutableListOf<Long>()
        var t = readings.first()
        while (t < readings.last() + min5) {
            val shown = values[readings.indexOfLast { it <= t }]
            d.process("p", t, shown)?.let { stored += it }
            t += 30_000L
        }
        assertThat(stored).hasSize(readings.size)
        stored.zip(readings).forEach { (time, reading) ->
            assertThat(time - reading).isIn(0L..30_000L)
        }
    }

    @Test
    fun `an app that posts once per reading has its unchanged readings stored on time`() {
        // No reposts: each notification comes 5 seconds after its reading.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        val posts = listOf(5_000L to bg, min5 + 5_000L to bg, 2 * min5 + 5_000L to bg, 3 * min5 + 5_000L to bg, 4 * min5 + 5_000L to bg + 4)
        val stored = posts.map { (time, value) -> d.process("p", time, value) }
        assertThat(stored).containsExactly(5_000L, min5 + 5_000L, 2 * min5 + 5_000L, 3 * min5 + 5_000L, 4 * min5 + 5_000L).inOrder()
    }

    @Test
    fun `an app that posts once per reading has a late new value stored when it shows up`() {
        // No reposts: the third notification comes 20 s after its reading.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 5_000L, bg)
        d.process("p", min5 + 5_000L, bg + 1)
        assertThat(d.process("p", 2 * min5 + 25_000L, bg + 2)).isEqualTo(2 * min5 + 25_000L)
    }

    @Test
    fun `a change that shows up late replaces the reading stored at its due time`() {
        // The app showed the value of the 5-minute reading only at 6:01, after the old value was stored for 5:00.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.reposts(30_000L, min5 + min1, bg)).containsExactly(min5)
        assertThat(d.process("p", min5 + min1 + 1_000L, bg + 3)).isEqualTo(min5)
        assertThat(d.process("p", min5 + min1 + 2_000L, bg)).isNull()
        assertThat(d.reposts(min5 + min1 + 30_000L, 2 * min5 + 30_000L, bg + 3)).isEmpty()
    }

    @Test
    fun `a change 30 s after the unchanged reading was stored is not dropped`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.reposts(30_000L, min5 + min1, bg)
        assertThat(d.process("p", min5 + min1 + 30_000L, bg + 3)).isEqualTo(min5)
        // The old value back 40 s later is noise, as after any stored reading.
        assertThat(d.process("p", min5 + min1 + 70_000L, bg)).isNull()
    }

    @Test
    fun `a replaced reading survives recreate`() {
        val store = MemStore()
        val cfg = configWith("p" to 5)
        GlucoseDeduplicator(cfg, store).apply {
            process("p", 0L, bg)
            reposts(30_000L, min5 + min1, bg)
            process("p", min5 + min1 + 1_000L, bg + 3)
        }
        val d = GlucoseDeduplicator(cfg, store)
        assertThat(d.reposts(min5 + min1 + 30_000L, 2 * min5 + 30_000L, bg + 3)).isEmpty()
    }

    @Test
    fun `an unchanged value soon after a stored one is not stored again`() {
        // No post from 0:30 to 10:59.999: the reading of 5 minutes is the latest due. The reading of
        // 10 minutes becomes due 1 ms later, within a fifth of the interval after the post that stored it.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.process("p", 30_000L, bg)
        assertThat(d.process("p", 11 * min1 - 1L, bg)).isEqualTo(min5)
        assertThat(d.process("p", 11 * min1 + 500L, bg)).isNull()
    }

    @Test
    fun `a change soon after a new reading is not stored`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.reposts(30_000L, min5 - 30_000L, bg)
        assertThat(d.process("p", min5, bg + 3)).isEqualTo(min5)
        assertThat(d.process("p", min5 + 1_000L, bg + 6)).isNull()
    }

    @Test
    fun `a pause in the reposts does not make the old value a new reading`() {
        // No notification from 0:30 to 4:30 (Android rebound the listener); the reading of 5 minutes is new.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.process("p", 30_000L, bg)
        assertThat(d.process("p", 4 * min1 + 30_000L, bg)).isNull()
        assertThat(d.process("p", min5, bg + 3)).isEqualTo(min5)
    }

    @Test
    fun `after a gap an unchanged value is stored once, at the latest reading due`() {
        // No notification with a value for 20 minutes (signal loss), then the app shows the same value again.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.reposts(30_000L, 2 * min1, bg)
        assertThat(d.process("p", 22 * min1, bg)).isEqualTo(20 * min1)
        assertThat(d.process("p", 22 * min1 + 30_000L, bg)).isNull()
        assertThat(d.process("p", 23 * min1, bg)).isNull()
    }

    @Test
    fun `after a pause of 30 minutes an unchanged value is stored once, when it shows up`() {
        // It can be a new sensor after its warm-up, with its own phase.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.reposts(30_000L, 2 * min1, bg)
        assertThat(d.process("p", 32 * min1, bg)).isEqualTo(32 * min1)
        assertThat(d.process("p", 32 * min1 + 30_000L, bg)).isNull()
        assertThat(d.process("p", 33 * min1, bg)).isNull()
    }

    // ----- after a pause in the posts -----

    /** The readings of 0 and 5:00 are stored, then the app shows no value from 5:30 on (signal loss). */
    private fun signalLostAfterTheReadingOf5Minutes(): GlucoseDeduplicator {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.reposts(30_000L, 4 * min1 + 30_000L, bg)
        d.process("p", min5, bg + 3)
        d.process("p", min5 + 30_000L, bg + 3)
        return d
    }

    @Test
    fun `after a pause the first new value is stored at the time of its reading`() {
        // At 14:01 the app gets the signal back and first shows the reading of 10:00, which it got late.
        val d = signalLostAfterTheReadingOf5Minutes()
        assertThat(d.process("p", 14 * min1 + 1_000L, bg + 6)).isEqualTo(2 * min5)
    }

    @Test
    fun `the reading after the one shown late is not taken for noise`() {
        // The reading of 15:00 shows up at 14:59 by the phone's clock, 58 s after the one of 10:00 was stored.
        val d = signalLostAfterTheReadingOf5Minutes()
        d.process("p", 14 * min1 + 1_000L, bg + 6)
        assertThat(d.process("p", 3 * min5 - 1_000L, bg + 9)).isEqualTo(3 * min5 - 1_000L)
    }

    @Test
    fun `after a pause a reading shown just before its time is stored when it shows up`() {
        // The app gets the signal back with the reading of 15:00, at 14:59 by the phone's clock.
        val d = signalLostAfterTheReadingOf5Minutes()
        assertThat(d.process("p", 3 * min5 - 1_000L, bg + 6)).isEqualTo(3 * min5 - 1_000L)
    }

    @Test
    fun `after a pause a new value before the next reading time is stored when it shows up`() {
        // Not at the time of the last reading: that would replace it in the database.
        val d = signalLostAfterTheReadingOf5Minutes()
        assertThat(d.process("p", 7 * min1, bg + 6)).isEqualTo(7 * min1)
    }

    @Test
    fun `after a pause of 20 minutes the first new value is stored at the time of its reading`() {
        val d = signalLostAfterTheReadingOf5Minutes()
        assertThat(d.process("p", 25 * min1 + 41_000L, bg + 6)).isEqualTo(5 * min5)
    }

    @Test
    fun `after a pause of 30 minutes the first new value is stored when it shows up`() {
        // It can be a new sensor after its warm-up, with its own phase: the old phase does not tell its time.
        val d = signalLostAfterTheReadingOf5Minutes()
        assertThat(d.process("p", 35 * min1 + 30_000L, bg + 6)).isEqualTo(35 * min1 + 30_000L)
    }

    @Test
    fun `after a pause of two minutes the first new value is stored at the time of its reading`() {
        // No value from 8:30; at 10:41 the app shows the reading of 10:00.
        val d = signalLostAfterTheReadingOf5Minutes()
        d.reposts(min5 + min1, 8 * min1 + 30_000L, bg + 3)
        assertThat(d.process("p", 10 * min1 + 41_000L, bg + 6)).isEqualTo(2 * min5)
    }

    // ----- Dexcom transition glitch regression (the field bug) -----

    @Test
    fun `short-gap reading is rejected - Dexcom transition glitch does not drop interval`() {
        // Dexcom posts the old value and the new 5-min reading within seconds at the boundary.
        // The second notification must be rejected as a duplicate and the interval must not decay.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.process("p", 1_000L, bg)).isNull()   // same-second repost
        assertThat(d.process("p", min1, bg)).isNull()     // 1min repost
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `seed is a hard floor - interval never drops below configured cadence`() {
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        // Hammer with many short-gap readings across many cycles.
        repeat(100) { i ->
            d.process("p", i * 1_000L, bg)
        }
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `dexcom-like stream accepts exactly one reading per five-minute cycle`() {
        // Simulate the screenshot pattern: 5 notification reposts spaced ~1 minute apart within
        // each true 5-minute cycle (last repost ~3.5 min after cycle start, well inside the
        // 4-minute threshold). Expect exactly one accept per cycle.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        val repostOffsets = listOf(0L, 30_000L, 90_000L, 150_000L, 210_000L)
        val acceptTimes = mutableListOf<Long>()
        repeat(6) { cycle ->
            val cycleStart = cycle * min5
            for (offset in repostOffsets) {
                val t = cycleStart + offset
                // each cycle brings a new reading
                if (d.process("p", t, bg + cycle) != null) acceptTimes += t
            }
        }
        assertThat(acceptTimes).hasSize(6)
        acceptTimes.forEachIndexed { i, time ->
            assertThat(time).isEqualTo(i * min5)
        }
    }

    // ----- snap up requires N consecutive -----

    @Test
    fun `snap up requires three consecutive long gaps`() {
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        d.process("p", 0L, bg)
        // Gaps of 5min each → all accepted (gap >> threshold). Snap up after 3.
        d.process("p", min5, bg); assertThat(d.currentIntervalMs("p")).isEqualTo(min1)
        d.process("p", 2 * min5, bg); assertThat(d.currentIntervalMs("p")).isEqualTo(min1)
        d.process("p", 3 * min5, bg); assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `snap up to 15min after three consecutive 15min gaps`() {
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        d.process("p", 0L, bg)
        d.process("p", min15, bg)
        d.process("p", 2 * min15, bg)
        d.process("p", 3 * min15, bg)
        assertThat(d.currentIntervalMs("p")).isEqualTo(min15)
    }

    @Test
    fun `single missed reading does not change interval`() {
        // 5min sensor with one 10min gap (missed reading). 10min snaps to 5min interval → no change.
        val d = GlucoseDeduplicator(configWith("p" to 5), MemStore())
        d.process("p", 0L, bg)
        d.process("p", 10 * min1, bg)
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `snap up counter reset by matching-interval gap`() {
        // Counting up from 1min toward 5min; an interrupting gap that snaps to the current
        // interval resets the counter.
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        d.process("p", 0L, bg)
        d.process("p", min5, bg)              // count=1 toward 5
        d.process("p", 2 * min5, bg)          // count=2 toward 5
        d.process("p", 2 * min5 + min1, bg)   // gap=1min snaps to 1 (same as current) → reset
        d.process("p", 2 * min5 + 2 * min1, bg) // gap=1min → still reset
        // Now restart count toward 5.
        d.process("p", 2 * min5 + 2 * min1 + min5, bg)   // count=1
        d.process("p", 2 * min5 + 2 * min1 + 2 * min5, bg) // count=2
        assertThat(d.currentIntervalMs("p")).isEqualTo(min1)
        d.process("p", 2 * min5 + 2 * min1 + 3 * min5, bg) // count=3 → snap
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `snap up counter reset by different long interval`() {
        // Counting toward 5min, then a 15min gap → counter restarts for 15.
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        var t = 0L
        d.process("p", t, bg)
        t += min5; d.process("p", t, bg)   // count=1 for 5
        t += min5; d.process("p", t, bg)   // count=2 for 5
        t += min15; d.process("p", t, bg)  // count restarts → count=1 for 15
        assertThat(d.currentIntervalMs("p")).isEqualTo(min1)
        t += min15; d.process("p", t, bg)  // count=2 for 15
        t += min15; d.process("p", t, bg)  // count=3 for 15 → snap
        assertThat(d.currentIntervalMs("p")).isEqualTo(min15)
    }

    // ----- multi-package independence -----

    @Test
    fun `two packages have independent state`() {
        val d = GlucoseDeduplicator(configWith("a" to 5, "b" to 1), MemStore())
        d.process("a", 0L, bg)
        d.process("b", 0L, bg)
        // A new value 30 s later: within a fifth of a's 5 min (notification noise), not of b's 1 min.
        assertThat(d.process("a", 30_000L, bg + 1)).isNull()
        assertThat(d.process("b", 30_000L, bg + 1)).isNotNull()
    }

    // ----- persistence -----

    @Test
    fun `state survives recreate via store`() {
        val store = MemStore()
        val cfg = configWith("p" to 5)
        val d1 = GlucoseDeduplicator(cfg, store)
        d1.process("p", 0L, bg)
        d1.process("p", min5, bg + 1)
        val intervalBefore = d1.currentIntervalMs("p")

        val d2 = GlucoseDeduplicator(cfg, store)
        assertThat(d2.currentIntervalMs("p")).isEqualTo(intervalBefore)
        // Repost 30s after the last accepted (which was at min5) → rejected as duplicate.
        assertThat(d2.process("p", min5 + 30_000L, bg + 1)).isNull()
    }

    @Test
    fun `the time of the last reading survives recreate`() {
        val d = restartedAfterUnchangedReading()
        assertThat(d.reposts(min5 + min1 + 30_000L, 2 * min5 + min1, bg)).containsExactly(2 * min5)
    }

    @Test
    fun `after a restart an unchanged value keeps the phase of the last reading`() {
        // AAPS was not running for 26 minutes; the app kept reposting and its readings kept their phase.
        val d = restartedAfterUnchangedReading()
        assertThat(d.process("p", 32 * min1 + 10_000L, bg)).isEqualTo(30 * min1)
    }

    @Test
    fun `after a restart an app that posts once per reading has its unchanged reading stored`() {
        val store = MemStore()
        val cfg = configWith("p" to 5)
        val d1 = GlucoseDeduplicator(cfg, store)
        d1.process("p", 5_000L, bg)
        d1.process("p", min5 + 5_000L, bg)

        val d2 = GlucoseDeduplicator(cfg, store)
        assertThat(d2.process("p", 2 * min5 + 5_000L, bg)).isEqualTo(2 * min5 + 5_000L)
    }

    @Test
    fun `state saved by 4_0_1 still loads and its last reading is not stored again`() {
        // 4.0.1 saved neither the value nor the reading time. The app keeps reposting the value stored at 0.
        val d = savedBy401(min15)
        assertThat(d.currentIntervalMs("p")).isEqualTo(min15)
        assertThat(d.reposts(2 * min1, min15 + 3 * min1, bg)).containsExactly(min15)
    }

    @Test
    fun `a state saved by 4_0_1 asks for the value of its last reading`() {
        val d = savedBy401()
        assertThat(d.readingsWithoutValue()).containsExactly("p", 0L)
        d.seedLastValue("p", bg)
        assertThat(d.readingsWithoutValue()).isEmpty()
    }

    @Test
    fun `with the value of its last reading a state saved by 4_0_1 stores a new value at once`() {
        // 4.0.1 stored the value of 0 and dropped the new one of 2:00; AAPS was updated before 3:00.
        val d = savedBy401()
        d.seedLastValue("p", bg)
        assertThat(d.process("p", 3 * min1, bg + 3)).isEqualTo(3 * min1)
    }

    @Test
    fun `with the value of its last reading a state saved by 4_0_1 stores a new value after a silence at once`() {
        val d = savedBy401()
        d.seedLastValue("p", bg)
        assertThat(d.process("p", 32 * min1, bg + 3)).isEqualTo(32 * min1)
    }

    @Test
    fun `with the value of its last reading a state saved by 4_0_1 keeps the phase of that reading`() {
        // The apps 4.0.1 read repost, so the first unchanged value after the update is the reading due at 5:00.
        val d = savedBy401()
        d.seedLastValue("p", bg)
        assertThat(d.process("p", min5 + min1, bg)).isEqualTo(min5)
    }

    @Test
    fun `the value of the last reading does not replace the one taken from a post`() {
        val d = savedBy401()
        d.process("p", 30_000L, bg + 3)
        d.seedLastValue("p", bg)
        assertThat(d.process("p", min1, bg + 3)).isNull()
    }

    // ----- adaptation to wrong seed -----

    @Test
    fun `wrong-low seed converges upward after three consistent long gaps`() {
        // Seeded 1min, real 5min.
        val d = GlucoseDeduplicator(configWith("p" to 1), MemStore())
        var t = 0L
        d.process("p", t, bg)
        repeat(3) {
            t += min5
            d.process("p", t, bg)
        }
        assertThat(d.currentIntervalMs("p")).isEqualTo(min5)
    }

    @Test
    fun `notification spam with wrong-high seed is still rejected`() {
        // Even with seed=15 wrong for a 5min sensor, reposts within window must still be deduped.
        // Wrong-high seed is a conservative over-estimate; snap-up does not apply and the seed
        // stays. (Packages with wrong-high seeds must be corrected in the JSON.)
        val d = GlucoseDeduplicator(configWith("p" to 15), MemStore())
        d.process("p", 0L, bg)
        assertThat(d.process("p", 30_000L, bg)).isNull()
        assertThat(d.process("p", min1, bg)).isNull()
        assertThat(d.process("p", min3, bg)).isNull()
    }

    @Test
    fun `snap function boundaries`() {
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(0L)).isEqualTo(min1)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(2 * min1)).isEqualTo(min1)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(2 * min1 + 1)).isEqualTo(min3)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(4 * min1)).isEqualTo(min3)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(4 * min1 + 1)).isEqualTo(min5)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(10 * min1)).isEqualTo(min5)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(10 * min1 + 1)).isEqualTo(min15)
        assertThat(GlucoseDeduplicator.snapGapToKnownIntervalMs(60 * min1)).isEqualTo(min15)
    }
}
