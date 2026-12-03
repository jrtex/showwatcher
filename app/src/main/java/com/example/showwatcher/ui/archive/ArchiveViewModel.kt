package com.example.showwatcher.ui.archive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.showwatcher.data.AppResult
import com.example.showwatcher.data.Clock
import com.example.showwatcher.data.SettingsRepository
import com.example.showwatcher.data.ViewMode
import com.example.showwatcher.data.local.ShowStatus
import com.example.showwatcher.data.local.ShowWithLastWatchedEpisode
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

/** Archived shows split into those that may still be renewed and those manually marked canceled. */
data class ArchiveShows(
    val archived: List<ShowWithLastWatchedEpisode>,
    val canceled: List<ShowWithLastWatchedEpisode>,
) {
    val all: List<ShowWithLastWatchedEpisode> get() = archived + canceled
}

@HiltViewModel
class ArchiveViewModel @Inject constructor(
    private val repository: ShowRepository,
    private val settingsRepository: SettingsRepository,
    clock: Clock,
) : ViewModel() {
    val uiState: StateFlow<UiState<ArchiveShows>> =
        combine(repository.observeShowsByLastWatchedEpisode(ShowStatus.ARCHIVED), settingsRepository.sortOrder) { shows, order ->
            val (archived, canceled) = shows.sortedByShowOrder(
                order,
                kind = ShowListKind.ACTIVE_OR_ARCHIVE,
                today = clock.today(),
                title = { it.show.title },
                sortDate = { it.lastWatchedEpisodeAirDate },
            ).partition { !it.show.canceled }
            ArchiveShows(archived = archived, canceled = canceled)
        }
            .map<ArchiveShows, UiState<ArchiveShows>> { UiState.Content(it) }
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
     * Pull-to-refresh: checks every archived show currently shown here for a season released
     * since it archived, same check as [com.example.showwatcher.ui.archivedetail.ArchiveDetailViewModel.refresh].
     * Reactivated shows disappear from this list on their own once Room's Flow re-emits.
     */
    fun refreshAll() {
        if (_isRefreshing.value) return
        val ids = (uiState.value as? UiState.Content)?.data?.all?.map { it.show.id } ?: return
        if (ids.isEmpty()) return

        viewModelScope.launch {
            _isRefreshing.value = true
            val semaphore = Semaphore(5)
            val results = coroutineScope {
                ids.map { id -> async { semaphore.withPermit { repository.refreshArchivedShow(id) } } }.awaitAll()
            }
            val reactivatedCount = results.count { it is AppResult.Success && it.value.newSeasonNumber != null }
            val errorCount = results.count { it is AppResult.Error }
            _events.emit(
                when {
                    errorCount > 0 -> RefreshEvent.Error("$errorCount show${if (errorCount == 1) "" else "s"} couldn't be refreshed")
                    reactivatedCount > 0 -> RefreshEvent.Banner(
                        "$reactivatedCount show${if (reactivatedCount == 1) "" else "s"} moved to Active",
                    )
                    else -> RefreshEvent.Banner("No new seasons found")
                },
            )
            _isRefreshing.value = false
        }
    }
}
