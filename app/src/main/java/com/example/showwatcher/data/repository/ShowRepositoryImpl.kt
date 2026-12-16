package com.example.showwatcher.data.repository

import android.database.sqlite.SQLiteConstraintException
import com.example.showwatcher.data.AppError
import com.example.showwatcher.data.AppResult
import com.example.showwatcher.data.Clock
import com.example.showwatcher.data.today
import com.example.showwatcher.data.local.EpisodeDao
import com.example.showwatcher.data.local.EpisodeEntity
import com.example.showwatcher.data.local.SeasonCacheDao
import com.example.showwatcher.data.local.SeasonCacheMetaEntity
import com.example.showwatcher.data.local.ShowDao
import com.example.showwatcher.data.local.ShowEntity
import com.example.showwatcher.data.local.ShowStatus
import com.example.showwatcher.data.local.ShowUpcoming
import com.example.showwatcher.data.local.ShowWithLastWatchedEpisode
import com.example.showwatcher.data.local.ShowWithProgress
import com.example.showwatcher.data.local.TransactionRunner
import com.example.showwatcher.data.remote.TmdbEpisode
import com.example.showwatcher.data.remote.TmdbRemoteDataSource
import com.example.showwatcher.data.remote.TmdbSearchResult
import com.example.showwatcher.data.remote.TmdbShowDetails
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow

private const val STALE_AFTER_MILLIS = 3L * 24 * 60 * 60 * 1000

class ShowRepositoryImpl @Inject constructor(
    private val transactionRunner: TransactionRunner,
    private val showDao: ShowDao,
    private val episodeDao: EpisodeDao,
    private val seasonCacheDao: SeasonCacheDao,
    private val tmdb: TmdbRemoteDataSource,
    private val clock: Clock,
) : ShowRepository {

    override fun observeShowsByLastWatchedEpisode(status: String): Flow<List<ShowWithLastWatchedEpisode>> =
        showDao.observeByStatusWithLastWatchedEpisode(status)

    override fun observeActiveShowsWithProgress(): Flow<List<ShowWithProgress>> =
        showDao.observeActiveWithProgress(today = clock.today())

    override fun observeUpcomingShows(): Flow<List<ShowUpcoming>> =
        showDao.observeUpcoming(today = clock.today())

    override fun observeShow(showId: Long): Flow<ShowEntity?> = showDao.observeById(showId)

    override suspend fun getShow(showId: Long): ShowEntity? = showDao.getById(showId)

    override fun observeEpisodes(showId: Long, seasonNumber: Int): Flow<List<EpisodeEntity>> =
        episodeDao.observeForSeason(showId, seasonNumber)

    override suspend fun getEpisodes(showId: Long, seasonNumber: Int): List<EpisodeEntity> =
        episodeDao.getForSeason(showId, seasonNumber)

    override suspend fun getDistinctSeasonNumbers(showId: Long): List<Int> =
        episodeDao.getDistinctSeasonNumbers(showId)

    override suspend fun searchTmdb(query: String): AppResult<List<TmdbSearchResult>> =
        tmdb.searchTv(query)

    override suspend fun getShowSeasons(tmdbId: Long): AppResult<List<Int>> =
        when (val result = tmdb.getShowDetails(tmdbId)) {
            is AppResult.Success -> AppResult.Success(result.value.trackedSeasonNumbers)
            is AppResult.Error -> result
        }

    override suspend fun addShow(tmdbId: Long, startingSeason: Int, startingEpisode: Int): AppResult<Long> {
        if (showDao.getByTmdbId(tmdbId) != null) {
            return AppResult.Error(AppError.AlreadyAdded)
        }

        val detailsResult = tmdb.getShowDetails(tmdbId)
        val details = when (detailsResult) {
            is AppResult.Error -> return detailsResult
            is AppResult.Success -> detailsResult.value
        }

        val seasonResult = tmdb.getSeasonEpisodes(tmdbId, startingSeason)
        val season = when (seasonResult) {
            is AppResult.Error -> return seasonResult
            is AppResult.Success -> seasonResult.value
        }

        val now = clock.nowMillis()
        val show = ShowEntity(
            tmdbId = tmdbId,
            title = details.title,
            posterPath = details.posterPath,
            firstAirYear = details.firstAirYear,
            status = ShowStatus.ACTIVE,
            currentSeason = startingSeason,
            totalSeasons = details.trackedSeasonNumbers.size,
            createdAt = now,
            updatedAt = now,
            archivedAt = null,
            seasonAirDate = details.seasonAirDates[startingSeason],
        )

        return try {
            val showId = transactionRunner.run {
                val id = showDao.insert(show)
                upsertSeasonEpisodes(id, startingSeason, season.episodes, now)
                if (startingEpisode > 0) {
                    episodeDao.markWatchedUpToEpisodeNumber(id, startingSeason, startingEpisode, now)
                }
                id
            }
            AppResult.Success(showId)
        } catch (e: SQLiteConstraintException) {
            AppResult.Error(AppError.AlreadyAdded)
        }
    }

    override suspend fun toggleEpisodeWatched(episodeId: Long): AppResult<ToggleOutcome> {
        val episode = episodeDao.getById(episodeId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Episode $episodeId not found")))

        val newWatched = !episode.watched
        val now = clock.nowMillis()
        episodeDao.setWatched(episodeId, newWatched, if (newWatched) now else null)

        val show = showDao.getById(episode.showId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Show ${episode.showId} not found")))

        val evaluatesCompletion = newWatched && episode.seasonNumber == show.currentSeason
        if (!evaluatesCompletion) {
            return AppResult.Success(
                ToggleOutcome(show, episodeDao.getForSeason(show.id, show.currentSeason), ToggleEvent.None),
            )
        }

        val watchedCount = episodeDao.countWatchedForSeason(show.id, show.currentSeason)
        val totalCount = episodeDao.countTotalForSeason(show.id, show.currentSeason)
        if (watchedCount < totalCount) {
            return AppResult.Success(
                ToggleOutcome(show, episodeDao.getForSeason(show.id, show.currentSeason), ToggleEvent.None),
            )
        }

        return evaluateSeasonCompletion(show, now)
    }

    override suspend fun setAllEpisodesWatched(showId: Long, seasonNumber: Int, watched: Boolean): AppResult<ToggleOutcome> {
        val show = showDao.getById(showId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Show $showId not found")))
        val now = clock.nowMillis()
        episodeDao.setAllWatchedForSeason(showId, seasonNumber, watched, if (watched) now else null)

        if (!watched || seasonNumber != show.currentSeason) {
            return AppResult.Success(
                ToggleOutcome(show, episodeDao.getForSeason(showId, seasonNumber), ToggleEvent.None),
            )
        }

        return evaluateSeasonCompletion(show, now)
    }

    override suspend fun ensureSeasonLoaded(showId: Long, seasonNumber: Int): AppResult<Unit> {
        if (episodeDao.getForSeason(showId, seasonNumber).isNotEmpty()) return AppResult.Success(Unit)

        val show = showDao.getById(showId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Show $showId not found")))
        val seasonResult = tmdb.getSeasonEpisodes(show.tmdbId, seasonNumber)
        val season = when (seasonResult) {
            is AppResult.Error -> return seasonResult
            is AppResult.Success -> seasonResult.value
        }
        transactionRunner.run { upsertSeasonEpisodes(showId, seasonNumber, season.episodes, clock.nowMillis()) }
        return AppResult.Success(Unit)
    }

    /**
     * Season complete: consult TMDB for the authoritative season list before writing anything,
     * then either archive (no season past the current one) or advance to the next season. Shared
     * by [toggleEpisodeWatched] and [setAllEpisodesWatched] so "season complete" has one definition.
     */
    private suspend fun evaluateSeasonCompletion(show: ShowEntity, now: Long): AppResult<ToggleOutcome> {
        val detailsResult = tmdb.getShowDetails(show.tmdbId)
        val details = when (detailsResult) {
            is AppResult.Error -> return detailsResult
            is AppResult.Success -> detailsResult.value
        }
        val nextSeasonNumber = details.trackedSeasonNumbers.filter { it > show.currentSeason }.minOrNull()

        if (nextSeasonNumber == null) {
            transactionRunner.run {
                showDao.archive(showId = show.id, archivedAt = now, updatedAt = now)
            }
            val archivedShow = showDao.getById(show.id)!!
            return AppResult.Success(
                ToggleOutcome(
                    archivedShow,
                    episodeDao.getForSeason(show.id, show.currentSeason),
                    ToggleEvent.Archived(seasonsCompleted = show.currentSeason),
                ),
            )
        }

        val nextSeasonResult = tmdb.getSeasonEpisodes(show.tmdbId, nextSeasonNumber)
        val nextSeason = when (nextSeasonResult) {
            is AppResult.Error -> return nextSeasonResult
            is AppResult.Success -> nextSeasonResult.value
        }

        transactionRunner.run {
            showDao.advanceSeason(
                showId = show.id,
                currentSeason = nextSeasonNumber,
                totalSeasons = details.trackedSeasonNumbers.size,
                updatedAt = now,
            )
            upsertSeasonEpisodes(show.id, nextSeasonNumber, nextSeason.episodes, now)
            storeOfficialDate(show.id, nextSeasonNumber, details, nextSeason.episodes)
        }

        val advancedShow = showDao.getById(show.id)!!
        return AppResult.Success(
            ToggleOutcome(
                advancedShow,
                episodeDao.getForSeason(show.id, nextSeasonNumber),
                ToggleEvent.Advanced(nextSeasonNumber),
            ),
        )
    }

    override suspend fun refreshCurrentSeason(showId: Long, force: Boolean): AppResult<RefreshOutcome> {
        val show = showDao.getById(showId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Show $showId not found")))
        val season = show.currentSeason
        val meta = seasonCacheDao.getMeta(showId, season)
        val now = clock.nowMillis()
        val isStale = meta == null || (now - meta.fetchedAt) > STALE_AFTER_MILLIS

        if (!force && !isStale) {
            return AppResult.Success(RefreshOutcome(show, episodeDao.getForSeason(showId, season)))
        }

        val detailsResult = tmdb.getShowDetails(show.tmdbId)
        val details = when (detailsResult) {
            is AppResult.Error -> return detailsResult
            is AppResult.Success -> detailsResult.value
        }

        val seasonResult = tmdb.getSeasonEpisodes(show.tmdbId, season)
        val seasonEpisodes = when (seasonResult) {
            is AppResult.Error -> return seasonResult
            is AppResult.Success -> seasonResult.value
        }

        val newSeasonAvailable = details.trackedSeasonNumbers.filter { it > show.totalSeasons }.maxOrNull()

        transactionRunner.run {
            showDao.updateMetadata(showId, details.title, details.posterPath, details.trackedSeasonNumbers.size, now)
            upsertSeasonEpisodes(showId, season, seasonEpisodes.episodes, now)
            storeOfficialDate(showId, season, details, seasonEpisodes.episodes)
        }

        return AppResult.Success(
            RefreshOutcome(showDao.getById(showId)!!, episodeDao.getForSeason(showId, season), newSeasonAvailable),
        )
    }

    override suspend fun reactivateShow(showId: Long) {
        showDao.reactivate(showId = showId, updatedAt = clock.nowMillis())
    }

    override suspend fun setCanceled(showId: Long, canceled: Boolean) {
        showDao.setCanceled(showId = showId, canceled = canceled, updatedAt = clock.nowMillis())
    }

    override suspend fun setRenewed(showId: Long, renewed: Boolean) {
        showDao.setRenewed(showId = showId, renewed = renewed, updatedAt = clock.nowMillis())
    }

    override suspend fun setManualPremiereDate(showId: Long, date: String?) {
        showDao.setManualPremiereDate(showId = showId, date = date, updatedAt = clock.nowMillis())
    }

    override suspend fun refreshArchivedShow(showId: Long, force: Boolean): AppResult<ArchiveRefreshOutcome> {
        val show = showDao.getById(showId)
            ?: return AppResult.Error(AppError.Unknown(IllegalStateException("Show $showId not found")))

        val checkedAt = show.tmdbCheckedAt
        if (!force && checkedAt != null && clock.nowMillis() - checkedAt <= STALE_AFTER_MILLIS) {
            return AppResult.Success(ArchiveRefreshOutcome(show))
        }

        val detailsResult = tmdb.getShowDetails(show.tmdbId)
        val details = when (detailsResult) {
            is AppResult.Error -> return detailsResult
            is AppResult.Success -> detailsResult.value
        }

        val now = clock.nowMillis()
        val nextSeasonNumber = details.trackedSeasonNumbers.filter { it > show.currentSeason }.minOrNull()

        if (nextSeasonNumber == null) {
            transactionRunner.run {
                showDao.updateMetadata(showId, details.title, details.posterPath, details.trackedSeasonNumbers.size, now)
                showDao.setTmdbCheckedAt(showId, now)
            }
            return AppResult.Success(ArchiveRefreshOutcome(showDao.getById(showId)!!, newSeasonNumber = null))
        }

        val nextSeasonResult = tmdb.getSeasonEpisodes(show.tmdbId, nextSeasonNumber)
        val nextSeason = when (nextSeasonResult) {
            is AppResult.Error -> return nextSeasonResult
            is AppResult.Success -> nextSeasonResult.value
        }

        transactionRunner.run {
            showDao.reactivateWithSeason(
                showId = showId,
                currentSeason = nextSeasonNumber,
                totalSeasons = details.trackedSeasonNumbers.size,
                updatedAt = now,
            )
            upsertSeasonEpisodes(showId, nextSeasonNumber, nextSeason.episodes, now)
            storeOfficialDate(showId, nextSeasonNumber, details, nextSeason.episodes)
            showDao.setTmdbCheckedAt(showId, now)
        }

        return AppResult.Success(ArchiveRefreshOutcome(showDao.getById(showId)!!, newSeasonNumber = nextSeasonNumber))
    }

    override suspend fun deleteShow(showId: Long) {
        showDao.deleteById(showId)
    }

    /**
     * Records TMDB's date for the show's current season. Any official date, on the season or on
     * its first episode, replaces a hand-entered one; an undated season leaves it alone.
     */
    private suspend fun storeOfficialDate(
        showId: Long,
        seasonNumber: Int,
        details: TmdbShowDetails,
        episodes: List<TmdbEpisode>,
    ) {
        val seasonAirDate = details.seasonAirDates[seasonNumber]
        val firstEpisodeAirDate = episodes.minByOrNull { it.episodeNumber }?.airDate
        showDao.setSeasonAirDate(
            showId = showId,
            seasonNumber = seasonNumber,
            seasonAirDate = seasonAirDate,
            hasOfficialDate = seasonAirDate != null || firstEpisodeAirDate != null,
        )
    }

    /**
     * Upsert-by-episode_number, keyed on (showId, seasonNumber, episodeNumber): existing rows only
     * get name/airDate/tmdbEpisodeId updated (watched/watchedAt are never touched here), new rows
     * are inserted unwatched. Never delete-and-reinsert (ANDROID_HANDOFF.md §4.4). Shared by both
     * the refresh path and the advance-to-a-new-season path so there is one upsert implementation,
     * not two. Must be called from inside a `TransactionRunner.run` block.
     */
    private suspend fun upsertSeasonEpisodes(
        showId: Long,
        seasonNumber: Int,
        episodes: List<TmdbEpisode>,
        fetchedAt: Long,
    ) {
        for (ep in episodes) {
            val existing = episodeDao.findEpisode(showId, seasonNumber, ep.episodeNumber)
            if (existing != null) {
                episodeDao.updateEpisodeMetadataOnly(existing.id, ep.name, ep.airDate, ep.tmdbEpisodeId)
            } else {
                episodeDao.insert(
                    EpisodeEntity(
                        showId = showId,
                        seasonNumber = seasonNumber,
                        episodeNumber = ep.episodeNumber,
                        tmdbEpisodeId = ep.tmdbEpisodeId,
                        name = ep.name,
                        airDate = ep.airDate,
                        watched = false,
                        watchedAt = null,
                    ),
                )
            }
        }
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, seasonNumber, fetchedAt, episodes.size))
    }
}
