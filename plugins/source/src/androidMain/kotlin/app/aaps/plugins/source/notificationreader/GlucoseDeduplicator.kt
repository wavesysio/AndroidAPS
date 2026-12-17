package app.aaps.plugins.source.notificationreader

import app.aaps.plugins.source.notificationreader.GlucoseDeduplicator.Companion.SENSOR_WARM_UP_MS
import app.aaps.plugins.source.notificationreader.GlucoseDeduplicator.Companion.SNAP_UP_CONSECUTIVE
import app.aaps.plugins.source.notificationreader.GlucoseDeduplicator.Companion.snapGapToKnownIntervalMs
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/**
 * Per-package deduplication for glucose readings extracted from CGM notifications.
 *
 * The same CGM notification is often re-posted multiple times during a single sensor cycle,
 * producing duplicate readings. Dexcom G7 2.15.0 reposts the value it shows every 30 seconds,
 * through the whole cycle, and its notification carries no reading time. So the value tells a
 * new reading from a repost:
 *  - A changed value is a new reading, stored at once, at the time it shows up. A change within
 *    a fifth of the interval after the last stored reading is notification noise (e.g. Dexcom
 *    posting the old value and the new 5-min reading within seconds during a transition), not
 *    evidence of a shorter sensor cadence, unless the next reading is due by the phase of the
 *    last stored reading.
 *  - An app that posts twice within an interval less a fifth reposts the value it shows. This is
 *    saved, and a pause in the posts does not change it. An app that never did posts once per
 *    reading: whatever it posts is a new reading, stored at once.
 *  - An unchanged value from an app that reposts is a new reading only once the next reading is
 *    due, plus a fifth of the interval for the app to show a new value. It is stored at the time
 *    it was due: the latest reading due, counted in whole intervals from the last stored reading,
 *    so stable stretches keep the phase of the sensor and a gap is not filled.
 *  - A changed value within a fifth of the interval after such an unchanged reading is that
 *    reading, shown late: it is stored at the same time, so it replaces the stored one.
 *  - After more than a fifth of the interval without a post with a value (e.g. a signal loss),
 *    an app that reposts first shows the latest reading it has, which can be older than the
 *    post. A changed value then is stored at the latest reading time by the phase of the last
 *    stored reading.
 *  - A pause of [SENSOR_WARM_UP_MS] or more can be a sensor change, and a new sensor has its own
 *    phase. After it the first value, changed or not, is stored at the time it shows up.
 *  - A state saved by 4.0.1 has no value: the caller gives it the value of the last stored
 *    reading, see `readingsWithoutValue`. Until then the first value posted is taken as that value.
 *
 * Adaptation:
 *  - **Snap up** (longer interval) — requires [SNAP_UP_CONSECUTIVE] consecutive gaps that snap to the
 *    same larger known interval, with no shorter gaps interrupting. This covers seed-too-low
 *    cases (e.g. default 5 min for an actual 15-min sensor).
 *  - **No snap down.** The configured seed (or default) is a hard floor. All production packages
 *    are seeded with their true cadence in `notification_reader_packages.json`; unknown packages
 *    default to 5 min, which is the shortest real CGM cadence we expect. Allowing the interval to
 *    decay below the seed was the source of the Dexcom field bug where a single transition glitch
 *    permanently dropped dedup to 1-min mode.
 *
 * Known intervals: 1, 3, 5, 15 minutes (mapped via [snapGapToKnownIntervalMs]).
 */
class GlucoseDeduplicator(
    private val packageConfig: PackageConfig,
    private val store: StateStore,
    private val defaultIntervalMs: Long = DEFAULT_INTERVAL_MS
) {

    interface StateStore {

        fun load(): String?
        fun save(json: String)
    }

    private data class State(
        var lastAcceptedPostTimestamp: Long,
        var intervalMs: Long,
        var pendingLongerIntervalMs: Long,
        var consecutiveLongGapCount: Int,
        var lastValueMgdl: Int? = null,
        var lastReadingTimestamp: Long = lastAcceptedPostTimestamp,
        // Once the app posted twice within an interval less a fifth, it reposts the value it shows.
        var reposts: Boolean = false,
        // In memory only: the last reading was an unchanged value, stored at the time it was due.
        var lastReadingWasDue: Boolean = false,
        // In memory only: the app posts every 30 s, a write each time is not worth it. Unknown after a restart.
        var lastPostTimestamp: Long? = null
    )

    private val states: MutableMap<String, State> = loadStates()

    /**
     * The time to store a new reading at, or null for a detected duplicate (and persists state).
     * Caller must only invoke this after parsing a valid glucose value.
     */
    @Synchronized
    fun process(packageName: String, now: Long, valueMgdl: Int): Long? {
        val state = states[packageName]
        if (state == null) {
            val seed = packageConfig.intervalForPackage(packageName, defaultIntervalMs)
            states[packageName] = State(now, seed, 0L, 0, valueMgdl, lastPostTimestamp = now)
            persist()
            return now
        }

        val margin = state.intervalMs / 5
        // A pause in the posts does not change this: Android can stop calling the listener for some minutes.
        // Saved with the next reading.
        val previousPost = state.lastPostTimestamp
        state.lastPostTimestamp = now
        if (previousPost != null && now - previousPost < state.intervalMs - margin) state.reposts = true
        // More than a fifth of the interval without a post with a value, e.g. a signal loss: the app shows no value.
        val afterPause = previousPost != null && now - previousPost > margin
        // After a pause this long the app can have a new sensor, with its own phase.
        val phaseKept = previousPost == null || now - previousPost < SENSOR_WARM_UP_MS
        // A state saved by 4.0.1 that did not get the value of its last reading: take the first value posted.
        if (state.lastValueMgdl == null) {
            state.lastValueMgdl = valueMgdl
            return null
        }
        val repeatsLastReading = state.reposts && valueMgdl == state.lastValueMgdl
        // The same value reposted is a new reading only once the next one is due.
        if (repeatsLastReading && now < state.lastReadingTimestamp + state.intervalMs + margin) return null

        val changed = valueMgdl != state.lastValueMgdl
        val gap = now - state.lastAcceptedPostTimestamp
        if (gap < margin) {
            // The app showed the new value of the reading late, after its old value was stored for it: store the
            // new value at the same time, so it replaces the old one in the database.
            if (state.lastReadingWasDue && changed) {
                state.lastReadingWasDue = false
                state.lastAcceptedPostTimestamp = now
                state.lastValueMgdl = valueMgdl
                persist()
                return state.lastReadingTimestamp
            }
            // A new and the old value posted within seconds of each other at a reading. Unless the next reading is
            // due by the phase of the last one: after a pause it can come soon after the reading shown late.
            if (!changed || now < state.lastReadingTimestamp + state.intervalMs - PHASE_TOLERANCE_MS) return null
        }
        // A new value is read when it shows up, an unchanged one when its reading was due: the latest
        // reading due, so a gap without notifications is not filled with the same value.
        val readingTimestamp = when {
            // After a pause this long the phase of the last stored reading does not tell the time of this one.
            !phaseKept                  -> now
            repeatsLastReading          -> {
                val readingsDue = max(1L, (now - margin - state.lastReadingTimestamp) / state.intervalMs)
                state.lastReadingTimestamp + readingsDue * state.intervalMs
            }
            // After a pause an app that reposts first shows the latest reading it has, which can be older than the
            // post: it is read at the latest reading time by the phase of the last stored reading, but not after
            // the post, as a reading can show up just before its time.
            state.reposts && afterPause -> {
                val readings = (now + PHASE_TOLERANCE_MS - state.lastReadingTimestamp) / state.intervalMs
                if (readings >= 1) minOf(state.lastReadingTimestamp + readings * state.intervalMs, now) else now
            }
            else                        -> now
        }

        val snapped = snapGapToKnownIntervalMs(gap)
        when {
            snapped > state.intervalMs -> {
                if (snapped == state.pendingLongerIntervalMs) {
                    state.consecutiveLongGapCount++
                    if (state.consecutiveLongGapCount >= SNAP_UP_CONSECUTIVE) {
                        state.intervalMs = snapped
                        state.pendingLongerIntervalMs = 0L
                        state.consecutiveLongGapCount = 0
                    }
                } else {
                    state.pendingLongerIntervalMs = snapped
                    state.consecutiveLongGapCount = 1
                }
            }

            else                       -> {
                state.pendingLongerIntervalMs = 0L
                state.consecutiveLongGapCount = 0
            }
        }

        state.lastAcceptedPostTimestamp = now
        state.lastValueMgdl = valueMgdl
        state.lastReadingTimestamp = readingTimestamp
        state.lastReadingWasDue = repeatsLastReading
        persist()
        return readingTimestamp
    }

    /**
     * The packages whose state 4.0.1 saved without the value of the last reading, each with the time of that
     * reading. 4.0.1 stored the reading at the time it saved, so the value is in the database at that time.
     */
    @Synchronized
    fun readingsWithoutValue(): Map<String, Long> =
        states.filterValues { it.lastValueMgdl == null }.mapValues { it.value.lastReadingTimestamp }

    /**
     * Gives a state from `readingsWithoutValue` the value of its last reading, unless a post gave it one.
     * Saved with the next reading; until then the caller gives it again after a restart.
     */
    @Synchronized
    fun seedLastValue(packageName: String, valueMgdl: Int) {
        val state = states.getValue(packageName)
        if (state.lastValueMgdl == null) state.lastValueMgdl = valueMgdl
    }

    /** Currently-effective interval for a package (for diagnostics/tests). */
    fun currentIntervalMs(packageName: String): Long =
        states[packageName]?.intervalMs
            ?: packageConfig.intervalForPackage(packageName, defaultIntervalMs)

    private fun persist() {
        val root = JSONArray()
        for ((pkg, s) in states) {
            root.put(
                JSONObject()
                    .put("p", pkg)
                    .put("t", s.lastAcceptedPostTimestamp)
                    .put("i", s.intervalMs)
                    .put("pi", s.pendingLongerIntervalMs)
                    .put("c", s.consecutiveLongGapCount)
                    .put("r", s.lastReadingTimestamp)
                    .put("m", s.reposts)
                    .apply { s.lastValueMgdl?.let { put("v", it) } }
            )
        }
        store.save(root.toString())
    }

    private fun loadStates(): MutableMap<String, State> {
        val raw = store.load() ?: return mutableMapOf()
        if (raw.isBlank()) return mutableMapOf()
        return try {
            val arr = JSONArray(raw)
            val map = mutableMapOf<String, State>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val lastAccepted = o.getLong("t")
                map[o.getString("p")] = State(
                    lastAcceptedPostTimestamp = lastAccepted,
                    intervalMs = o.getLong("i"),
                    pendingLongerIntervalMs = o.optLong("pi", 0L),
                    consecutiveLongGapCount = o.optInt("c", 0),
                    lastValueMgdl = if (o.has("v")) o.getInt("v") else null,
                    lastReadingTimestamp = o.optLong("r", lastAccepted),
                    // 4.0.1 did not save it; the apps it read repost.
                    reposts = o.optBoolean("m", true)
                )
            }
            map
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    companion object {

        const val DEFAULT_INTERVAL_MS = 5 * 60_000L
        const val SNAP_UP_CONSECUTIVE = 3

        /** An app shows a reading this close to its time by the phase; Dexcom G7 within a second or two. */
        const val PHASE_TOLERANCE_MS = 5_000L

        /** A pause this long can be a sensor change: Dexcom G7 warms up for 30 minutes, other sensors for longer. */
        const val SENSOR_WARM_UP_MS = 30 * 60_000L

        /**
         * Snap a measured gap to the nearest known sensor interval using fixed thresholds.
         * Used for snap-up detection only (seed is a hard floor, so shorter bands are only
         * reached when a package is seeded with a low interval).
         */
        fun snapGapToKnownIntervalMs(gapMs: Long): Long = when {
            gapMs <= 2 * 60_000L  -> 1 * 60_000L
            gapMs <= 4 * 60_000L  -> 3 * 60_000L
            gapMs <= 10 * 60_000L -> 5 * 60_000L
            else                  -> 15 * 60_000L
        }
    }
}
