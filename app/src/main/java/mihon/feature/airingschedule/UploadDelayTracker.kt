package mihon.feature.airingschedule

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import uy.kohesive.injekt.injectLazy

/**
 * Manages auto-learned upload delay for the FIRST pinned extension only.
 *
 * ── Compact storage format ───────────────────────────────────────────────────
 * Stored in [SchedulePreferences.delayObservationsCompact] as a JSON string:
 *
 *   {
 *     "src": "<sourceId>",
 *     "bh":  <baseHour>,                       // Unix epoch / 3600 for the active window
 *     "obs": [[hourOffset, avgDelayMins], …],  // hourly buckets, max 336 entries (14 days)
 *     "grace": [[hourOffset, avgDelayMins], …] // optional: previous 14-day block kept
 *                                               // during the 7-day transition before deletion
 *   }
 *
 * At ~7 chars per [offset,delay] pair × 336 entries ≈ 2.4 KB for the active window,
 * plus ≤ 1.2 KB for the grace block → total always under 4 KB.
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Lifecycle
 * ---------
 * 1. Active window grows for 14 days (336 hourly buckets).
 * 2. After 14 days the window rotates: active → grace, new active window starts.
 * 3. Once the new active window has accumulated ≥ 7 days (168 entries), the grace
 *    block is deleted, completing the transition.
 *
 * Delay calculation
 * -----------------
 * [getDelays] / [getDelay] average only the observations that fall within the
 * lookback window defined by the user's [SchedulePreferences.UploadDelayInterval]
 * setting (mapped to hours via [lookbackHoursForInterval]).
 */
class UploadDelayTracker {

    private val prefs: SchedulePreferences by injectLazy()
    private val json: Json by injectLazy()

    // ── Internal data container ─────────────────────────────────────────────

    private data class CompactData(
        val sourceId: String,
        val baseHour: Long,
        /** Hourly-bucketed observations: (hourOffset from baseHour, avg delay in minutes). */
        val obs: List<Pair<Int, Int>>,
        /** Previous 14-day block retained during the 7-day fresh-data transition. Null when not in transition. */
        val grace: List<Pair<Int, Int>>? = null,
    )

    // ── Serialisation ───────────────────────────────────────────────────────

    private fun loadData(): CompactData? {
        val raw = prefs.delayObservationsCompact().get()
        if (raw.isBlank()) return null
        return try {
            val obj = json.parseToJsonElement(raw).jsonObject
            val src = obj["src"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null
            val bh = obj["bh"]?.jsonPrimitive?.long ?: return null
            val obs = obj["obs"]?.jsonArray?.mapNotNull { el ->
                val a = el.jsonArray
                a[0].jsonPrimitive.int to a[1].jsonPrimitive.int
            } ?: emptyList()
            val grace = obj["grace"]?.jsonArray?.mapNotNull { el ->
                val a = el.jsonArray
                a[0].jsonPrimitive.int to a[1].jsonPrimitive.int
            }
            CompactData(src, bh, obs, grace)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveData(data: CompactData) {
        fun pairsToJsonArray(pairs: List<Pair<Int, Int>>): JsonArray = buildJsonArray {
            pairs.forEach { (h, d) ->
                add(buildJsonArray { add(JsonPrimitive(h)); add(JsonPrimitive(d)) })
            }
        }
        val obj = buildJsonObject {
            put("src", data.sourceId)
            put("bh", data.baseHour)
            put("obs", pairsToJsonArray(data.obs))
            data.grace?.let { put("grace", pairsToJsonArray(it)) }
        }
        prefs.delayObservationsCompact().set(obj.toString())
        Log.d("UploadDelayTracker",
            "saved ${data.obs.size} obs + ${data.grace?.size ?: 0} grace for src=${data.sourceId}")
    }

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Records a new delay observation for [sourceId].
     * Silently ignored when [sourceId] does not match the tracked pinned source
     * (set in [SchedulePreferences.trackedPinnedSourceId]).
     */
    fun recordObservation(sourceId: String, observedDelayMinutes: Long) {
        recordObservations(listOf(sourceId to observedDelayMinutes))
    }

    /**
     * Batch-records observations. Only entries whose sourceId matches the tracked pinned
     * source are stored; all others are silently discarded.
     */
    fun recordObservations(observations: List<Pair<String, Long>>) {
        val trackedId = prefs.trackedPinnedSourceId().get()
        // Determine which source to accept: tracked source if set, else fall back to the
        // first item (only on initial bootstrap before the tracked ID is set by the worker).
        val acceptedId = trackedId.takeIf { it.isNotBlank() }
            ?: observations.firstOrNull()?.first
            ?: return
        val relevantObs = observations.filter { (id, _) -> id == acceptedId }
        if (relevantObs.isEmpty()) return

        val nowHour = (System.currentTimeMillis() / 1000L / 3600L).toInt()
        val ACTIVE_WINDOW_HOURS = 14 * 24   // 336 — max hourly buckets in the active block
        val GRACE_MIN_FRESH_HOURS = 7 * 24  // 168 — new data needed before grace is deleted

        for ((sourceId, delayMins) in relevantObs) {
            val delayMinsInt = delayMins.toInt().coerceIn(-120, 1440)
            val existing = loadData()

            if (existing == null || existing.sourceId != sourceId) {
                // First observation or source changed — start a fresh window.
                saveData(CompactData(
                    sourceId = sourceId,
                    baseHour = nowHour.toLong(),
                    obs = listOf(0 to delayMinsInt),
                ))
                continue
            }

            val windowAgeHours = (nowHour - existing.baseHour.toInt()).coerceAtLeast(0)

            if (windowAgeHours > ACTIVE_WINDOW_HOURS) {
                // Active window is older than 14 days — rotate it to grace and start fresh.
                // If the current grace is now old enough that we already have 7+ days of
                // fresh obs in the *new* active window, discard grace entirely.
                val freshWindowSize = existing.obs.size
                val newGrace = if (freshWindowSize >= GRACE_MIN_FRESH_HOURS) {
                    // We have at least 7 days of fresh data → delete old grace, use no grace.
                    null
                } else {
                    // Still in transition — keep previous obs as grace (drop old grace).
                    existing.obs
                }
                saveData(CompactData(
                    sourceId = sourceId,
                    baseHour = nowHour.toLong(),
                    obs = listOf(0 to delayMinsInt),
                    grace = newGrace,
                ))
            } else {
                // Within the active 14-day window — bucket by hour offset.
                val hourOffset = windowAgeHours
                val mutableObs = existing.obs.toMutableList()
                val existingIdx = mutableObs.indexOfFirst { it.first == hourOffset }
                if (existingIdx >= 0) {
                    // Merge into the existing bucket: running simple average.
                    val prev = mutableObs[existingIdx].second
                    mutableObs[existingIdx] = hourOffset to ((prev + delayMinsInt) / 2)
                } else {
                    mutableObs.add(hourOffset to delayMinsInt)
                }
                // Safety trim: never store more than ACTIVE_WINDOW_HOURS buckets.
                val trimmed = if (mutableObs.size > ACTIVE_WINDOW_HOURS) {
                    mutableObs.takeLast(ACTIVE_WINDOW_HOURS)
                } else {
                    mutableObs
                }
                // Once we have ≥ 7 days of fresh active data, the grace block can be dropped.
                val prunedGrace = if (trimmed.size >= GRACE_MIN_FRESH_HOURS) null else existing.grace

                saveData(existing.copy(obs = trimmed, grace = prunedGrace))
            }
        }
    }

    /**
     * Returns the learned delay in minutes for [sourceId] by averaging observations that
     * fall within the last [lookbackHours] hours. Returns null when:
     *  - No data is stored.
     *  - [sourceId] does not match the tracked source.
     *  - No observations fall within the lookback window (falls back to grace if present).
     */
    fun getDelay(sourceId: String, lookbackHours: Int = DEFAULT_LOOKBACK_HOURS): Long? {
        val data = loadData() ?: return null
        if (data.sourceId != sourceId) return null

        val nowHour = (System.currentTimeMillis() / 1000L / 3600L).toInt()
        // Convert lookback to an hourOffset threshold: observations with
        // (baseHour + offset) >= (nowHour - lookbackHours) are in range.
        val cutoffOffset = ((nowHour - data.baseHour.toInt()) - lookbackHours).coerceAtLeast(0)

        val relevant = data.obs.filter { (offset, _) -> offset >= cutoffOffset }
        if (relevant.isNotEmpty()) {
            return relevant.map { it.second }.average().toLong()
        }
        // Nothing in the active window within the lookback — try grace as a fallback.
        val grace = data.grace ?: return null
        return if (grace.isNotEmpty()) grace.map { it.second }.average().toLong() else null
    }

    /**
     * Returns all stored delays as a {sourceId → delayMinutes} map, for compatibility with
     * [AiringScheduleScreenModel]. Only the tracked source ever appears in the map.
     * Pass [lookbackHours] to control which observations contribute to the average.
     */
    fun getDelays(lookbackHours: Int = DEFAULT_LOOKBACK_HOURS): Map<String, Long> {
        val data = loadData() ?: return emptyMap()
        val delay = getDelay(data.sourceId, lookbackHours) ?: return emptyMap()
        return mapOf(data.sourceId to delay)
    }

    /**
     * Backwards-compatible overload for callers that don't supply a lookback window.
     * Uses [DEFAULT_LOOKBACK_HOURS].
     */
    fun getDelays(): Map<String, Long> = getDelays(DEFAULT_LOOKBACK_HOURS)

    /** Returns the sourceId currently being tracked, or null if none. */
    fun getTrackedSourceId(): String? =
        prefs.trackedPinnedSourceId().get().takeIf { it.isNotBlank() }

    /** Clears the stored delay for a source (legacy compatibility). */
    fun clearDelay(sourceId: String) {
        val data = loadData() ?: return
        if (data.sourceId == sourceId) clearAllDelays()
    }

    /** Clears all stored delay observations and the tracked-source setting. */
    fun clearAllDelays() {
        prefs.delayObservationsCompact().set("")
        prefs.sourceUploadDelays().set("{}")
    }

    companion object {
        private const val DEFAULT_LOOKBACK_HOURS = 7 * 24

        /**
         * Converts a stored delay (minutes) to the expected upload timestamp.
         * [anilistAirAt] is the Unix epoch in **seconds** from AniList.
         * Returns the adjusted timestamp in seconds.
         */
        fun adjustedAirTime(anilistAirAt: Long, delayMinutes: Long): Long =
            anilistAirAt + (delayMinutes * 60L)

        /**
         * Maps [UploadDelayInterval] to a lookback window in hours.
         * The interval setting now controls *how far back* to look when averaging
         * the collected observations rather than how often the worker runs.
         */
        fun lookbackHoursForInterval(interval: SchedulePreferences.UploadDelayInterval): Int =
            when (interval) {
                SchedulePreferences.UploadDelayInterval.THIRTY_MIN -> 2     // short window
                SchedulePreferences.UploadDelayInterval.ONE_HOUR -> 6
                SchedulePreferences.UploadDelayInterval.TWO_HOURS -> 12
                SchedulePreferences.UploadDelayInterval.SIX_HOURS -> 48
                SchedulePreferences.UploadDelayInterval.TWELVE_HOURS -> 7 * 24
                SchedulePreferences.UploadDelayInterval.CUSTOM,
                SchedulePreferences.UploadDelayInterval.NEVER,
                -> DEFAULT_LOOKBACK_HOURS
            }
    }
}
