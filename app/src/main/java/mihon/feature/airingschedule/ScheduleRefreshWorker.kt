package mihon.feature.airingschedule

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/**
 * Periodic WorkManager job (minimum 15-minute interval) that observes the Latest feed of
 * the very first extension the user selected in Favorite Sources, detecting new episodes
 * and recording how many minutes after the nearest recent AniList air time each one appeared.
 *
 * Key rules:
 *  - Tracks ONLY the [SchedulePreferences.firstTrackedSourceId] extension.
 *  - Does NOT match by anime name or URL.
 *  - Does NOT check whether the anime is in the user's library.
 *  - A stable episode key (url hash) prevents double-counting the same episode.
 *  - Delay = (time worker detected the new episode) − (nearest AniList air time ≤ now).
 */
class ScheduleRefreshWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val schedulePrefs = Injekt.get<SchedulePreferences>()
            if (!schedulePrefs.uploadDelayEnabled().get()) return@withContext Result.success()

            val trackedSourceId = schedulePrefs.firstTrackedSourceId().get()
            if (trackedSourceId.isBlank()) return@withContext Result.success()

            val interval = schedulePrefs.uploadDelayRefreshInterval().get()
            // NEVER and CUSTOM mean no background tracking needed; worker should be cancelled.
            if (interval == SchedulePreferences.UploadDelayInterval.NEVER ||
                interval == SchedulePreferences.UploadDelayInterval.CUSTOM
            ) {
                return@withContext Result.success()
            }

            val sourceManager = Injekt.get<SourceManager>()
            val source = sourceManager.get(trackedSourceId.toLongOrNull() ?: return@withContext Result.success())
                as? AnimeCatalogueSource
                ?: return@withContext Result.success()

            if (!source.supportsLatest) return@withContext Result.success()

            // Fetch Latest feed page 1 of the tracked extension.
            val latestPage = runCatching { source.getLatestUpdates(page = 1) }.getOrNull()
                ?: return@withContext Result.success()

            val topEntry = latestPage.animes.firstOrNull() ?: return@withContext Result.success()

            // Use the anime URL as a stable key to avoid double-counting.
            val episodeKey = topEntry.url
            val lastKey = schedulePrefs.lastSeenLatestEpisodeKey().get()

            if (episodeKey == lastKey) {
                // Nothing new since last check.
                return@withContext Result.success()
            }

            // A new episode appeared. Save the key immediately to prevent double-counting.
            schedulePrefs.lastSeenLatestEpisodeKey().set(episodeKey)

            // Find the nearest recent AniList air time from the cached schedule.
            val nowEpoch = System.currentTimeMillis() / 1000L
            val nearestAirTime = findNearestRecentAirTime(nowEpoch) ?: run {
                Log.d(TAG, "No recent AniList air time found; skipping delay recording.")
                return@withContext Result.success()
            }

            val delayMinutes = (nowEpoch - nearestAirTime) / 60L
            // Discard implausible values (very negative or more than 24 h late).
            if (delayMinutes < -60L || delayMinutes > 24 * 60L) {
                Log.d(TAG, "Delay $delayMinutes min out of range; discarding.")
                return@withContext Result.success()
            }

            Injekt.get<UploadDelayTracker>().recordObservation(delayMinutes)
            schedulePrefs.lastDelayCheckTime().set(nowEpoch)
            Log.d(TAG, "New episode detected; recorded delay = ${delayMinutes}min")

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "ScheduleRefreshWorker failed", e)
            Result.retry()
        }
    }

    /**
     * Reads the cached weekly AniList schedule and returns the Unix epoch (seconds) of the
     * most recently aired episode that aired at or before [nowEpoch], within the last 48 hours.
     * Returns null when no suitable entry exists.
     */
    private suspend fun findNearestRecentAirTime(nowEpoch: Long): Long? {
        val cache = runCatching { ScheduleDataRefreshWorker.readCache(context) }.getOrNull()
            ?: return null
        val fortyEightHoursAgo = nowEpoch - 48 * 60 * 60L
        return cache.entries
            .map { it.airingAt }
            .filter { it in fortyEightHoursAgo..nowEpoch }
            .maxOrNull()
    }

    companion object {
        private const val TAG = "ScheduleRefreshWorker"
        private const val WORK_NAME = "ScheduleRefreshWorker"

        /**
         * Schedules the periodic worker at the minimum WorkManager interval (15 min).
         * For DELAY_3/7/14/21 intervals the tracking always runs at 15 min — the N value
         * controls how many stored observations are used to compute the max delay, not how
         * often the worker polls.
         * For NEVER or CUSTOM, the worker is cancelled instead.
         */
        fun schedule(context: Context, interval: SchedulePreferences.UploadDelayInterval) {
            val wm = WorkManager.getInstance(context)
            if (interval == SchedulePreferences.UploadDelayInterval.NEVER ||
                interval == SchedulePreferences.UploadDelayInterval.CUSTOM
            ) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<ScheduleRefreshWorker>(15L, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
