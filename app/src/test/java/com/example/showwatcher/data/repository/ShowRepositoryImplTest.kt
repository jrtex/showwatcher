package com.example.showwatcher.data.repository

import com.example.showwatcher.data.AppError
import com.example.showwatcher.data.AppResult
import com.example.showwatcher.data.local.EpisodeEntity
import com.example.showwatcher.data.local.SeasonCacheMetaEntity
import com.example.showwatcher.data.local.ShowEntity
import com.example.showwatcher.data.local.ShowStatus
import com.example.showwatcher.data.local.ShowUpcoming
import com.example.showwatcher.data.remote.TmdbEpisode
import com.example.showwatcher.data.remote.TmdbSeasonEpisodes
import com.example.showwatcher.data.remote.TmdbShowDetails
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Covers ANDROID_HANDOFF.md's two flagged highest-risk pieces: the §4.2 toggle/advance/archive
 * state machine, and the §4.4 "never wipe watched-state on refresh" invariant.
 */
class ShowRepositoryImplTest {

    private lateinit var showDao: FakeShowDao
    private lateinit var episodeDao: FakeEpisodeDao
    private lateinit var seasonCacheDao: FakeSeasonCacheDao
    private lateinit var tmdb: FakeTmdbRemoteDataSource
    private lateinit var clock: FakeClock
    private lateinit var repository: ShowRepositoryImpl

    @Before
    fun setUp() {
        showDao = FakeShowDao()
        episodeDao = FakeEpisodeDao()
        seasonCacheDao = FakeSeasonCacheDao()
        tmdb = FakeTmdbRemoteDataSource()
        clock = FakeClock(time = 1_000_000L)
        repository = ShowRepositoryImpl(
            transactionRunner = FakeTransactionRunner(),
            showDao = showDao,
            episodeDao = episodeDao,
            seasonCacheDao = seasonCacheDao,
            tmdb = tmdb,
            clock = clock,
        )
    }

    private suspend fun seedShow(currentSeason: Int = 1, totalSeasons: Int = 1, tmdbId: Long = 42L): Long =
        showDao.insert(
            ShowEntity(
                tmdbId = tmdbId,
                title = "Test Show",
                posterPath = null,
                firstAirYear = 2020,
                status = ShowStatus.ACTIVE,
                currentSeason = currentSeason,
                totalSeasons = totalSeasons,
                createdAt = clock.nowMillis(),
                updatedAt = clock.nowMillis(),
                archivedAt = null,
            ),
        )

    private suspend fun seedEpisode(
        showId: Long,
        season: Int,
        episodeNumber: Int,
        watched: Boolean = false,
        name: String = "Episode $episodeNumber",
        airDate: String? = "2020-01-01",
    ): Long = episodeDao.insert(
        EpisodeEntity(
            showId = showId,
            seasonNumber = season,
            episodeNumber = episodeNumber,
            tmdbEpisodeId = episodeNumber.toLong(),
            name = name,
            airDate = airDate,
            watched = watched,
            watchedAt = if (watched) clock.nowMillis() else null,
        ),
    )

    // ---- §4.2 state machine ----

    @Test
    fun `unwatching in current season never triggers advance or archive`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 2)
        val e1 = seedEpisode(showId, season = 1, episodeNumber = 1, watched = true)
        seedEpisode(showId, season = 1, episodeNumber = 2, watched = true)

        val result = repository.toggleEpisodeWatched(e1) as AppResult.Success
        assertEquals(ToggleEvent.None, result.value.event)
        assertEquals(0, tmdb.getShowDetailsCallCount)
        assertEquals(1, showDao.getById(showId)!!.currentSeason)
    }

    @Test
    fun `toggling watched true in an already-advanced season never triggers evaluation`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 2)
        val oldSeasonEpisode = seedEpisode(showId, season = 1, episodeNumber = 1, watched = false)
        seedEpisode(showId, season = 2, episodeNumber = 1, watched = false)

        val result = repository.toggleEpisodeWatched(oldSeasonEpisode) as AppResult.Success
        assertEquals(ToggleEvent.None, result.value.event)
        assertEquals(0, tmdb.getShowDetailsCallCount)
        assertEquals(2, showDao.getById(showId)!!.currentSeason)
        assertTrue(episodeDao.getById(oldSeasonEpisode)!!.watched)
    }

    @Test
    fun `completing current season advances to next season when one exists`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = true)
        val lastEpisode = seedEpisode(showId, season = 1, episodeNumber = 2, watched = false)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(
                tmdbId = 42L,
                title = "Test Show",
                posterPath = null,
                firstAirYear = 2020,
                trackedSeasonNumbers = listOf(1, 2),
            ),
        )
        tmdb.seasonEpisodesResults[2] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 2,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "S2E1", airDate = "2021-01-01", tmdbEpisodeId = 201L)),
            ),
        )

        val result = repository.toggleEpisodeWatched(lastEpisode) as AppResult.Success
        assertEquals(ToggleEvent.Advanced(2), result.value.event)
        val updatedShow = showDao.getById(showId)!!
        assertEquals(2, updatedShow.currentSeason)
        assertEquals(2, updatedShow.totalSeasons)
        val newSeasonEpisodes = episodeDao.getForSeason(showId, 2)
        assertEquals(1, newSeasonEpisodes.size)
        assertFalse(newSeasonEpisodes.first().watched)
    }

    @Test
    fun `completing last season archives show and freezes currentSeason`() = runTest {
        val showId = seedShow(currentSeason = 3, totalSeasons = 3)
        val lastEpisode = seedEpisode(showId, season = 3, episodeNumber = 1, watched = false)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(
                tmdbId = 42L,
                title = "Test Show",
                posterPath = null,
                firstAirYear = 2020,
                trackedSeasonNumbers = listOf(1, 2, 3),
            ),
        )

        val result = repository.toggleEpisodeWatched(lastEpisode) as AppResult.Success
        assertEquals(ToggleEvent.Archived(3), result.value.event)
        val updatedShow = showDao.getById(showId)!!
        assertEquals(ShowStatus.ARCHIVED, updatedShow.status)
        assertEquals(3, updatedShow.currentSeason)
        assertEquals(clock.nowMillis(), updatedShow.archivedAt)
        assertEquals(0, tmdb.getSeasonEpisodesCallCount)
    }

    @Test
    fun `watching a single out-of-order episode does not falsely complete the season`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = false)
        seedEpisode(showId, season = 1, episodeNumber = 2, watched = false)
        val e3 = seedEpisode(showId, season = 1, episodeNumber = 3, watched = false)

        val result = repository.toggleEpisodeWatched(e3) as AppResult.Success
        assertEquals(ToggleEvent.None, result.value.event)
        assertEquals(0, tmdb.getShowDetailsCallCount)
    }

    // ---- setAllEpisodesWatched ("Select all") ----

    @Test
    fun `select all marks every episode watched and advances when a next season exists`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = false)
        seedEpisode(showId, season = 1, episodeNumber = 2, watched = false)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2)),
        )
        tmdb.seasonEpisodesResults[2] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 2,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "S2E1", airDate = "2021-01-01", tmdbEpisodeId = 201L)),
            ),
        )

        val result = repository.setAllEpisodesWatched(showId, seasonNumber = 1, watched = true) as AppResult.Success
        assertEquals(ToggleEvent.Advanced(2), result.value.event)
        val updatedShow = showDao.getById(showId)!!
        assertEquals(2, updatedShow.currentSeason)
        assertTrue(episodeDao.getForSeason(showId, 1).all { it.watched })
    }

    @Test
    fun `select all archives the show when the season completed is the last one`() = runTest {
        val showId = seedShow(currentSeason = 3, totalSeasons = 3)
        seedEpisode(showId, season = 3, episodeNumber = 1, watched = false)
        seedEpisode(showId, season = 3, episodeNumber = 2, watched = false)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2, 3)),
        )

        val result = repository.setAllEpisodesWatched(showId, seasonNumber = 3, watched = true) as AppResult.Success
        assertEquals(ToggleEvent.Archived(3), result.value.event)
        val updatedShow = showDao.getById(showId)!!
        assertEquals(ShowStatus.ARCHIVED, updatedShow.status)
        assertTrue(episodeDao.getForSeason(showId, 3).all { it.watched })
    }

    @Test
    fun `unselecting all never triggers advance or archive`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = true)
        seedEpisode(showId, season = 1, episodeNumber = 2, watched = true)

        val result = repository.setAllEpisodesWatched(showId, seasonNumber = 1, watched = false) as AppResult.Success
        assertEquals(ToggleEvent.None, result.value.event)
        assertEquals(0, tmdb.getShowDetailsCallCount)
        assertTrue(episodeDao.getForSeason(showId, 1).none { it.watched })
    }

    @Test
    fun `select all on a browsed non-current season marks watched but never advances or archives`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 2)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = false)
        seedEpisode(showId, season = 1, episodeNumber = 2, watched = false)
        seedEpisode(showId, season = 2, episodeNumber = 1, watched = false)

        val result = repository.setAllEpisodesWatched(showId, seasonNumber = 1, watched = true) as AppResult.Success
        assertEquals(ToggleEvent.None, result.value.event)
        assertEquals(0, tmdb.getShowDetailsCallCount)
        assertTrue(episodeDao.getForSeason(showId, 1).all { it.watched })
        assertEquals(2, showDao.getById(showId)!!.currentSeason)
    }

    // ---- ensureSeasonLoaded (season browsing) ----

    @Test
    fun `ensureSeasonLoaded fetches and caches a season with no local episodes`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 2, tmdbId = 42L)
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "S1E1", airDate = "2019-01-01", tmdbEpisodeId = 101L)),
            ),
        )

        val result = repository.ensureSeasonLoaded(showId, 1)
        assertTrue(result is AppResult.Success)
        assertEquals(1, tmdb.getSeasonEpisodesCallCount)
        val episodes = episodeDao.getForSeason(showId, 1)
        assertEquals(1, episodes.size)
        assertFalse(episodes.first().watched)
    }

    @Test
    fun `ensureSeasonLoaded makes no network call when the season is already cached`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)

        val result = repository.ensureSeasonLoaded(showId, 1)
        assertTrue(result is AppResult.Success)
        assertEquals(0, tmdb.getSeasonEpisodesCallCount)
    }

    @Test
    fun `reactivate only flips status and clears archivedAt`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 3)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        seedEpisode(showId, season = 2, episodeNumber = 1, watched = true)

        clock.time = 2_000_000L
        repository.reactivateShow(showId)

        val show = showDao.getById(showId)!!
        assertEquals(ShowStatus.ACTIVE, show.status)
        assertNull(show.archivedAt)
        assertEquals(2, show.currentSeason)
        assertTrue(episodeDao.getForSeason(showId, 2).first().watched)
    }

    // ---- setCanceled (manual "Canceled" flag on archived shows) ----

    @Test
    fun `setCanceled persists the flag and can be unset`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 2)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)

        clock.time = 2_000_000L
        repository.setCanceled(showId, true)
        assertTrue(showDao.getById(showId)!!.canceled)
        assertEquals(2_000_000L, showDao.getById(showId)!!.updatedAt)
        assertEquals(ShowStatus.ARCHIVED, showDao.getById(showId)!!.status)

        repository.setCanceled(showId, false)
        assertFalse(showDao.getById(showId)!!.canceled)
    }

    @Test
    fun `reactivate clears the canceled flag`() = runTest {
        val showId = seedShow(currentSeason = 2, totalSeasons = 2)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        repository.setCanceled(showId, true)

        repository.reactivateShow(showId)

        assertFalse(showDao.getById(showId)!!.canceled)
    }

    @Test
    fun `addShow marks episodes 1 through N watched by episode number`() = runTest {
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(
                    TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L),
                    TmdbEpisode(episodeNumber = 2, name = "E2", airDate = null, tmdbEpisodeId = 2L),
                    TmdbEpisode(episodeNumber = 3, name = "E3", airDate = null, tmdbEpisodeId = 3L),
                ),
            ),
        )

        val result = repository.addShow(tmdbId = 42L, startingSeason = 1, startingEpisode = 2) as AppResult.Success
        val episodes = episodeDao.getForSeason(result.value, 1)
        assertTrue(episodes.first { it.episodeNumber == 1 }.watched)
        assertTrue(episodes.first { it.episodeNumber == 2 }.watched)
        assertFalse(episodes.first { it.episodeNumber == 3 }.watched)
    }

    // ---- §4.4 refresh invariant ----

    @Test
    fun `refresh preserves watched state while updating metadata`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        val episodeId = seedEpisode(showId, season = 1, episodeNumber = 1, watched = true, name = "Old name", airDate = "2020-01-01")
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "New name", airDate = "2020-02-02", tmdbEpisodeId = 99L)),
            ),
        )

        repository.refreshCurrentSeason(showId, force = true)

        val episode = episodeDao.getById(episodeId)!!
        assertTrue(episode.watched)
        assertEquals("New name", episode.name)
        assertEquals("2020-02-02", episode.airDate)
        assertEquals(99L, episode.tmdbEpisodeId)
    }

    @Test
    fun `non-forced refresh within 3 days makes zero network calls`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))

        clock.time += 2 * 24 * 60 * 60 * 1000L

        repository.refreshCurrentSeason(showId, force = false)
        assertEquals(0, tmdb.getSeasonEpisodesCallCount)
        assertEquals(0, tmdb.getShowDetailsCallCount)
    }

    @Test
    fun `non-forced refresh past 3 days calls network and bumps fetchedAt`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        clock.time += 4 * 24 * 60 * 60 * 1000L

        repository.refreshCurrentSeason(showId, force = false)
        assertEquals(1, tmdb.getSeasonEpisodesCallCount)
        assertEquals(clock.nowMillis(), seasonCacheDao.getMeta(showId, 1)!!.fetchedAt)
    }

    @Test
    fun `refresh with no cache meta is treated as stale`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        repository.refreshCurrentSeason(showId, force = false)
        assertEquals(1, tmdb.getSeasonEpisodesCallCount)
    }

    @Test
    fun `forced refresh always calls network regardless of freshness`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        repository.refreshCurrentSeason(showId, force = true)
        assertEquals(1, tmdb.getSeasonEpisodesCallCount)
    }

    @Test
    fun `refresh inserts a newly added TMDB episode without conflict`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1, watched = true)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(
                    TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L),
                    TmdbEpisode(episodeNumber = 2, name = "E2 (new)", airDate = null, tmdbEpisodeId = 2L),
                ),
            ),
        )

        repository.refreshCurrentSeason(showId, force = true)

        val episodes = episodeDao.getForSeason(showId, 1)
        assertEquals(2, episodes.size)
        assertTrue(episodes.first { it.episodeNumber == 1 }.watched)
        assertFalse(episodes.first { it.episodeNumber == 2 }.watched)
    }

    @Test
    fun `refresh updates show title, poster and total seasons from TMDB`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "New Title", posterPath = "/new.jpg", firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        repository.refreshCurrentSeason(showId, force = true)

        val show = showDao.getById(showId)!!
        assertEquals("New Title", show.title)
        assertEquals("/new.jpg", show.posterPath)
        assertEquals(1, show.totalSeasons)
    }

    @Test
    fun `refresh reports the highest newly discovered season`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2, 3)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        val result = repository.refreshCurrentSeason(showId, force = true) as AppResult.Success
        assertEquals(3, result.value.newSeasonAvailable)
        assertEquals(3, showDao.getById(showId)!!.totalSeasons)
    }

    @Test
    fun `refresh reports no new season when total seasons is unchanged`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        seedEpisode(showId, season = 1, episodeNumber = 1)
        seasonCacheDao.upsertMeta(SeasonCacheMetaEntity(showId, 1, fetchedAt = clock.nowMillis(), episodeCount = 1))
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )
        tmdb.seasonEpisodesResults[1] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 1,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "E1", airDate = null, tmdbEpisodeId = 1L)),
            ),
        )

        val result = repository.refreshCurrentSeason(showId, force = true) as AppResult.Success
        assertNull(result.value.newSeasonAvailable)
    }

    // ---- refreshArchivedShow (Archive Detail "Refresh" — check for a renewal) ----

    @Test
    fun `refreshArchivedShow reactivates onto the next season when TMDB has one past currentSeason`() = runTest {
        val showId = seedShow(currentSeason = 3, totalSeasons = 3)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        repository.setCanceled(showId, true)
        seedEpisode(showId, season = 3, episodeNumber = 1, watched = true)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2, 3, 4)),
        )
        tmdb.seasonEpisodesResults[4] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = 4,
                episodes = listOf(TmdbEpisode(episodeNumber = 1, name = "S4E1", airDate = "2026-01-01", tmdbEpisodeId = 401L)),
            ),
        )

        val result = repository.refreshArchivedShow(showId) as AppResult.Success
        assertEquals(4, result.value.newSeasonNumber)

        val show = showDao.getById(showId)!!
        assertEquals(ShowStatus.ACTIVE, show.status)
        assertNull(show.archivedAt)
        assertEquals(4, show.currentSeason)
        assertEquals(4, show.totalSeasons)
        assertFalse(show.canceled)

        val newSeasonEpisodes = episodeDao.getForSeason(showId, 4)
        assertEquals(1, newSeasonEpisodes.size)
        assertFalse(newSeasonEpisodes.first().watched)
    }

    @Test
    fun `refreshArchivedShow leaves the show archived when TMDB has nothing past currentSeason`() = runTest {
        val showId = seedShow(currentSeason = 3, totalSeasons = 3)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        repository.setCanceled(showId, true)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2, 3)),
        )

        val result = repository.refreshArchivedShow(showId) as AppResult.Success
        assertNull(result.value.newSeasonNumber)
        assertEquals(0, tmdb.getSeasonEpisodesCallCount)

        val show = showDao.getById(showId)!!
        assertEquals(ShowStatus.ARCHIVED, show.status)
        assertTrue(show.canceled)
        assertEquals(555L, show.archivedAt)
        assertEquals(3, show.currentSeason)
    }

    @Test
    fun `refreshArchivedShow updates title and poster even when nothing new is found`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)

        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "New Title", posterPath = "/new.jpg", firstAirYear = 2020, trackedSeasonNumbers = listOf(1)),
        )

        repository.refreshArchivedShow(showId)

        val show = showDao.getById(showId)!!
        assertEquals("New Title", show.title)
        assertEquals("/new.jpg", show.posterPath)
        assertEquals(ShowStatus.ARCHIVED, show.status)
    }

    @Test
    fun `refreshArchivedShow propagates TMDB errors without changing show state`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 1)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        tmdb.showDetailsResult = AppResult.Error(AppError.Tmdb("Not found", 404))

        val result = repository.refreshArchivedShow(showId)
        assertTrue(result is AppResult.Error)
        assertEquals(ShowStatus.ARCHIVED, showDao.getById(showId)!!.status)
    }

    // ---- manual "Renewed" flag and premiere date ----

    private suspend fun seedArchivedShow(): Long {
        val showId = seedShow(currentSeason = 3, totalSeasons = 3)
        showDao.archive(showId, archivedAt = 555L, updatedAt = 555L)
        return showId
    }

    private fun stubDetails(seasons: List<Int>, seasonAirDates: Map<Int, String> = emptyMap()) {
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(
                tmdbId = 42L,
                title = "Test Show",
                posterPath = null,
                firstAirYear = 2020,
                trackedSeasonNumbers = seasons,
                seasonAirDates = seasonAirDates,
            ),
        )
    }

    private fun stubSeason(season: Int, vararg airDates: String?) {
        tmdb.seasonEpisodesResults[season] = AppResult.Success(
            TmdbSeasonEpisodes(
                seasonNumber = season,
                episodes = airDates.mapIndexed { i, date ->
                    TmdbEpisode(episodeNumber = i + 1, name = "E${i + 1}", airDate = date, tmdbEpisodeId = season * 100L + i)
                },
            ),
        )
    }

    @Test
    fun `renewed and canceled unset each other`() = runTest {
        val showId = seedArchivedShow()

        repository.setCanceled(showId, true)
        repository.setRenewed(showId, true)
        assertTrue(showDao.getById(showId)!!.renewed)
        assertFalse(showDao.getById(showId)!!.canceled)

        repository.setManualPremiereDate(showId, "2027-03-05")
        repository.setCanceled(showId, true)
        val show = showDao.getById(showId)!!
        assertTrue(show.canceled)
        assertFalse(show.renewed)
        assertNull(show.manualPremiereDate)
    }

    @Test
    fun `unmarking renewed clears the manual date`() = runTest {
        val showId = seedArchivedShow()
        repository.setRenewed(showId, true)
        repository.setManualPremiereDate(showId, "2027-03-05")

        repository.setRenewed(showId, false)

        assertFalse(showDao.getById(showId)!!.renewed)
        assertNull(showDao.getById(showId)!!.manualPremiereDate)
    }

    @Test
    fun `renewed flag and date survive a refresh that finds nothing new`() = runTest {
        val showId = seedArchivedShow()
        repository.setRenewed(showId, true)
        repository.setManualPremiereDate(showId, "2027-03-05")
        stubDetails(listOf(1, 2, 3))

        repository.refreshArchivedShow(showId)

        val show = showDao.getById(showId)!!
        assertTrue(show.renewed)
        assertEquals("2027-03-05", show.manualPremiereDate)
        assertEquals(ShowStatus.ARCHIVED, show.status)
    }

    @Test
    fun `undated official season replaces the renewed flag but keeps the manual date`() = runTest {
        val showId = seedArchivedShow()
        repository.setRenewed(showId, true)
        repository.setManualPremiereDate(showId, "2027-03-05")
        stubDetails(listOf(1, 2, 3, 4))
        stubSeason(4)

        repository.refreshArchivedShow(showId)

        val show = showDao.getById(showId)!!
        assertEquals(ShowStatus.ACTIVE, show.status)
        assertEquals(4, show.currentSeason)
        assertFalse(show.renewed)
        assertEquals("2027-03-05", show.manualPremiereDate)

        // TMDB dates the season later on: the official date takes over.
        stubDetails(listOf(1, 2, 3, 4), seasonAirDates = mapOf(4 to "2027-04-01"))
        repository.refreshCurrentSeason(showId, force = true)
        assertEquals("2027-04-01", showDao.getById(showId)!!.seasonAirDate)
        assertNull(showDao.getById(showId)!!.manualPremiereDate)
    }

    @Test
    fun `official first episode date replaces the manual date`() = runTest {
        val showId = seedArchivedShow()
        repository.setRenewed(showId, true)
        repository.setManualPremiereDate(showId, "2027-03-05")
        stubDetails(listOf(1, 2, 3, 4))
        stubSeason(4, "2027-04-01", null)

        repository.refreshArchivedShow(showId)

        assertNull(showDao.getById(showId)!!.manualPremiereDate)
    }

    @Test
    fun `manual date is ignored for a plain archived show and for an officially dated season`() = runTest {
        val archivedId = seedArchivedShow()
        repository.setManualPremiereDate(archivedId, "2027-03-05")
        assertNull(showDao.getById(archivedId)!!.manualPremiereDate)

        stubDetails(listOf(1), seasonAirDates = mapOf(1 to "2027-04-01"))
        stubSeason(1)
        val datedId = (repository.addShow(tmdbId = 43L) as AppResult.Success).value
        repository.setManualPremiereDate(datedId, "2027-03-05")
        assertEquals("2027-04-01", showDao.getById(datedId)!!.seasonAirDate)
        assertNull(showDao.getById(datedId)!!.manualPremiereDate)
    }

    @Test
    fun `completing a season clears the manual date on advance and on archive`() = runTest {
        val showId = seedShow(currentSeason = 1, totalSeasons = 2)
        seedEpisode(showId, season = 1, episodeNumber = 1, airDate = null)
        repository.setManualPremiereDate(showId, "2027-03-05")
        stubDetails(listOf(1, 2))
        stubSeason(2, null)

        repository.setAllEpisodesWatched(showId, 1, true)
        assertEquals(2, showDao.getById(showId)!!.currentSeason)
        assertNull(showDao.getById(showId)!!.manualPremiereDate)

        repository.setManualPremiereDate(showId, "2028-03-05")
        repository.setAllEpisodesWatched(showId, 2, true)
        assertEquals(ShowStatus.ARCHIVED, showDao.getById(showId)!!.status)
        assertNull(showDao.getById(showId)!!.manualPremiereDate)
    }

    @Test
    fun `non-forced archived refresh only calls TMDB when the last check is over 3 days old`() = runTest {
        val showId = seedArchivedShow()
        stubDetails(listOf(1, 2, 3))

        repository.refreshArchivedShow(showId, force = false)
        assertEquals(1, tmdb.getShowDetailsCallCount)

        val threeDays = 3L * 24 * 60 * 60 * 1000
        clock.time += threeDays
        repository.refreshArchivedShow(showId, force = false)
        assertEquals(1, tmdb.getShowDetailsCallCount)

        clock.time += 1
        repository.refreshArchivedShow(showId, force = false)
        assertEquals(2, tmdb.getShowDetailsCallCount)
    }

    @Test
    fun `upcoming date prefers episode, then season, then manual`() {
        val show = ShowEntity(
            tmdbId = 1L, title = "T", posterPath = null, firstAirYear = null, status = ShowStatus.ACTIVE,
            currentSeason = 2, totalSeasons = 2, createdAt = 0L, updatedAt = 0L, archivedAt = null,
            manualPremiereDate = "2027-01-01", seasonAirDate = "2027-02-02",
        )
        val byEpisode = ShowUpcoming(show, firstEpisodeAirDate = "2027-03-03", nextEpisodeAirDate = null)
        assertEquals("2027-03-03", byEpisode.displayDate)
        assertFalse(byEpisode.isManualDate)

        val bySeason = ShowUpcoming(show, firstEpisodeAirDate = null, nextEpisodeAirDate = null)
        assertEquals("2027-02-02", bySeason.displayDate)
        assertFalse(bySeason.isManualDate)

        val manual = ShowUpcoming(show.copy(seasonAirDate = null, renewed = true), null, null)
        assertEquals("2027-01-01", manual.displayDate)
        assertTrue(manual.isManualDate)
        assertEquals(3, manual.upcomingSeason)
    }

    @Test
    fun `unwatched episode from an earlier season does not hide the premiere date`() {
        val show = ShowEntity(
            tmdbId = 1L, title = "T", posterPath = null, firstAirYear = null, status = ShowStatus.ACTIVE,
            currentSeason = 4, totalSeasons = 4, createdAt = 0L, updatedAt = 0L, archivedAt = null,
            manualPremiereDate = "2027-03-05",
        )
        val leftover = ShowUpcoming(show, null, nextEpisodeAirDate = "2020-01-08", nextEpisodeSeasonNumber = 1)
        assertEquals("2027-03-05", leftover.displayDate)

        val current = ShowUpcoming(show, "2027-04-01", nextEpisodeAirDate = "2027-04-08", nextEpisodeSeasonNumber = 4)
        assertEquals("2027-04-08", current.displayDate)
    }

    // ---- getShowSeasons (Add Show season picker) ----

    @Test
    fun `getShowSeasons returns the tracked season numbers`() = runTest {
        tmdb.showDetailsResult = AppResult.Success(
            TmdbShowDetails(tmdbId = 42L, title = "Test Show", posterPath = null, firstAirYear = 2020, trackedSeasonNumbers = listOf(1, 2, 3)),
        )

        val result = repository.getShowSeasons(42L) as AppResult.Success
        assertEquals(listOf(1, 2, 3), result.value)
    }

    @Test
    fun `getShowSeasons propagates TMDB errors`() = runTest {
        tmdb.showDetailsResult = AppResult.Error(AppError.Tmdb("Not found", 404))

        val result = repository.getShowSeasons(42L)
        assertTrue(result is AppResult.Error)
    }
}
