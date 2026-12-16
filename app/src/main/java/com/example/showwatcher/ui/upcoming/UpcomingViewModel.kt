package com.example.showwatcher.ui.upcoming

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.showwatcher.data.AppResult
import com.example.showwatcher.data.Clock
import com.example.showwatcher.data.SettingsRepository
import com.example.showwatcher.data.ViewMode
import com.example.showwatcher.data.local.ShowUpcoming
import com.example.showwatcher.data.repository.ShowRepository
import com.example.showwatcher.data.today
import com.example.showwatcher.ui.common.RefreshEvent
import com.example.showwatcher.ui.common.ShowListKind
import com.example.showwatcher.ui.common.UiState
import com.example.showwatcher.ui.common.isDateSort
import com.example.showwatcher.ui.common.sortedByShowOrder
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@HiltViewModel
class UpcomingViewModel @Inject constructor(
    private val repository: ShowRepository,
    private val settingsRepository: SettingsRepository,
    clock: Clock,
) : ViewModel() {
    val uiState: StateFlow<UiState<List<ShowUpcoming>>> =
        combine(repository.observeUpcomingShows(), settingsRepository.sortOrder) { shows, order ->
            shows.sortedByShowOrder(
                order,
                kind = ShowListKind.UPCOMING,
                today = clock.today(),
                title = { it.show.title },
                sortDate = { it.displayDate },
            )
        }
            .map<List<ShowUpcoming>, UiState<List<ShowUpcoming>>> { UiState.Content(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UiState.Loading)

    val viewMode: StateFlow<ViewMode> = settingsRepository.viewMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ViewMode.DEFAULT)

    /** List view inserts month dividers only when the list is ordered by date. */
    val showMonthHeaders: StateFlow<Boolean> = settingsRepository.sortOrder
        .map { it.isDateSort() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setViewMode(mode: ViewMode) {
        viewModelScope.launch { settingsRepository.setViewMode(mode) }
    }

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing

    private val _events = MutableSharedFlow<RefreshEvent>()
    val events: SharedFlow<RefreshEvent> = _events

    /**
     * Pull-to-refresh: re-fetches every show currently shown on this tab. Manually renewed shows
     * are still archived, so they're checked for the new season that would make them official.
     */
    fun refreshAll() {
        if (_isRefreshing.value) return
        val shows = (uiState.value as? UiState.Content)?.data?.map { it.show } ?: return
        if (shows.isEmpty()) return
        val (renewed, active) = shows.partition { it.renewed }

        viewModelScope.launch {
            _isRefreshing.value = true
            val semaphore = Semaphore(5)
            val (activeResults, renewedResults) = coroutineScope {
                val activeJobs = active.map { show ->
                    async { semaphore.withPermit { repository.refreshCurrentSeason(show.id, force = true) } }
                }
                val renewedJobs = renewed.map { show ->
                    async { semaphore.withPermit { repository.refreshArchivedShow(show.id) } }
                }
                activeJobs.awaitAll() to renewedJobs.awaitAll()
            }
            val newSeasonCount = activeResults.count { it is AppResult.Success && it.value.newSeasonAvailable != null }
            val confirmedCount = renewedResults.count { it is AppResult.Success && it.value.newSeasonNumber != null }
            val errorCount = (activeResults + renewedResults).count { it is AppResult.Error }
            _events.emit(
                when {
                    errorCount > 0 -> RefreshEvent.Error("$errorCount show${if (errorCount == 1) "" else "s"} couldn't be refreshed")
                    confirmedCount > 0 -> RefreshEvent.Banner(
                        "$confirmedCount renewal${if (confirmedCount == 1) "" else "s"} confirmed by TMDB",
                    )
                    newSeasonCount > 0 -> RefreshEvent.Banner(
                        "$newSeasonCount show${if (newSeasonCount == 1) "" else "s"} have new seasons available",
                    )
                    else -> RefreshEvent.Banner("Up to date")
                },
            )
            _isRefreshing.value = false
        }
    }
}
