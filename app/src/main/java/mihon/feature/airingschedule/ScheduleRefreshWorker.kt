package mihon.feature.airingschedule

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.kanade.domain.anime.model.toSAnime
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Periodic WorkManager job that:
 *  1. Determines and stores the *first pinned* extension as the sole delay-tracking source.
 *  2. Collects upload-delay observations for that one source only, storing them compactly
 *     in [SchedulePreferences.delayObservationsCompact] (max ≈ 4 KB for 21 days of data).
 *  3. Always schedules itself at the MINIMUM interval (15 minutes) when upload-delay tracking
 *     is enabled — so data collection is as continuous as WorkManager allows, 24/7.
 *  4. The user's [SchedulePreferences.UploadDelayInterval] setting is repurposed as a
 *     *lookback window*: it controls how far back into the stored observations the delay
 *     average looks, NOT how often the worker runs.
 *
 * Data lifecycle (managed by [UploadDelayTracker]):
 *  - 14-day active window  → rotates to grace block
 *  - 7-day grace block     → deleted once ≥ 7 days of fresh active data exist
 *
 * First-pinned-source detection:
 *  [SchedulePreferences.pinnedSourcesOrdered] stores a JSON array of source IDs in the
 *  order they were first observed as pinned. On every run the worker reconciles this list
 *  against the live set (new sources appended, removed sources dropped) and updates
 *  [SchedulePreferences.trackedPinnedSourceId] to always reflect the first-pinned source.
 */
class ScheduleRefreshWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withIOContext {
        try {
            val schedulePrefs = Injekt.get<SchedulePreferences>()
            if (!schedulePrefs.uploadDelayEnabled().get()) return@withIOContext Result.success()

            // ── Step 1: identify and persist the first-pinned source ────────────
            val currentPinned = Injekt.get<SourcePreferences>().pinnedSources().get()
            val trackedSourceId = resolveAndPersistTrackedSource(schedulePrefs, currentPinned)
                ?: run {
                    schedulePrefs.lastDelayCheckTime().set(System.currentTimeMillis() / 1000L)
                    return@withIOContext Result.success()
                }

            // ── Step 2: fetch aired entries for this week ───────────────────────
            val nowEpoch = System.currentTimeMillis() / 1000L
            val airedEntries = fetchAiredEntries(schedulePrefs, nowEpoch)
            if (airedEntries.isEmpty()) {
                schedulePrefs.lastDelayCheckTime().set(nowEpoch)
                return@withIOContext Result.success()
            }

            // ── Step 3: narrow to library anime on the tracked source only ──────
            val libraryAnime = Injekt.get<GetLibraryAnime>().await()
                .map { it.anime }
                .filter { it.source.toString() == trackedSourceId }
            if (libraryAnime.isEmpty()) {
                schedulePrefs.lastDelayCheckTime().set(nowEpoch)
                return@withIOContext Result.success()
            }

            // ── Step 4: collect observations and store ──────────────────────────
            val observations = collectDelayObservations(airedEntries, libraryAnime)
            Injekt.get<UploadDelayTracker>().recordObservations(observations)

            schedulePrefs.lastDelayCheckTime().set(nowEpoch)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    /**
     * Reconciles [SchedulePreferences.pinnedSourcesOrdered] against the current live set of
     * pinned sources to maintain insertion-order:
     *  - Sources newly added to the pinned set are **appended** to the ordered list.
     *  - Sources that are no longer pinned are **removed** from the ordered list.
     *
     * Sets [SchedulePreferences.trackedPinnedSourceId] to the first element of the
     * resulting ordered list (= the source that was pinned first) and returns it.
     * Returns null if the current pinned set is empty.
     */
    private fun resolveAndPersistTrackedSource(
        prefs: SchedulePreferences,
        currentPinned: Set<String>,
    ): String? {
        if (currentPinned.isEmpty()) {
            prefs.trackedPinnedSourceId().set("")
            return null
        }

        // Load the stored ordered list.
        val orderedJson = prefs.pinnedSourcesOrdered().get()
        val storedOrdered: MutableList<String> = try {
            val jsonInst = Json { ignoreUnknownKeys = true }
            jsonInst.parseToJsonElement(orderedJson).jsonArray
                .map { it.jsonPrimitive.content }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }

        // Remove sources that are no longer pinned.
        storedOrdered.removeAll { it !in currentPinned }

        // Append newly pinned sources (not yet tracked) in stable iteration order.
        for (id in currentPinned) {
            if (id !in storedOrdered) storedOrdered.add(id)
        }

        // Persist the updated ordered list.
        val updatedJson = buildJsonArray { storedOrdered.forEach { add(JsonPrimitive(it)) } }.toString()
        prefs.pinnedSourcesOrdered().set(updatedJson)

        // The first element is the first-ever-pinned source.
        val firstPinned = storedOrdered.firstOrNull() ?: return null
        prefs.trackedPinnedSourceId().set(firstPinned)
        return firstPinned
    }

    /** Fetches this week's schedule and returns only the entries that aired since the last check. */
    private suspend fun fetchAiredEntries(
        schedulePrefs: SchedulePreferences,
        nowEpoch: Long,
    ): List<AiringScheduleEntry> {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .toLocalDate().atStartOfDay(zone)
        val weekEnd = weekStart.plusDays(7).minusSeconds(1)

        val entries = AiringScheduleRepository().getWeeklySchedule(
            weekStart.toEpochSecond(),
            weekEnd.toEpochSecond(),
            includeAdult = schedulePrefs.showAdultContent().get(),
        )

        // Only look at episodes that aired within the window since the last check,
        // so the same episode is not re-observed (and the average skewed) on every run.
        val lastCheckTime = schedulePrefs.lastDelayCheckTime().get()
        val windowStart = if (lastCheckTime > 0L) lastCheckTime else nowEpoch - 24 * 3600L
        return entries.filter { it.airingAt in windowStart..nowEpoch }
    }

    /**
     * Collects upload-delay observations for this run.
     *
     * Strategy (in priority order):
     *
     * 1. **Latest-feed scan** — cast the source to [CatalogueSource] and page through
     *    [CatalogueSource.getLatestUpdates]. Each `SAnime` returned carries the source's own
     *    canonical URL, so we can match it against library anime by URL (exact match, no title
     *    ambiguity). This is the primary path because it directly surfaces what the source
     *    considers "recently uploaded" and avoids the romanisation-mismatch problem that
     *    plagues title-based matching.
     *
     * 2. **Title-match fallback** — for sources that do not expose a Latest feed
     *    ([CatalogueSource.supportsLatest] == false) or when the feed scan produced no
     *    observations, the worker falls back to the original approach: for each schedule entry
     *    find library anime whose stored title matches one of the AniList title candidates, then
     *    call [getEpisodeList] directly on that anime.
     *
     * Both paths share the same [MAX_SOURCE_CALLS_PER_RUN] budget so neither can stall
     * WorkManager.
     */
    private suspend fun collectDelayObservations(
        airedEntries: List<AiringScheduleEntry>,
        libraryAnime: List<Anime>,
    ): List<Pair<String, Long>> {
        val sourceManager = Injekt.get<SourceManager>()
        val observations = mutableListOf<Pair<String, Long>>()
        var sourceCallsThisRun = 0

        // All library anime are on the same tracked source (filtered by caller).
        val trackedSource = libraryAnime.firstOrNull()?.let { sourceManager.get(it.source) }

        // ── Primary path: Latest-feed scan ──────────────────────────────────
        if (trackedSource != null) {
            val (latestObs, latestCalls) = scanLatestFeedForDelays(
                source = trackedSource,
                libraryByUrl = libraryAnime.associateBy { it.url },
                airedEntries = airedEntries,
                maxSourceCalls = MAX_SOURCE_CALLS_PER_RUN,
            )
            observations.addAll(latestObs)
            sourceCallsThisRun += latestCalls
        }

        // ── Fallback path: title-match + getEpisodeList ──────────────────────
        // Run when the source has no Latest feed or when the feed scan found nothing,
        // so we still collect data for extensions that don't support getLatestUpdates.
        if (observations.isEmpty()) {
            for (entry in airedEntries) {
                if (sourceCallsThisRun >= MAX_SOURCE_CALLS_PER_RUN) break
                val matches = matchingLibraryAnime(entry, libraryAnime)
                for (anime in matches) {
                    if (sourceCallsThisRun >= MAX_SOURCE_CALLS_PER_RUN) break
                    val source = sourceManager.get(anime.source) ?: continue
                    sourceCallsThisRun++
                    observeUploadDelay(source, anime, entry)?.let { delayMinutes ->
                        observations.add(anime.source.toString() to delayMinutes)
                    }
                }
            }
        }
        return observations
    }

    /**
     * Pages through [CatalogueSource.getLatestUpdates] and records a delay observation
     * for every library anime that appears there with a recently-aired episode.
     *
     * Matching is done by **URL** (`sAnime.url == libraryAnime.url`), which is the
     * extension's own canonical identifier for an anime and is unaffected by the
     * title romanisation differences between AniList and the source.
     *
     * Returns a pair of (observations, numberOfSourceCallsMade) so the caller can
     * account for them in the shared [MAX_SOURCE_CALLS_PER_RUN] budget.
     */
    private suspend fun scanLatestFeedForDelays(
        source: Source,
        libraryByUrl: Map<String, Anime>,
        airedEntries: List<AiringScheduleEntry>,
        maxSourceCalls: Int,
    ): Pair<List<Pair<String, Long>>, Int> {
        val catalogueSource = source as? CatalogueSource ?: return emptyList<Pair<String, Long>>() to 0
        if (!catalogueSource.supportsLatest) return emptyList<Pair<String, Long>>() to 0

        val observations = mutableListOf<Pair<String, Long>>()
        var callsUsed = 0
        var page = 1

        while (callsUsed < maxSourceCalls) {
            // Each getLatestUpdates call counts as one source call.
            val animesPage = runCatching {
                catalogueSource.getLatestUpdates(page)
            }.getOrNull() ?: break
            callsUsed++

            for (sAnime in animesPage.animes) {
                // URL-based lookup: exact match against the extension's own identifier.
                val libraryAnime = libraryByUrl[sAnime.url] ?: continue
                if (callsUsed >= maxSourceCalls) break

                // Fetch the full episode list for the matched library anime.
                // Use the fully-initialised library domain model (via toSAnime()) rather than
                // the bare SAnime from the feed, which may have minimal fields populated.
                val episodes = runCatching {
                    source.getEpisodeList(libraryAnime.toSAnime())
                }.getOrNull() ?: continue
                callsUsed++

                for (entry in airedEntries) {
                    val ep = episodes.firstOrNull { abs(it.episode_number - entry.episode) < 0.01f }
                        ?: continue
                    val uploadDate = ep.date_upload
                    if (uploadDate <= 0L) continue
                    val delayMinutes = (uploadDate / 1000L - entry.airingAt) / 60L
                    if (delayMinutes in -60L..(24 * 60L)) {
                        observations.add(libraryAnime.source.toString() to delayMinutes)
                    }
                }
            }

            if (!animesPage.hasNextPage) break
            page++
        }
        return observations to callsUsed
    }

    private fun matchingLibraryAnime(
        entry: AiringScheduleEntry,
        libraryAnime: List<Anime>,
    ): List<Anime> {
        val titleCandidates = listOfNotNull(
            entry.titleUserPreferred,
            entry.titleEnglish,
            entry.titleRomaji,
            entry.titleNative,
        ).map { it.trim().lowercase() }.toSet()
        return libraryAnime.filter { it.title.trim().lowercase() in titleCandidates }
    }

    /**
     * Queries the source's episode list directly and returns the observed upload delay
     * in minutes, if plausible. Used by the title-match fallback path.
     */
    private suspend fun observeUploadDelay(
        source: Source,
        anime: Anime,
        entry: AiringScheduleEntry,
    ): Long? {
        val episodes = runCatching { source.getEpisodeList(anime.toSAnime()) }.getOrNull() ?: return null
        val matchingEpisode = episodes.firstOrNull { abs(it.episode_number - entry.episode) < 0.01f } ?: return null
        val uploadDate = matchingEpisode.date_upload
        if (uploadDate <= 0L) return null

        val delayMinutes = (uploadDate / 1000L - entry.airingAt) / 60L
        // Discard implausible outliers to keep the running average reliable.
        return delayMinutes.takeIf { it in -60L..(24 * 60L) }
    }

    companion object {
        private const val WORK_NAME = "ScheduleRefreshWorker"

        /** Maximum source API calls per single worker invocation. */
        private const val MAX_SOURCE_CALLS_PER_RUN = 12

        /**
         * Schedules the worker to run as often as WorkManager allows (15-minute minimum) so
         * that delay data is collected continuously — 24/7 as long as the device has network.
         *
         * The [interval] parameter is no longer used to set the worker period; it now only
         * controls the *lookback window* applied in [UploadDelayTracker.getDelays] when
         * computing the displayed delay. Passing [SchedulePreferences.UploadDelayInterval.NEVER]
         * or [SchedulePreferences.UploadDelayInterval.CUSTOM] cancels the worker entirely.
         */
        fun schedule(context: Context, interval: SchedulePreferences.UploadDelayInterval) {
            val wm = WorkManager.getInstance(context)
            if (interval == SchedulePreferences.UploadDelayInterval.NEVER ||
                interval == SchedulePreferences.UploadDelayInterval.CUSTOM
            ) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            // Always use the minimum WorkManager repeat interval (15 min) so data collection
            // is as continuous as the OS allows, regardless of the user's lookback preference.
            val request = PeriodicWorkRequestBuilder<ScheduleRefreshWorker>(15L, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        // No battery-low or device-idle gate: collect on best-effort basis
                        // whenever the device is online, even during active use.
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
