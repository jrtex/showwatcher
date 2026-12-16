package com.example.showwatcher.data.local

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class ShowWithProgress(
    @Embedded val show: ShowEntity,
    val totalCount: Int,
    val watchedCount: Int,
    val nextEpisodeAirDate: String?,
    val nextEpisodeSeasonNumber: Int? = null,
    val nextEpisodeNumber: Int? = null,
    val nextEpisodeName: String? = null,
)

/**
 * Active-status shows whose current season's first episode hasn't aired yet (or has no known air
 * date), plus archived shows manually marked renewed. The episode fields are null for the latter.
 */
data class ShowUpcoming(
    @Embedded val show: ShowEntity,
    val firstEpisodeAirDate: String?,
    val nextEpisodeAirDate: String?,
    val nextEpisodeSeasonNumber: Int? = null,
    val nextEpisodeNumber: Int? = null,
    val nextEpisodeName: String? = null,
) {
    /** The season being waited for: a renewed show's row is still on the season it completed. */
    val upcomingSeason: Int get() = if (show.renewed) show.currentSeason + 1 else show.currentSeason

    private val officialPremiereDate: String? get() = firstEpisodeAirDate ?: show.seasonAirDate

    /** Official date when TMDB has one, otherwise the hand-entered one. */
    val premiereDate: String? get() = officialPremiereDate ?: show.manualPremiereDate

    val isManualDate: Boolean get() = officialPremiereDate == null && show.manualPremiereDate != null

    /**
     * The next episode is the upcoming season's own, with a date. An unwatched leftover from an
     * earlier season doesn't count: its long-past date would hide the premiere date.
     */
    val hasDatedNextEpisode: Boolean
        get() = nextEpisodeAirDate != null && nextEpisodeSeasonNumber == upcomingSeason

    /** Date used for sorting and month headers. */
    val displayDate: String? get() = if (hasDatedNextEpisode) nextEpisodeAirDate else premiereDate
}

/** A show plus the air date of its most recently watched episode, for Archive sort purposes. */
data class ShowWithLastWatchedEpisode(
    @Embedded val show: ShowEntity,
    val lastWatchedEpisodeAirDate: String?,
    val lastWatchedSeasonNumber: Int? = null,
    val lastWatchedEpisodeNumber: Int? = null,
    val lastWatchedEpisodeName: String? = null,
)

@Dao
interface ShowDao {
    @Query("SELECT * FROM shows WHERE id = :showId")
    suspend fun getById(showId: Long): ShowEntity?

    @Query("SELECT * FROM shows WHERE id = :showId")
    fun observeById(showId: Long): Flow<ShowEntity?>

    @Query("SELECT * FROM shows WHERE tmdbId = :tmdbId")
    suspend fun getByTmdbId(tmdbId: Long): ShowEntity?

    // The lastWatchedEpisodeAirDate subquery takes the air date of the highest-numbered watched
    // episode (by season then episode number) — the most recently watched episode in viewing
    // order, used for Archive sort purposes instead of "next episode to watch" (which is null for
    // nearly all archived/fully-watched shows).
    @Query(
        """
        SELECT s.*,
        (SELECT airDate FROM episodes e WHERE e.showId = s.id AND e.watched = 1
            ORDER BY e.seasonNumber DESC, e.episodeNumber DESC LIMIT 1) AS lastWatchedEpisodeAirDate,
        (SELECT seasonNumber FROM episodes e WHERE e.showId = s.id AND e.watched = 1
            ORDER BY e.seasonNumber DESC, e.episodeNumber DESC LIMIT 1) AS lastWatchedSeasonNumber,
        (SELECT episodeNumber FROM episodes e WHERE e.showId = s.id AND e.watched = 1
            ORDER BY e.seasonNumber DESC, e.episodeNumber DESC LIMIT 1) AS lastWatchedEpisodeNumber,
        (SELECT name FROM episodes e WHERE e.showId = s.id AND e.watched = 1
            ORDER BY e.seasonNumber DESC, e.episodeNumber DESC LIMIT 1) AS lastWatchedEpisodeName
        FROM shows s WHERE s.status = :status AND s.renewed = 0
        ORDER BY s.updatedAt DESC
        """,
    )
    fun observeByStatusWithLastWatchedEpisode(status: String): Flow<List<ShowWithLastWatchedEpisode>>

    // Air dates are stored as ISO "YYYY-MM-DD" text, so lexicographic comparison against
    // `:today` (also "YYYY-MM-DD") is a correct chronological comparison without needing
    // date parsing. A null/missing first-episode air date counts as not-yet-aired.
    @Query(
        """
        SELECT * FROM (
            SELECT s.*,
            (SELECT COUNT(*) FROM episodes e WHERE e.showId = s.id AND e.seasonNumber = s.currentSeason) AS totalCount,
            (SELECT COUNT(*) FROM episodes e WHERE e.showId = s.id AND e.seasonNumber = s.currentSeason AND e.watched = 1) AS watchedCount,
            (SELECT airDate FROM episodes e WHERE e.showId = s.id AND e.seasonNumber = s.currentSeason
                ORDER BY e.episodeNumber ASC LIMIT 1) AS firstEpisodeAirDate,
            (SELECT airDate FROM episodes e WHERE e.showId = s.id AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeAirDate,
            (SELECT seasonNumber FROM episodes e WHERE e.showId = s.id AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeSeasonNumber,
            (SELECT episodeNumber FROM episodes e WHERE e.showId = s.id AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeNumber,
            (SELECT name FROM episodes e WHERE e.showId = s.id AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeName
            FROM shows s WHERE s.status = :status
        )
        WHERE firstEpisodeAirDate IS NOT NULL AND firstEpisodeAirDate <= :today
        ORDER BY updatedAt DESC
        """,
    )
    fun observeActiveWithProgress(today: String, status: String = ShowStatus.ACTIVE): Flow<List<ShowWithProgress>>

    // Renewed shows are still archived on their completed season, so `s.renewed = 0` blanks their
    // episode columns: those would describe the finished season, not the upcoming one. A null
    // firstEpisodeAirDate also keeps them listed here until TMDB has the new season.
    @Query(
        """
        SELECT * FROM (
            SELECT s.*,
            (SELECT airDate FROM episodes e WHERE e.showId = s.id AND s.renewed = 0 AND e.seasonNumber = s.currentSeason
                ORDER BY e.episodeNumber ASC LIMIT 1) AS firstEpisodeAirDate,
            (SELECT airDate FROM episodes e WHERE e.showId = s.id AND s.renewed = 0 AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeAirDate,
            (SELECT seasonNumber FROM episodes e WHERE e.showId = s.id AND s.renewed = 0 AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeSeasonNumber,
            (SELECT episodeNumber FROM episodes e WHERE e.showId = s.id AND s.renewed = 0 AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeNumber,
            (SELECT name FROM episodes e WHERE e.showId = s.id AND s.renewed = 0 AND e.watched = 0
                ORDER BY e.seasonNumber ASC, e.episodeNumber ASC LIMIT 1) AS nextEpisodeName
            FROM shows s WHERE s.status = :status OR s.renewed = 1
        )
        WHERE firstEpisodeAirDate IS NULL OR firstEpisodeAirDate > :today
        ORDER BY updatedAt DESC
        """,
    )
    fun observeUpcoming(today: String, status: String = ShowStatus.ACTIVE): Flow<List<ShowUpcoming>>

    @Insert
    suspend fun insert(show: ShowEntity): Long

    /** A manual premiere date belongs to the season being left, so it's dropped here. */
    @Query(
        "UPDATE shows SET currentSeason = :currentSeason, totalSeasons = :totalSeasons, " +
            "manualPremiereDate = NULL, updatedAt = :updatedAt WHERE id = :showId",
    )
    suspend fun advanceSeason(showId: Long, currentSeason: Int, totalSeasons: Int, updatedAt: Long)

    @Query(
        "UPDATE shows SET title = :title, posterPath = :posterPath, totalSeasons = :totalSeasons, " +
            "updatedAt = :updatedAt WHERE id = :showId",
    )
    suspend fun updateMetadata(showId: Long, title: String, posterPath: String?, totalSeasons: Int, updatedAt: Long)

    @Query(
        "UPDATE shows SET status = :status, archivedAt = :archivedAt, manualPremiereDate = NULL, " +
            "seasonAirDate = NULL, updatedAt = :updatedAt WHERE id = :showId",
    )
    suspend fun archive(showId: Long, status: String = ShowStatus.ARCHIVED, archivedAt: Long, updatedAt: Long)

    @Query(
        "UPDATE shows SET status = :status, archivedAt = NULL, canceled = 0, renewed = 0, " +
            "manualPremiereDate = NULL, updatedAt = :updatedAt WHERE id = :showId",
    )
    suspend fun reactivate(showId: Long, status: String = ShowStatus.ACTIVE, updatedAt: Long)

    /**
     * Reactivate onto a specific (newly-discovered) season, e.g. a renewal found via archive
     * refresh. Keeps any manual premiere date: TMDB often lists a season before dating it, and
     * [setSeasonAirDate] drops the manual date once there's an official one.
     */
    @Query(
        "UPDATE shows SET status = :status, archivedAt = NULL, canceled = 0, renewed = 0, " +
            "currentSeason = :currentSeason, totalSeasons = :totalSeasons, updatedAt = :updatedAt WHERE id = :showId",
    )
    suspend fun reactivateWithSeason(
        showId: Long,
        currentSeason: Int,
        totalSeasons: Int,
        updatedAt: Long,
        status: String = ShowStatus.ACTIVE,
    )

    /** Canceled and renewed unset each other. Archived rows only, so a late tap can't mark a reactivated show. */
    @Query(
        "UPDATE shows SET canceled = :canceled, " +
            "renewed = CASE WHEN :canceled THEN 0 ELSE renewed END, " +
            "manualPremiereDate = CASE WHEN :canceled THEN NULL ELSE manualPremiereDate END, " +
            "updatedAt = :updatedAt WHERE id = :showId AND status = 'archived'",
    )
    suspend fun setCanceled(showId: Long, canceled: Boolean, updatedAt: Long)

    /** Counterpart of [setCanceled]; un-renewing also drops the manual premiere date. */
    @Query(
        "UPDATE shows SET renewed = :renewed, " +
            "canceled = CASE WHEN :renewed THEN 0 ELSE canceled END, " +
            "manualPremiereDate = CASE WHEN :renewed THEN manualPremiereDate ELSE NULL END, " +
            "updatedAt = :updatedAt WHERE id = :showId AND status = 'archived'",
    )
    suspend fun setRenewed(showId: Long, renewed: Boolean, updatedAt: Long)

    /** No-op for shows that can't be upcoming, or whose season TMDB has already dated. */
    @Query(
        "UPDATE shows SET manualPremiereDate = :date, updatedAt = :updatedAt " +
            "WHERE id = :showId AND seasonAirDate IS NULL AND (status = 'active' OR renewed = 1)",
    )
    suspend fun setManualPremiereDate(showId: Long, date: String?, updatedAt: Long)

    /**
     * Stores TMDB's date for [seasonNumber]; [hasOfficialDate] (season- or episode-level) drops
     * the manual one. No-op if the show was archived or moved to another season mid-refresh.
     */
    @Query(
        "UPDATE shows SET seasonAirDate = :seasonAirDate, " +
            "manualPremiereDate = CASE WHEN :hasOfficialDate THEN NULL ELSE manualPremiereDate END " +
            "WHERE id = :showId AND status = 'active' AND currentSeason = :seasonNumber",
    )
    suspend fun setSeasonAirDate(showId: Long, seasonNumber: Int, seasonAirDate: String?, hasOfficialDate: Boolean)

    @Query("UPDATE shows SET tmdbCheckedAt = :checkedAt WHERE id = :showId")
    suspend fun setTmdbCheckedAt(showId: Long, checkedAt: Long)

    @Query("DELETE FROM shows WHERE id = :showId")
    suspend fun deleteById(showId: Long)
}
