package mihon.feature.airingschedule

import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class SchedulePreferences(
    private val preferenceStore: PreferenceStore,
) {
    enum class TitleLanguage { USER_PREFERRED, ENGLISH, ROMAJI, NATIVE }

    /**
     * Upload delay interval options.
     * DELAY_3/7/14/21 → look at the latest N stored delay observations and use the maximum.
     * CUSTOM → user supplies a fixed offset in minutes.
     * NEVER → no delay applied; no background tracking.
     */
    enum class UploadDelayInterval { DELAY_3, DELAY_7, DELAY_14, DELAY_21, CUSTOM, NEVER }

    enum class AutoRefreshFrequency {
        EVERY_1_DAY, EVERY_2_DAYS, EVERY_3_DAYS, EVERY_4_DAYS,
        EVERY_5_DAYS, EVERY_6_DAYS, EVERY_7_DAYS,
    }

    fun favoriteSourceIds() = preferenceStore.getStringSet(
        "schedule_favorite_source_ids",
        emptySet(),
    )

    /**
     * The source ID of the very first extension the user ever selected in Favorite Sources.
     * This is the only extension whose Latest feed is continuously observed for upload-delay
     * tracking. Set once when the set goes from empty → non-empty; never changed afterward.
     */
    fun firstTrackedSourceId() = preferenceStore.getString(
        "schedule_first_tracked_source_id",
        "",
    )

    fun showOnlyFavoriteSources() = preferenceStore.getBoolean(
        "schedule_show_only_favorite_sources",
        false,
    )

    fun titleLanguage() = preferenceStore.getEnum(
        "schedule_title_language",
        TitleLanguage.USER_PREFERRED,
    )

    fun showAdultContent() = preferenceStore.getBoolean(
        "schedule_show_adult_content",
        false,
    )

    fun uploadDelayEnabled() = preferenceStore.getBoolean(
        "schedule_upload_delay_enabled",
        false,
    )

    fun uploadDelayRefreshInterval() = preferenceStore.getEnum(
        "schedule_upload_delay_interval",
        UploadDelayInterval.NEVER,
    )

    /**
     * User-entered manual upload delay in minutes, used when [uploadDelayRefreshInterval]
     * is set to [UploadDelayInterval.CUSTOM]. A fixed offset added to every episode's
     * AniList air time to compute the expected upload time and countdown.
     */
    fun customUploadDelayMinutes() = preferenceStore.getString(
        "schedule_custom_upload_delay_minutes",
        "60",
    )

    /**
     * A stable "last-seen" key derived from the first item in the tracked extension's
     * Latest feed (e.g. a URL or title hash). Used to detect when a genuinely new episode
     * appears between worker runs without re-counting the same entry twice.
     */
    fun lastSeenLatestEpisodeKey() = preferenceStore.getString(
        "schedule_last_seen_latest_episode_key",
        "",
    )

    fun lastDelayCheckTime() = preferenceStore.getLong(
        "schedule_last_delay_check_time",
        0L,
    )

    fun autoAddFromPinnedSources() = preferenceStore.getBoolean(
        "schedule_auto_add_from_pinned_sources",
        false,
    )

    fun scheduleAutoRefreshEnabled() = preferenceStore.getBoolean(
        "schedule_auto_refresh_enabled",
        false,
    )

    fun scheduleAutoRefreshFrequency() = preferenceStore.getEnum(
        "schedule_auto_refresh_frequency",
        AutoRefreshFrequency.EVERY_7_DAYS,
    )

    fun scheduleLastAutoRefresh() = preferenceStore.getLong(
        "schedule_last_auto_refresh",
        0L,
    )

    /** Media ids for which the user wants a single alert for the next upcoming episode. */
    fun notifyOnceMediaIds() = preferenceStore.getStringSet(
        "schedule_notify_once_media_ids",
        emptySet(),
    )

    /** Media ids for which the user wants alerts for every episode until the series finishes. */
    fun notifySeriesMediaIds() = preferenceStore.getStringSet(
        "schedule_notify_series_media_ids",
        emptySet(),
    )

    /** Composite "mediaId:episode" keys for which an alarm has already been scheduled. */
    fun scheduledAlarmKeys() = preferenceStore.getStringSet(
        "schedule_scheduled_alarm_keys",
        emptySet(),
    )

    companion object {
        /** Parses [customUploadDelayMinutes]'s raw string, clamped to a sane range. */
        fun parseCustomDelayMinutes(raw: String): Long =
            raw.trim().toLongOrNull()?.coerceIn(-24 * 60L, 24 * 60L) ?: 0L

        /** Returns the observation count N for DELAY_N interval options, or null. */
        fun intervalToCount(interval: UploadDelayInterval): Int? = when (interval) {
            UploadDelayInterval.DELAY_3 -> 3
            UploadDelayInterval.DELAY_7 -> 7
            UploadDelayInterval.DELAY_14 -> 14
            UploadDelayInterval.DELAY_21 -> 21
            else -> null
        }
    }
}
