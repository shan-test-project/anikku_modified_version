package mihon.feature.airingschedule

import android.app.Application
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manages a time-series of upload-delay observations.
 *
 * Each observation records how many minutes after the nearest recent AniList air time
 * a new episode appeared in the tracked extension's Latest feed.
 *
 * Storage: `filesDir/schedule_delay/observations.json` — a compact JSON array.
 *
 * Retention:
 *  - Keeps up to 14 days of entries.
 *  - When the oldest entry is more than 14 days old, all entries older than 7 days
 *    are deleted, maintaining a rolling 7-day active window.
 *
 * Delay selection:
 *  - For DELAY_N options: take the latest N entries (newest first) and return the maximum.
 */
class UploadDelayTracker {

    @Serializable
    data class DelayEntry(val t: Long, val d: Long) // t = epochMs, d = delay minutes

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val DAY_MS = TimeUnit.DAYS.toMillis(1)
    private val RETAIN_DAYS = 14L
    private val TRIM_TO_DAYS = 7L

    private fun delayFile(): File {
        val app = Injekt.get<Application>()
        val dir = File(app.filesDir, "schedule_delay")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "observations.json")
    }

    /** Returns all stored delay entries, sorted newest first. */
    fun getEntries(): List<DelayEntry> {
        return try {
            val raw = delayFile().takeIf { it.exists() }?.readText() ?: return emptyList()
            json.decodeFromString<List<DelayEntry>>(raw).sortedByDescending { it.t }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Records a new delay observation (minutes after AniList air time) and persists it.
     *
     * After recording, applies the rolling-window trim:
     *  - If any entry is older than 14 days, drop all entries older than 7 days.
     */
    fun recordObservation(delayMinutes: Long) {
        val nowMs = System.currentTimeMillis()
        val entries = getEntries().toMutableList()
        entries.add(DelayEntry(t = nowMs, d = delayMinutes))

        val oldest = entries.minOfOrNull { it.t } ?: nowMs
        val trimmed = if (nowMs - oldest > RETAIN_DAYS * DAY_MS) {
            val cutoff = nowMs - TRIM_TO_DAYS * DAY_MS
            entries.filter { it.t >= cutoff }
        } else {
            entries
        }

        try {
            delayFile().writeText(json.encodeToString(trimmed))
        } catch (e: Exception) {
            Log.e("UploadDelayTracker", "Failed to persist delay observations", e)
        }
        Log.d("UploadDelayTracker", "Recorded ${delayMinutes}min delay; total stored: ${trimmed.size}")
    }

    /**
     * Returns the maximum delay (minutes) among the latest [count] observations.
     * Returns null when no observations are stored.
     */
    fun getMaxDelayForCount(count: Int): Long? {
        val entries = getEntries() // sorted newest first
        if (entries.isEmpty()) return null
        return entries.take(count).maxOfOrNull { it.d }
    }

    /** Removes all stored delay observations. */
    fun clearAllDelays() {
        try {
            delayFile().writeText("[]")
        } catch (_: Exception) { /* ignore */ }
    }

    companion object {
        /**
         * Adjusts an AniList air time (Unix seconds) by a learned delay in minutes.
         * Returns the shifted expected-upload timestamp in seconds.
         */
        fun adjustedAirTime(anilistAirAt: Long, delayMinutes: Long): Long =
            anilistAirAt + (delayMinutes * 60L)
    }
}
