package com.example.showwatcher.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object ShowStatus {
    const val ACTIVE = "active"
    const val ARCHIVED = "archived"
}

@Entity(
    tableName = "shows",
    indices = [Index(value = ["tmdbId"], unique = true)],
)
data class ShowEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val tmdbId: Long,
    val title: String,
    val posterPath: String?,
    val firstAirYear: Int?,
    val status: String,
    val currentSeason: Int,
    val totalSeasons: Int,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(name = "archivedAt")
    val archivedAt: Long?,
    /** Set by hand on an archived show known not to be renewed; cleared whenever the show is reactivated. */
    @ColumnInfo(defaultValue = "0")
    val canceled: Boolean = false,
    /**
     * Set by hand on an archived show known to be renewed before TMDB lists the new season. The
     * row stays archived on its completed [currentSeason], but is listed under Upcoming instead of
     * the Archive. Mutually exclusive with [canceled]; cleared whenever the show is reactivated.
     */
    @ColumnInfo(defaultValue = "0")
    val renewed: Boolean = false,
    /** Hand-entered "YYYY-MM-DD" premiere date, dropped as soon as TMDB has an official one. */
    val manualPremiereDate: String? = null,
    /** TMDB's own "YYYY-MM-DD" date for [currentSeason]; always null while archived. */
    val seasonAirDate: String? = null,
    /** When TMDB was last checked for a season past an archived show's [currentSeason]. */
    val tmdbCheckedAt: Long? = null,
)
