package app.aaps.plugins.source.notificationreader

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
 *    evidence of a shorter sensor cadence.
 *  - An unchanged value from an app that reposts is a new reading only once the next reading is
 *    due, plus a fifth of the interval for the app to show a new value. It is stored at the time
 *    it was due: the latest reading due, counted in whole intervals from the last stored reading,
 *    so stable stretches keep the phase of the sensor and a gap is not filled. After a restart it
 *    is not known whether the app reposts, and it is taken to repost.
 *  - An app that posted nothing for an interval less a fifth posts once per reading: whatever it
 *    posts is a new reading, stored at once. So is the first value after such a silence.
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
        var lastAcceptedTimestamp: Long,
        var intervalMs: Long,
        var pendingLongerIntervalMs: Long,
        var consecutiveLongGapCount: Int,
        var lastValueMgdl: Int? = null,
        var lastReadingTimestamp: Long = lastAcceptedTimestamp,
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
        // An app that posted nothing for nearly an interval does not repost: whatever it posts now is a new reading.
        // After a restart that is not known, and the phase of the last reading is kept.
        val reposting = state.lastPostTimestamp?.let { now - it < state.intervalMs - margin } ?: true
        state.lastPostTimestamp = now
        // A state saved by 4.0.1 has no value: take the first value after the update as the one of its last
        // reading. Only a loaded state lacks a value, and its first post always counts as reposting.
        if (state.lastValueMgdl == null) {
            state.lastValueMgdl = valueMgdl
            return null
        }
        val repost = reposting && valueMgdl == state.lastValueMgdl
        // The same value reposted is a new reading only once the next one is due.
        if (repost && now < state.lastReadingTimestamp + state.intervalMs + margin) return null

        val gap = now - state.lastAcceptedTimestamp
        // A new and the old value posted within seconds of each other at a reading.
        if (gap < margin) return null
        // A new value is read when it shows up, an unchanged one when its reading was due: the latest
        // reading due, so a gap without notifications is not filled with the same value.
        val readingTimestamp =
            if (repost) {
                val readingsDue = max(1L, (now - margin - state.lastReadingTimestamp) / state.intervalMs)
                state.lastReadingTimestamp + readingsDue * state.intervalMs
            } else now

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

        state.lastAcceptedTimestamp = now
        state.lastValueMgdl = valueMgdl
        state.lastReadingTimestamp = readingTimestamp
        persist()
        return readingTimestamp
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
                    .put("t", s.lastAcceptedTimestamp)
                    .put("i", s.intervalMs)
                    .put("pi", s.pendingLongerIntervalMs)
                    .put("c", s.consecutiveLongGapCount)
                    .put("r", s.lastReadingTimestamp)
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
                    lastAcceptedTimestamp = lastAccepted,
                    intervalMs = o.getLong("i"),
                    pendingLongerIntervalMs = o.optLong("pi", 0L),
                    consecutiveLongGapCount = o.optInt("c", 0),
                    lastValueMgdl = if (o.has("v")) o.getInt("v") else null,
                    lastReadingTimestamp = o.optLong("r", lastAccepted)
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
